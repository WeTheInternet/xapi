package xapi.auth.impl;

import xapi.auth.api.ExternalIdentity;
import xapi.auth.api.IdentityConnection;
import xapi.auth.spi.IdentityProvider;
import xapi.auth.spi.IdentityProvider.Authorization;
import xapi.auth.spi.IdentityProvider.RefreshHandle;
import xapi.auth.spi.IdentityProvider.RefreshResult;

import java.time.Clock;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/** In-memory coordinator for one grant slot. Instantiate one per independently consented grant. */
public final class RefreshCoordinator implements IdentityConnection {
    private static final Status DISCONNECTED = new Status(State.DISCONNECTED, null);

    private final IdentityProvider provider;
    private final Clock clock;
    private ExternalIdentity identity;
    private Authorization authorization;
    private CompletableFuture<Status> inFlight;

    public RefreshCoordinator(IdentityProvider provider, Clock clock) {
        this.provider = Objects.requireNonNull(provider);
        this.clock = Objects.requireNonNull(clock);
    }

    /**
     * Called by trusted integration only, after the adapter has verified identity and obtained
     * authorization through an upstream library. Replacing a grant also invalidates its refresh.
     */
    public void acceptVerifiedGrant(ExternalIdentity newIdentity, Authorization newAuthorization) {
        Objects.requireNonNull(newIdentity);
        Objects.requireNonNull(newAuthorization);
        final CompletableFuture<Status> displaced;
        synchronized (this) {
            displaced = inFlight;
            inFlight = null;
            identity = newIdentity;
            authorization = newAuthorization;
        }
        completeDisconnected(displaced);
    }

    @Override
    public CompletionStage<Status> ensureConnected() {
        final ExternalIdentity subject;
        final RefreshHandle refresh;
        final CompletableFuture<Status> attempt;
        synchronized (this) {
            if (identity == null) {
                return CompletableFuture.completedFuture(DISCONNECTED);
            }
            if (authorization == null) {
                return CompletableFuture.completedFuture(new Status(State.RECONNECT_REQUIRED, identity));
            }
            if (inFlight != null) {
                return independentView(inFlight);
            }
            if (authorization.getExpiresAt().isAfter(clock.instant())) {
                return CompletableFuture.completedFuture(new Status(State.CONNECTED, identity));
            }
            subject = identity;
            refresh = authorization.getRefresh();
            if (refresh == null) {
                authorization = null;
                return CompletableFuture.completedFuture(new Status(State.RECONNECT_REQUIRED, subject));
            }
            attempt = new CompletableFuture<>();
            inFlight = attempt;
        }

        // Invoke adapter and complete futures outside the monitor; caller continuations may reenter.
        final CompletionStage<Status> view = independentView(attempt);
        try {
            provider.refresh(subject, refresh).whenComplete((reply, failure) ->
                finish(attempt, failure == null ? reply : null));
        } catch (RuntimeException adapterFailure) {
            // Provider error messages may contain sensitive inputs. Consumers get typed state only.
            finish(attempt, null);
        }
        return view;
    }

    private void finish(CompletableFuture<Status> attempt, RefreshResult reply) {
        final Status status;
        synchronized (this) {
            if (inFlight != attempt) {
                return; // Disconnect or replacement owns completion; never reattach a stale grant.
            }
            final State state;
            if (reply == null || reply.getOutcome() == RefreshResult.Outcome.TEMPORARILY_UNAVAILABLE) {
                state = State.TEMPORARILY_UNAVAILABLE;
            } else if (reply.getOutcome() == RefreshResult.Outcome.RECONNECT_REQUIRED) {
                authorization = null;
                state = State.RECONNECT_REQUIRED;
            } else {
                final Authorization updated = reply.getAuthorization();
                final RefreshHandle nextRefresh = updated.getRefresh();
                authorization = new Authorization(updated.getAccess(), updated.getExpiresAt(),
                    nextRefresh == null ? authorization.getRefresh() : nextRefresh);
                // Even a short-lived response must not induce an automatic refresh loop.
                state = updated.getExpiresAt().isAfter(clock.instant())
                    ? State.CONNECTED : State.TEMPORARILY_UNAVAILABLE;
            }
            inFlight = null;
            status = new Status(state, identity);
        }
        attempt.complete(status);
    }

    @Override
    public void disconnect() {
        final CompletableFuture<Status> displaced;
        synchronized (this) {
            displaced = inFlight;
            inFlight = null;
            identity = null;
            authorization = null;
        }
        completeDisconnected(displaced);
    }

    private static void completeDisconnected(CompletableFuture<Status> attempt) {
        if (attempt != null) {
            attempt.complete(DISCONNECTED);
        }
    }

    private static CompletionStage<Status> independentView(CompletableFuture<Status> attempt) {
        // Cancelling or completing one caller's view does not affect other callers or the adapter.
        return attempt.thenApply(status -> status);
    }
}

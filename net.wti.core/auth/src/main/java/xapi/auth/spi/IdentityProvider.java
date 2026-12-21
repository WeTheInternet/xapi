package xapi.auth.spi;

import xapi.auth.api.ExternalIdentity;

import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.CompletionStage;

/**
 * Trusted adapter after provider verification. The adapter owns protocol IO, validation,
 * sensitive storage and handle use. Never put raw token values in the core API.
 */
public interface IdentityProvider {
    /** Adapter-owned authorization; not exposed by the connection API. */
    interface AccessHandle {}

    /** Adapter-owned refresh operation; not exposed by the connection API. */
    interface RefreshHandle {}

    final class Authorization {
        private final AccessHandle access;
        private final Instant expiresAt;
        private final RefreshHandle refresh;

        public Authorization(AccessHandle access, Instant expiresAt, RefreshHandle refresh) {
            this.access = Objects.requireNonNull(access);
            this.expiresAt = Objects.requireNonNull(expiresAt);
            this.refresh = refresh;
        }

        public AccessHandle getAccess() {
            return access;
        }

        public Instant getExpiresAt() {
            return expiresAt;
        }

        /** On refresh, absence means the provider did not send a replacement. */
        public RefreshHandle getRefresh() {
            return refresh;
        }
    }

    final class RefreshResult {
        public enum Outcome {
            REFRESHED, TEMPORARILY_UNAVAILABLE, RECONNECT_REQUIRED
        }

        private final Outcome outcome;
        private final Authorization authorization;

        private RefreshResult(Outcome outcome, Authorization authorization) {
            this.outcome = outcome;
            this.authorization = authorization;
        }

        public static RefreshResult refreshed(Authorization authorization) {
            return new RefreshResult(Outcome.REFRESHED, Objects.requireNonNull(authorization));
        }

        public static RefreshResult temporarilyUnavailable() {
            return new RefreshResult(Outcome.TEMPORARILY_UNAVAILABLE, null);
        }

        public static RefreshResult reconnectRequired() {
            return new RefreshResult(Outcome.RECONNECT_REQUIRED, null);
        }

        public Outcome getOutcome() {
            return outcome;
        }

        public Authorization getAuthorization() {
            return authorization;
        }
    }

    /**
     * Start one asynchronous attempt. A successful result must belong to the requested
     * identity and grant; the adapter must not attach a different provider account.
     * Translate provider invalid_grant or revocation to reconnectRequired().
     */
    CompletionStage<RefreshResult> refresh(ExternalIdentity identity, RefreshHandle refresh);
}

package xapi.auth.api;

import java.util.Objects;
import java.util.concurrent.CompletionStage;

/** The state of a local provider connection, not a resource permission or project membership. */
public interface IdentityConnection {
    enum State {
        DISCONNECTED, CONNECTED, TEMPORARILY_UNAVAILABLE, RECONNECT_REQUIRED
    }

    final class Status {
        private final State state;
        private final ExternalIdentity identity;

        public Status(State state, ExternalIdentity identity) {
            this.state = Objects.requireNonNull(state);
            if ((state == State.DISCONNECTED) != (identity == null)) {
                throw new IllegalArgumentException("Identity is absent only when disconnected");
            }
            this.identity = identity;
        }

        public State getState() {
            return state;
        }

        /** Null when disconnected. This identifier is not an authorization credential. */
        public ExternalIdentity getIdentity() {
            return identity;
        }
    }

    /** Ensure a usable connection, attempting refresh at most once in this call. */
    CompletionStage<Status> ensureConnected();

    /** Forget this local connection. This does not revoke access at the provider. */
    void disconnect();
}

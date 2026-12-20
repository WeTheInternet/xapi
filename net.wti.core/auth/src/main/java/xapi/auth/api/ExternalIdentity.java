package xapi.auth.api;

import java.util.Objects;

/**
 * An exact (issuer, subject) pair returned by a trusted provider adapter.
 * Construction is not proof of authentication. This identity grants no resource or project access.
 */
public final class ExternalIdentity {
    private final String issuer;
    private final String subject;

    public ExternalIdentity(String issuer, String subject) {
        this.issuer = requireIdentifier(issuer);
        this.subject = requireIdentifier(subject);
    }

    private static String requireIdentifier(String value) {
        if (value == null || value.trim().isEmpty()) {
            throw new IllegalArgumentException("Both identity identifiers are required");
        }
        return value;
    }

    public String getIssuer() {
        return issuer;
    }

    public String getSubject() {
        return subject;
    }

    @Override
    public boolean equals(Object other) {
        if (!(other instanceof ExternalIdentity)) {
            return false;
        }
        final ExternalIdentity identity = (ExternalIdentity) other;
        return issuer.equals(identity.issuer) && subject.equals(identity.subject);
    }

    @Override
    public int hashCode() {
        return Objects.hash(issuer, subject);
    }
}

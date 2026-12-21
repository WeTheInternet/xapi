package xapi.auth.google;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.jwk.source.JWKSourceBuilder;
import com.nimbusds.jose.proc.JWSVerificationKeySelector;
import com.nimbusds.jose.proc.SecurityContext;
import com.nimbusds.jose.proc.BadJOSEException;
import com.nimbusds.jose.util.DefaultResourceRetriever;
import com.nimbusds.jwt.JWT;
import com.nimbusds.oauth2.sdk.AuthorizationCodeGrant;
import com.nimbusds.oauth2.sdk.AuthorizationGrant;
import com.nimbusds.oauth2.sdk.OAuth2Error;
import com.nimbusds.oauth2.sdk.ParseException;
import com.nimbusds.oauth2.sdk.RefreshTokenGrant;
import com.nimbusds.oauth2.sdk.ResponseType;
import com.nimbusds.oauth2.sdk.Scope;
import com.nimbusds.oauth2.sdk.TokenRequest;
import com.nimbusds.oauth2.sdk.TokenResponse;
import com.nimbusds.oauth2.sdk.auth.ClientSecretPost;
import com.nimbusds.oauth2.sdk.auth.Secret;
import com.nimbusds.oauth2.sdk.http.HTTPRequest;
import com.nimbusds.oauth2.sdk.http.HTTPResponse;
import com.nimbusds.oauth2.sdk.id.ClientID;
import com.nimbusds.oauth2.sdk.id.Issuer;
import com.nimbusds.oauth2.sdk.id.State;
import com.nimbusds.oauth2.sdk.pkce.CodeChallengeMethod;
import com.nimbusds.oauth2.sdk.pkce.CodeVerifier;
import com.nimbusds.oauth2.sdk.token.BearerAccessToken;
import com.nimbusds.oauth2.sdk.token.RefreshToken;
import com.nimbusds.oauth2.sdk.util.URLUtils;
import com.nimbusds.openid.connect.sdk.AuthenticationRequest;
import com.nimbusds.openid.connect.sdk.AuthenticationResponse;
import com.nimbusds.openid.connect.sdk.AuthenticationResponseParser;
import com.nimbusds.openid.connect.sdk.Nonce;
import com.nimbusds.openid.connect.sdk.OIDCTokenResponseParser;
import com.nimbusds.openid.connect.sdk.token.OIDCTokens;
import com.nimbusds.openid.connect.sdk.validators.IDTokenValidator;
import xapi.auth.api.ExternalIdentity;
import xapi.auth.api.IdentityConnection;
import xapi.auth.impl.RefreshCoordinator;
import xapi.auth.spi.IdentityProvider;

import java.io.IOException;
import java.net.MalformedURLException;
import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;

/** Google desktop OAuth/OIDC using only OpenID identity scope and an external browser. */
public final class GoogleOidcProvider implements IdentityProvider {
    static final Issuer ISSUER = new Issuer("https://accounts.google.com");
    private static final Issuer LEGACY_TOKEN_ISSUER = new Issuer("accounts.google.com");
    private static final URI AUTHORIZE = URI.create("https://accounts.google.com/o/oauth2/v2/auth");
    private static final URI TOKEN = URI.create("https://oauth2.googleapis.com/token");
    private static final URI JWKS = URI.create("https://www.googleapis.com/oauth2/v3/certs");
    private static final int IO_TIMEOUT_MS = 5000;
    private static final int LOGIN_TIMEOUT_SECONDS = 600;

    private final ClientID client;
    private final ClientSecretPost authentication;
    private final Clock clock;
    private final Executor refreshExecutor;
    private final IDTokenValidator validator;
    private final IDTokenValidator legacyValidator;
    private final TokenTransport transport;

    /**
     * The desktop client ID and optional Google desktop client secret must come from
     * the application, not the source tree. The executor is for blocking refresh IO.
     */
    public GoogleOidcProvider(String clientId, String clientSecret, Executor refreshExecutor) {
        this(new ClientID(clientId), clientSecret, Clock.systemUTC(), refreshExecutor,
            remoteKeys(), HTTPRequest::send);
    }

    GoogleOidcProvider(ClientID client, String clientSecret, Clock clock, Executor refreshExecutor,
                       JWKSource<SecurityContext> keys, TokenTransport transport) {
        this.client = Objects.requireNonNull(client);
        this.authentication = clientSecret == null ? null : new ClientSecretPost(client, new Secret(clientSecret));
        this.clock = Objects.requireNonNull(clock);
        this.refreshExecutor = Objects.requireNonNull(refreshExecutor);
        final JWSVerificationKeySelector<SecurityContext> keySelector =
            new JWSVerificationKeySelector<>(JWSAlgorithm.RS256, Objects.requireNonNull(keys));
        this.validator = new IDTokenValidator(ISSUER, client, keySelector, null);
        this.legacyValidator = new IDTokenValidator(LEGACY_TOKEN_ISSUER, client, keySelector, null);
        this.transport = Objects.requireNonNull(transport);
    }

    private static JWKSource<SecurityContext> remoteKeys() {
        try {
            return JWKSourceBuilder.<SecurityContext>create(JWKS.toURL(),
                new DefaultResourceRetriever(IO_TIMEOUT_MS, IO_TIMEOUT_MS, 100_000))
                .refreshAheadCache(false).build();
        } catch (MalformedURLException impossible) {
            throw new IllegalStateException("Invalid Google JWK endpoint");
        }
    }

    /**
     * Construct a short-lived login for the supplied bound desktop loopback address.
     * The app opens the returned URL in the system browser; this class does not open it.
     */
    public Login begin(URI loopback, boolean requestOfflineAccess) {
        checkLoopback(loopback);
        return new Login(this, loopback, clock.instant().plusSeconds(LOGIN_TIMEOUT_SECONDS), requestOfflineAccess);
    }

    /**
     * Complete a matching login once, off the UI thread. The supplied URI includes the
     * query received by the app's listener. Do not log this URI or the login URL.
     */
    public IdentityConnection complete(Login login, URI callback) throws SignInException {
        if (login == null || login.owner != this || !clock.instant().isBefore(login.deadline)
            || !matchesCallback(login.callback, callback)) {
            throw new SignInException();
        }
        try {
            final Map<String, List<String>> parameters = URLUtils.parseParameters(callback.getRawQuery());
            if (!one(parameters, "state") || !one(parameters, "code")
                || !one(parameters, "iss") || !ISSUER.getValue().equals(parameters.get("iss").get(0))
                || parameters.containsKey("error")) {
                throw new SignInException();
            }
            final AuthenticationResponse reply = AuthenticationResponseParser.parse(login.callback, parameters);
            if (!login.state.equals(reply.getState()) || !reply.indicatesSuccess()
                || reply.toSuccessResponse().getAuthorizationCode() == null
                || !login.used.compareAndSet(false, true)) {
                throw new SignInException();
            }
            final TokenReply tokenReply = exchange(new AuthorizationCodeGrant(
                reply.toSuccessResponse().getAuthorizationCode(), login.callback, login.verifier));
            if (!tokenReply.response.indicatesSuccess()) {
                throw new SignInException();
            }
            final OIDCTokens tokens = tokens(tokenReply);
            final ExternalIdentity user = verify(tokens.getIDToken(), login.nonce);
            final RefreshCoordinator connection = new RefreshCoordinator(this, clock);
            connection.acceptVerifiedGrant(user, authorization(tokens, user, tokenReply.requestedAt));
            return connection;
        } catch (IOException | ParseException | BadJOSEException | JOSEException | RuntimeException failure) {
            // Upstream exceptions may contain response data, code, or HTTP request parameters.
            throw new SignInException();
        }
    }

    @Override
    public CompletionStage<RefreshResult> refresh(ExternalIdentity user, RefreshHandle refresh) {
        if (!(refresh instanceof GoogleRefresh)) {
            return CompletableFuture.completedFuture(RefreshResult.reconnectRequired());
        }
        final GoogleRefresh handle = (GoogleRefresh) refresh;
        if (handle.owner != this || !handle.identity.equals(user)) {
            return CompletableFuture.completedFuture(RefreshResult.reconnectRequired());
        }
        return CompletableFuture.supplyAsync(() -> performRefresh(handle), refreshExecutor);
    }

    private RefreshResult performRefresh(GoogleRefresh handle) {
        try {
            final TokenReply reply = exchange(new RefreshTokenGrant(handle.token));
            if (!reply.response.indicatesSuccess()) {
                final String error = reply.response.toErrorResponse().getErrorObject().getCode();
                return reply.status == 400 && OAuth2Error.INVALID_GRANT.getCode().equals(error)
                    ? RefreshResult.reconnectRequired() : RefreshResult.temporarilyUnavailable();
            }
            final OIDCTokens tokens = tokens(reply);
            if (tokens.getIDToken() != null && !handle.identity.equals(verify(tokens.getIDToken(), null))) {
                return RefreshResult.reconnectRequired();
            }
            return RefreshResult.refreshed(authorization(tokens, handle.identity, reply.requestedAt));
        } catch (BadJOSEException invalidIdentity) {
            return RefreshResult.reconnectRequired();
        } catch (IOException | ParseException | JOSEException | RuntimeException failure) {
            return RefreshResult.temporarilyUnavailable();
        }
    }

    private ExternalIdentity verify(JWT token, Nonce nonce) throws BadJOSEException, JOSEException {
        if (token == null) {
            throw new BadJOSEException("Missing ID token");
        }
        // Use the unverified claim only to choose between two fixed validator configurations.
        // Both still require a valid Google signature and all of the same OIDC checks.
        final String claimedIssuer;
        try {
            claimedIssuer = token.getJWTClaimsSet().getIssuer();
        } catch (java.text.ParseException malformed) {
            throw new BadJOSEException("Invalid ID token claims");
        }
        final IDTokenValidator verifier;
        if (ISSUER.getValue().equals(claimedIssuer)) {
            verifier = validator;
        } else if (LEGACY_TOKEN_ISSUER.getValue().equals(claimedIssuer)) {
            verifier = legacyValidator;
        } else {
            throw new BadJOSEException("Unexpected Google ID token issuer");
        }
        return new ExternalIdentity(ISSUER.getValue(), verifier.validate(token, nonce).getSubject().getValue());
    }

    private static OIDCTokens tokens(TokenReply reply) {
        return (OIDCTokens) reply.response.toSuccessResponse().getTokens();
    }

    private Authorization authorization(OIDCTokens tokens, ExternalIdentity identity, Instant requestedAt) {
        final BearerAccessToken access = tokens.getBearerAccessToken();
        if (access == null || access.getLifetime() <= 0) {
            throw new IllegalArgumentException("Missing usable access authorization");
        }
        final RefreshToken refresh = tokens.getRefreshToken();
        return new Authorization(new GoogleAccess(access), requestedAt.plusSeconds(access.getLifetime()),
            refresh == null ? null : new GoogleRefresh(this, identity, refresh));
    }

    private TokenReply exchange(AuthorizationGrant grant) throws IOException, ParseException {
        final TokenRequest request = authentication == null
            ? new TokenRequest(TOKEN, client, grant, null) : new TokenRequest(TOKEN, authentication, grant, null);
        final HTTPRequest http = request.toHTTPRequest();
        http.setConnectTimeout(IO_TIMEOUT_MS);
        http.setReadTimeout(IO_TIMEOUT_MS);
        http.setFollowRedirects(false);
        final Instant requestedAt = clock.instant();
        final HTTPResponse response = transport.send(http);
        return new TokenReply(OIDCTokenResponseParser.parse(response), response.getStatusCode(), requestedAt);
    }

    private static void checkLoopback(URI uri) {
        if (uri == null || !"http".equals(uri.getScheme()) || !"127.0.0.1".equals(uri.getHost())
            || uri.getPort() < 1 || uri.getPort() > 65535 || uri.getUserInfo() != null
            || uri.getRawQuery() != null || uri.getRawFragment() != null || uri.getRawPath().isEmpty()) {
            throw new IllegalArgumentException("Use a numeric IPv4 loopback URI with a bound port and path");
        }
    }

    private static boolean matchesCallback(URI expected, URI actual) {
        return actual != null && expected.getScheme().equals(actual.getScheme())
            && expected.getRawAuthority().equals(actual.getRawAuthority())
            && expected.getRawPath().equals(actual.getRawPath())
            && actual.getRawQuery() != null && actual.getRawFragment() == null;
    }

    private static boolean one(Map<String, List<String>> parameters, String name) {
        final List<String> values = parameters.get(name);
        return values != null && values.size() == 1 && !values.get(0).isEmpty();
    }

    interface TokenTransport {
        HTTPResponse send(HTTPRequest request) throws IOException;
    }

    /** Keep in memory until callback, timeout, or cancellation; never persist it. */
    public static final class Login {
        private final GoogleOidcProvider owner;
        private final URI callback;
        private final Instant deadline;
        private final State state = new State();
        private final Nonce nonce = new Nonce();
        private final CodeVerifier verifier = new CodeVerifier();
        private final AtomicBoolean used = new AtomicBoolean();
        private final URI authorizationUri;

        private Login(GoogleOidcProvider owner, URI callback, Instant deadline, boolean offline) {
            this.owner = owner;
            this.callback = callback;
            this.deadline = deadline;
            final AuthenticationRequest.Builder request = new AuthenticationRequest.Builder(
                new ResponseType("code"), new Scope("openid", "profile"), owner.client, callback)
                .endpointURI(AUTHORIZE).state(state).nonce(nonce)
                .codeChallenge(verifier, CodeChallengeMethod.S256);
            if (offline) {
                request.customParameter("access_type", "offline");
            }
            this.authorizationUri = request.build().toURI();
        }

        public URI getAuthorizationUri() {
            return authorizationUri;
        }
    }

    /** Safe to report without disclosing provider response data. Start a new sign-in to retry. */
    public static final class SignInException extends Exception {
        private SignInException() {
            super("Google sign-in did not complete");
        }
    }

    private static final class TokenReply {
        final TokenResponse response;
        final int status;
        final Instant requestedAt;

        TokenReply(TokenResponse response, int status, Instant requestedAt) {
            this.response = response;
            this.status = status;
            this.requestedAt = requestedAt;
        }
    }

    private static final class GoogleAccess implements AccessHandle {
        final BearerAccessToken token;

        GoogleAccess(BearerAccessToken token) {
            this.token = token;
        }
    }

    private static final class GoogleRefresh implements RefreshHandle {
        final GoogleOidcProvider owner;
        final ExternalIdentity identity;
        final RefreshToken token;

        GoogleRefresh(GoogleOidcProvider owner, ExternalIdentity identity, RefreshToken token) {
            this.owner = owner;
            this.identity = identity;
            this.token = token;
        }
    }
}

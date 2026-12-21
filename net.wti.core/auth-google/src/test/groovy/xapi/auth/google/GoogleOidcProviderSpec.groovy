package xapi.auth.google

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.RSAKey
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import com.nimbusds.oauth2.sdk.http.HTTPRequest
import com.nimbusds.oauth2.sdk.http.HTTPResponse
import com.nimbusds.oauth2.sdk.id.ClientID
import com.nimbusds.oauth2.sdk.pkce.CodeChallenge
import com.nimbusds.oauth2.sdk.pkce.CodeChallengeMethod
import com.nimbusds.oauth2.sdk.pkce.CodeVerifier
import com.nimbusds.oauth2.sdk.util.URLUtils
import com.nimbusds.jose.jwk.source.ImmutableJWKSet
import com.nimbusds.jose.util.JSONObjectUtils
import spock.lang.Shared
import spock.lang.Specification

import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit

import static xapi.auth.api.IdentityConnection.State.CONNECTED
import static xapi.auth.api.IdentityConnection.State.DISCONNECTED
import static xapi.auth.api.IdentityConnection.State.RECONNECT_REQUIRED
import static xapi.auth.api.IdentityConnection.State.TEMPORARILY_UNAVAILABLE

class GoogleOidcProviderSpec extends Specification {
    static final String CLIENT = 'fictional-desktop-client'
    static final String ISSUER = GoogleOidcProvider.ISSUER.value
    static final String SUBJECT = 'fictional-user'
    static final URI CALLBACK = URI.create('http://127.0.0.1:37101/callback')

    @Shared final RSAKey fixtureKey = new RSAKeyGenerator(2048).keyID('fixture').generate()

    final TestClock clock = new TestClock()
    final FakeTransport transport = new FakeTransport()
    final GoogleOidcProvider provider = new GoogleOidcProvider(new ClientID(CLIENT), 'fictional-secret',
        clock, ({ Runnable job -> job.run() } as Executor), new ImmutableJWKSet(new JWKSet(fixtureKey.toPublicJWK())), transport)

    def 'one desktop login uses state, nonce and S256 to establish a verified Google identity'() {
        given:
        def login = provider.begin(CALLBACK, true)
        def query = queryOf(login.authorizationUri)
        transport.ok(idToken(query.nonce[0]))

        when:
        def connection = provider.complete(login, callbackFor(query))
        def request = transport.requests[0]
        def form = request.bodyAsFormParameters
        def result = connection.ensureConnected().toCompletableFuture().get(5, TimeUnit.SECONDS)

        then:
        login.authorizationUri.host == 'accounts.google.com'
        query.scope == ['openid profile']
        query.response_type == ['code']
        query.access_type == ['offline']
        query.code_challenge_method == ['S256']
        !query.containsKey('code_verifier')
        !query.containsKey('client_secret')
        request.getURI() == URI.create('https://oauth2.googleapis.com/token')
        request.method == HTTPRequest.Method.POST
        !request.followRedirects
        form.grant_type == ['authorization_code']
        form.client_id == [CLIENT]
        form.client_secret == ['fictional-secret']
        form.redirect_uri == [CALLBACK.toString()]
        CodeChallenge.compute(CodeChallengeMethod.S256, new CodeVerifier(form.code_verifier[0])).value
            == query.code_challenge[0]
        result.state == CONNECTED
        result.identity.issuer == ISSUER
        result.identity.subject == SUBJECT

        when:
        provider.complete(login, callbackFor(query))

        then:
        thrown(GoogleOidcProvider.SignInException)
        transport.requests.size() == 1

        when:
        connection.disconnect()

        then:
        connection.ensureConnected().toCompletableFuture().get().state == DISCONNECTED
    }

    def 'accepts a signed legacy Google issuer and returns the canonical identity'() {
        given:
        def login = provider.begin(CALLBACK, false)
        def query = queryOf(login.authorizationUri)
        transport.ok(idToken(query.nonce[0], 'accounts.google.com'))

        when:
        def result = provider.complete(login, callbackFor(query)).ensureConnected().toCompletableFuture().get()

        then:
        result.state == CONNECTED
        result.identity.issuer == ISSUER
        result.identity.subject == SUBJECT
    }

    def 'rejects a nonmatching callback #part before calling the token endpoint'() {
        given:
        def login = provider.begin(CALLBACK, false)
        def query = queryOf(login.authorizationUri)
        def valid = callbackFor(query).toString()
        def callback = part == 'path' ? valid.replace('/callback?', '/wrong?')
            : part == 'state' ? valid.replace(query.state[0], 'other-state')
            : valid.replace('iss=https://accounts.google.com', 'iss=accounts.google.com')

        expect:
        !query.containsKey('access_type')

        when:
        provider.complete(login, URI.create(callback))

        then:
        thrown(GoogleOidcProvider.SignInException)
        transport.requests.empty

        where:
        part << ['path', 'state', 'issuer']
    }

    def 'rejects a login older than its callback window'() {
        given:
        def login = provider.begin(CALLBACK, false)
        clock.advance(601)

        when:
        provider.complete(login, callbackFor(queryOf(login.authorizationUri)))

        then:
        thrown(GoogleOidcProvider.SignInException)
        transport.requests.empty
    }

    def 'the library rejects a signed token on mismatched #claim'() {
        given:
        def login = provider.begin(CALLBACK, false)
        def query = queryOf(login.authorizationUri)
        transport.ok(idToken(claim == 'nonce' ? 'other-nonce' : query.nonce[0],
            claim == 'issuer' ? 'https://elsewhere.example' : ISSUER,
            claim == 'audience' ? 'other-client' : CLIENT))

        when:
        provider.complete(login, callbackFor(query))

        then:
        def error = thrown(GoogleOidcProvider.SignInException)
        error.message == 'Google sign-in did not complete'
        error.cause == null
        transport.requests.size() == 1

        where:
        claim << ['issuer', 'audience', 'nonce']
    }

    def 'refresh rotation and omission use one grant until Google explicitly revokes it'() {
        given:
        def login = provider.begin(CALLBACK, true)
        def query = queryOf(login.authorizationUri)
        transport.ok(idToken(query.nonce[0]), 'initial')
        def connection = provider.complete(login, callbackFor(query))

        when:
        clock.advance(20)
        transport.ok(null, 'rotated')
        def rotated = connection.ensureConnected().toCompletableFuture().get()

        then:
        rotated.state == CONNECTED
        transport.requests[1].bodyAsFormParameters.grant_type == ['refresh_token']
        transport.requests[1].bodyAsFormParameters.refresh_token == ['initial']
        !transport.requests[1].bodyAsFormParameters.containsKey('scope')

        when:
        clock.advance(20)
        transport.ok(null)
        def omitted = connection.ensureConnected().toCompletableFuture().get()

        then:
        omitted.state == CONNECTED
        transport.requests[2].bodyAsFormParameters.refresh_token == ['rotated']

        when:
        clock.advance(20)
        transport.response(503, [error: 'temporarily_unavailable'])
        def unavailable = connection.ensureConnected().toCompletableFuture().get()

        then:
        unavailable.state == TEMPORARILY_UNAVAILABLE
        transport.requests[3].bodyAsFormParameters.refresh_token == ['rotated']

        when:
        transport.response(400, [error: 'invalid_grant', error_description: 'adapter-private fixture'])
        def revoked = connection.ensureConnected().toCompletableFuture().get()

        then:
        revoked.state == RECONNECT_REQUIRED
        transport.requests[4].bodyAsFormParameters.refresh_token == ['rotated']
        connection.ensureConnected().toCompletableFuture().get().state == RECONNECT_REQUIRED
        transport.requests.size() == 5
    }

    def 'Google may omit the initial refresh token despite requesting offline access'() {
        given:
        def login = provider.begin(CALLBACK, true)
        def query = queryOf(login.authorizationUri)
        transport.ok(idToken(query.nonce[0]))
        def connection = provider.complete(login, callbackFor(query))

        when:
        clock.advance(20)

        then:
        connection.ensureConnected().toCompletableFuture().get().state == RECONNECT_REQUIRED
        transport.requests.size() == 1
    }

    private String idToken(String nonce, String issuer = ISSUER, String audience = CLIENT) {
        def now = Instant.now()
        def claims = new JWTClaimsSet.Builder().issuer(issuer).subject(SUBJECT).audience(audience)
            .issueTime(Date.from(now)).expirationTime(Date.from(now.plusSeconds(120)))
            .claim('nonce', nonce).build()
        def token = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(fixtureKey.keyID).build(), claims)
        token.sign(new RSASSASigner(fixtureKey))
        token.serialize()
    }

    private static Map<String, List<String>> queryOf(URI uri) {
        URLUtils.parseParameters(uri.rawQuery)
    }

    private static URI callbackFor(Map<String, List<String>> query) {
        URI.create(CALLBACK.toString() + '?code=fictional-code&state=' + query.state[0] + '&iss=https://accounts.google.com')
    }

    private static final class TestClock extends Clock {
        Instant now = Instant.now()

        void advance(long seconds) { now = now.plusSeconds(seconds) }
        @Override Instant instant() { now }
        @Override ZoneId getZone() { ZoneId.of('UTC') }
        @Override Clock withZone(ZoneId zone) { Clock.fixed(now, zone) }
    }

    private static final class FakeTransport implements GoogleOidcProvider.TokenTransport {
        final List<HTTPRequest> requests = []
        final ArrayDeque<HTTPResponse> scripted = new ArrayDeque<>()

        void ok(String idToken, String refresh = null) {
            Map fields = [access_token: 'fixture-access', token_type: 'Bearer', expires_in: 20]
            if (idToken != null) fields.id_token = idToken
            if (refresh != null) fields.refresh_token = refresh
            response(200, fields)
        }

        void response(int status, Map fields) {
            HTTPResponse result = new HTTPResponse(status)
            result.setContentType('application/json')
            result.setContent(JSONObjectUtils.toJSONString(fields))
            scripted.add(result)
        }

        @Override HTTPResponse send(HTTPRequest request) {
            requests.add(request)
            scripted.removeFirst()
        }
    }
}

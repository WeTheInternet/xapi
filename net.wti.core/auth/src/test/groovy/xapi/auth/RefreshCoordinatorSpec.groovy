package xapi.auth

import spock.lang.Specification
import xapi.auth.api.ExternalIdentity
import xapi.auth.impl.RefreshCoordinator
import xapi.auth.spi.IdentityProvider

import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.Callable
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

import static xapi.auth.api.IdentityConnection.State.*
import static xapi.auth.spi.IdentityProvider.RefreshResult

class RefreshCoordinatorSpec extends Specification {
    static final Instant START = Instant.parse('2026-01-01T00:00:00Z')
    static final ExternalIdentity ACCOUNT = new ExternalIdentity('https://issuer.example', 'A1')
    static final ExternalIdentity OTHER = new ExternalIdentity('https://issuer.example', 'A2')

    final TestClock clock = new TestClock()
    final FakeProvider provider = new FakeProvider()
    final RefreshCoordinator connection = new RefreshCoordinator(provider, clock)

    def 'identity uses the exact issuer and subject pair'() {
        expect:
        ACCOUNT == new ExternalIdentity('https://issuer.example', 'A1')
        ACCOUNT != new ExternalIdentity('https://other.example', 'A1')
        ACCOUNT != new ExternalIdentity('https://issuer.example', 'a1')

        when:
        new ExternalIdentity('https://issuer.example', ' ')

        then:
        thrown(IllegalArgumentException)
    }

    def 'disconnected calls do not contact a provider and an unexpired grant need not have refresh'() {
        expect:
        read(connection.ensureConnected()).state == DISCONNECTED

        when:
        connection.acceptVerifiedGrant(ACCOUNT, authorization(START.plusSeconds(5)))

        then:
        read(connection.ensureConnected()).state == CONNECTED
        read(connection.ensureConnected()).identity == ACCOUNT

        when: 'expiration equality is expired'
        clock.now = START.plusSeconds(5)

        then:
        read(connection.ensureConnected()).state == RECONNECT_REQUIRED
        read(connection.ensureConnected()).state == RECONNECT_REQUIRED
        provider.calls.empty
    }

    def 'concurrent callers share one asynchronous refresh and can cancel independently'() {
        given:
        def refresh = new Refresh()
        connection.acceptVerifiedGrant(ACCOUNT, authorization(START, refresh))
        ExecutorService workers = Executors.newFixedThreadPool(2)
        CyclicBarrier start = new CyclicBarrier(2)
        Callable<CompletionStage> callTogether = new Callable<CompletionStage>() {
            @Override CompletionStage call() {
                start.await(5, TimeUnit.SECONDS)
                connection.ensureConnected()
            }
        }

        when:
        def first = workers.submit(callTogether)
        def second = workers.submit(callTogether)
        def left = first.get(5, TimeUnit.SECONDS).toCompletableFuture()
        def right = second.get(5, TimeUnit.SECONDS).toCompletableFuture()

        then:
        provider.calls.size() == 1
        provider.calls[0].identity == ACCOUNT
        provider.calls[0].handle.is(refresh)
        !left.done
        !right.done

        when:
        left.cancel(true)
        provider.calls[0].reply.complete(RefreshResult.refreshed(authorization(START.plusSeconds(10))))

        then:
        left.cancelled
        read(right).state == CONNECTED
        provider.calls.size() == 1

        cleanup:
        workers.shutdownNow()
    }

    def 'rotation replaces the refresh handle and omission retains the rotated handle'() {
        given:
        def original = new Refresh()
        def rotated = new Refresh()
        connection.acceptVerifiedGrant(ACCOUNT, authorization(START, original))

        when:
        def first = connection.ensureConnected()
        provider.calls[0].reply.complete(RefreshResult.refreshed(authorization(START.plusSeconds(10), rotated)))

        then:
        provider.calls[0].handle.is(original)
        read(first).state == CONNECTED
        read(connection.ensureConnected()).state == CONNECTED
        provider.calls.size() == 1

        when:
        clock.now = START.plusSeconds(10)
        def second = connection.ensureConnected()
        provider.calls[1].reply.complete(RefreshResult.refreshed(authorization(START.plusSeconds(20))))

        then:
        provider.calls[1].handle.is(rotated)
        read(second).state == CONNECTED

        when:
        clock.now = START.plusSeconds(20)
        connection.ensureConnected()

        then:
        provider.calls[2].handle.is(rotated)
    }

    def 'revocation requires reconnect and does not silently retry the revoked grant'() {
        given:
        connection.acceptVerifiedGrant(ACCOUNT, authorization(START, new Refresh()))

        when:
        def check = connection.ensureConnected()
        provider.calls[0].reply.complete(RefreshResult.reconnectRequired())

        then:
        read(check).state == RECONNECT_REQUIRED
        read(connection.ensureConnected()).state == RECONNECT_REQUIRED
        provider.calls.size() == 1

        when:
        connection.acceptVerifiedGrant(ACCOUNT, authorization(START.plusSeconds(20)))

        then:
        read(connection.ensureConnected()).state == CONNECTED
    }

    def 'an already-expired refresh response preserves rotation without a retry loop'() {
        given:
        def replacement = new Refresh()
        connection.acceptVerifiedGrant(ACCOUNT, authorization(START, new Refresh()))

        when:
        def first = connection.ensureConnected()
        provider.calls[0].reply.complete(RefreshResult.refreshed(authorization(START, replacement)))

        then:
        read(first).state == TEMPORARILY_UNAVAILABLE
        provider.calls.size() == 1

        when:
        connection.ensureConnected()

        then:
        provider.calls.size() == 2
        provider.calls[1].handle.is(replacement)
    }

    def 'temporary failures expose no provider error and retry only on a later call'() {
        given:
        def refresh = new Refresh()
        connection.acceptVerifiedGrant(ACCOUNT, authorization(START, refresh))

        when:
        def first = connection.ensureConnected()
        provider.calls[0].reply.completeExceptionally(new IllegalStateException('adapter-private'))

        then:
        read(first).state == TEMPORARILY_UNAVAILABLE
        provider.calls.size() == 1

        when:
        def second = connection.ensureConnected()
        provider.calls[1].reply.complete(RefreshResult.temporarilyUnavailable())

        then:
        read(second).state == TEMPORARILY_UNAVAILABLE
        provider.calls[1].handle.is(refresh)
        provider.calls.size() == 2
    }

    def 'disconnect during refresh settles waiters without reattaching on late success'() {
        given:
        connection.acceptVerifiedGrant(ACCOUNT, authorization(START, new Refresh()))
        def pending = connection.ensureConnected()

        when:
        connection.disconnect()
        provider.calls[0].reply.complete(RefreshResult.refreshed(authorization(START.plusSeconds(10), new Refresh())))

        then:
        read(pending).state == DISCONNECTED
        read(connection.ensureConnected()).state == DISCONNECTED
        provider.calls.size() == 1
    }

    def 'replacing a grant while its refresh is in flight does not let an old response change the new account'() {
        given:
        connection.acceptVerifiedGrant(ACCOUNT, authorization(START, new Refresh()))
        def pending = connection.ensureConnected()

        when:
        connection.acceptVerifiedGrant(OTHER, authorization(START.plusSeconds(10)))
        provider.calls[0].reply.complete(RefreshResult.reconnectRequired())

        then:
        read(pending).state == DISCONNECTED
        read(connection.ensureConnected()).state == CONNECTED
        read(connection.ensureConnected()).identity == OTHER
    }

    private static IdentityProvider.Authorization authorization(Instant expiresAt, Refresh refresh = null) {
        new IdentityProvider.Authorization(new Access(), expiresAt, refresh)
    }

    private static read(CompletionStage stage) {
        stage.toCompletableFuture().get(5, TimeUnit.SECONDS)
    }

    static class Access implements IdentityProvider.AccessHandle {}
    static class Refresh implements IdentityProvider.RefreshHandle {}

    static class TestClock extends Clock {
        Instant now = START

        @Override Instant instant() { now }
        @Override ZoneId getZone() { ZoneId.of('UTC') }
        @Override Clock withZone(ZoneId zone) { Clock.fixed(now, zone) }
    }

    static class FakeProvider implements IdentityProvider {
        final List<Call> calls = Collections.synchronizedList([])

        @Override
        CompletionStage<RefreshResult> refresh(ExternalIdentity identity, IdentityProvider.RefreshHandle handle) {
            def call = new Call(identity, handle)
            calls.add(call)
            call.reply
        }
    }

    static class Call {
        final ExternalIdentity identity
        final IdentityProvider.RefreshHandle handle
        final CompletableFuture<RefreshResult> reply = new CompletableFuture<>()

        Call(ExternalIdentity identity, IdentityProvider.RefreshHandle handle) {
            this.identity = identity
            this.handle = handle
        }
    }
}

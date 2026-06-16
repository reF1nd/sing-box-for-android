package io.nekohasekai.sfa.compose.screen.connections

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class ConnectionSubscriptionTest {
    private class FakeStore {
        val events = mutableListOf<Int>()
        var closed = false

        fun apply(value: Int) {
            check(!closed) { "Cannot apply event to closed store" }
            events += value
        }

        fun close() {
            closed = true
        }
    }

    @Test
    fun retryableErrorsExcludeRemoteAndTerminalGrpcCodes() {
        assertTrue(isRetryableConnectionError("EOF", isRemote = false))
        assertTrue(isRetryableConnectionError("rpc error: code = Unavailable desc = closed", isRemote = false))
        assertFalse(isRetryableConnectionError("EOF", isRemote = true))
        for (code in listOf("Unauthenticated", "PermissionDenied", "InvalidArgument", "Unimplemented")) {
            assertFalse(
                "code=$code must not be retried",
                isRetryableConnectionError("rpc error: code = $code desc = denied", isRemote = false),
            )
        }
    }

    @Test
    fun backoffDoublesToCapAndResetsAfterHealthyStreamWindow() {
        var now = 0L
        val backoff = ConnectionRetryBackoff(nowMillis = { now })

        assertEquals(1_000L, backoff.nextRetryDelayMillis("EOF", isRemote = false))
        assertEquals(2_000L, backoff.nextRetryDelayMillis("EOF", isRemote = false))
        assertEquals(4_000L, backoff.nextRetryDelayMillis("EOF", isRemote = false))
        assertEquals(8_000L, backoff.nextRetryDelayMillis("EOF", isRemote = false))
        assertEquals(16_000L, backoff.nextRetryDelayMillis("EOF", isRemote = false))
        assertEquals(30_000L, backoff.nextRetryDelayMillis("EOF", isRemote = false))
        assertEquals(30_000L, backoff.nextRetryDelayMillis("EOF", isRemote = false))

        // Short-lived event before healthy window does not reset backoff.
        backoff.onEventReceived()
        now += 10_000L
        assertEquals(30_000L, backoff.nextRetryDelayMillis("EOF", isRemote = false))

        // Sustained healthy stream (>= 30s after first event) resets backoff to 1s.
        backoff.onEventReceived()
        now += 30_000L
        assertEquals(1_000L, backoff.nextRetryDelayMillis("EOF", isRemote = false))
        assertEquals(2_000L, backoff.nextRetryDelayMillis("EOF", isRemote = false))

        // Explicit reset restores initial delay.
        backoff.reset()
        assertEquals(1_000L, backoff.nextRetryDelayMillis("EOF", isRemote = false))
    }

    @Test
    fun terminalAndRemoteErrorsReturnNullDelay() {
        val backoff = ConnectionRetryBackoff()
        assertNull(backoff.nextRetryDelayMillis("EOF", isRemote = true))
        assertNull(backoff.nextRetryDelayMillis("rpc error: code = Unauthenticated desc = bad secret", isRemote = false))
    }

    @Test
    fun oldCallbacksCannotClearOrPopulateNewSession() {
        val stores = mutableListOf<FakeStore>()
        val manager = ConnectionSessionManager<FakeStore> { it.close() }
        val backoff = ConnectionRetryBackoff()

        val (sessionA, _) = manager.beginSession(isRemote = false, retryBackoff = backoff)
        assertNotNull(manager.applyEvent(sessionA, { FakeStore().also(stores::add) }, { it.apply(1) }, backoff))
        assertEquals(1, stores.size)
        assertFalse(stores[0].closed)

        val (sessionB, _) = manager.beginSession(isRemote = false, retryBackoff = backoff)
        assertTrue(stores[0].closed)
        assertNotNull(manager.applyEvent(sessionB, { FakeStore().also(stores::add) }, { it.apply(2) }, backoff))
        assertEquals(2, stores.size)
        val storeB = stores[1]

        // Delayed callbacks from session A must never mutate, close, or schedule retries for session B.
        assertNull(manager.applyEvent(sessionA, { FakeStore().also(stores::add) }, { it.apply(99) }, backoff))
        assertNull(manager.onSessionDisconnected(sessionA))
        assertNull(manager.onSessionError(sessionA, "EOF", backoff))

        assertFalse(storeB.closed)
        assertEquals(listOf(2), manager.withActiveStore { it.events.toList() })
        // Backoff was untouched by the ignored stale error from session A.
        assertEquals(1_000L, backoff.nextRetryDelayMillis("EOF", isRemote = false))
    }

    @Test
    fun targetChangeCancelsInFlightSnapshotAndDiscardsQueuedEvents() {
        val stores = mutableListOf<FakeStore>()
        val manager = ConnectionSessionManager<FakeStore> { it.close() }
        val backoff = ConnectionRetryBackoff()

        // Local session A starts and receives an initial event.
        val (localSession, _) = manager.beginSession(isRemote = false, retryBackoff = backoff)
        assertNotNull(manager.applyEvent(localSession, { FakeStore().also(stores::add) }, { it.apply(10) }, backoff))

        // User switches to a remote target before local session A's disconnect/error arrives.
        val (remoteSession, revAfterSwitch) = manager.beginSession(isRemote = true, retryBackoff = backoff)
        assertTrue(stores[0].closed)
        assertNull(manager.withActiveStore { it.events.toList() })

        // Remote session B delivers its initial snapshot.
        val revSnapshot = manager.applyEvent(remoteSession, { FakeStore().also(stores::add) }, { it.apply(20) }, backoff)
        assertNotNull(revSnapshot)
        assertTrue(revSnapshot!! > revAfterSwitch)

        // Late queued events and errors from local session A are discarded and cannot trigger a retry.
        assertNull(manager.applyEvent(localSession, { FakeStore().also(stores::add) }, { it.apply(11) }, backoff))
        assertNull(manager.onSessionDisconnected(localSession))
        assertNull(manager.onSessionError(localSession, "EOF", backoff))

        assertFalse(stores[1].closed)
        assertEquals(listOf(20), manager.withActiveStore { it.events.toList() })

        // A real remote error on session B clears store B, invalidates the session, and returns null retry delay.
        val remoteOutcome = manager.onSessionError(remoteSession, "EOF", backoff)
        assertNotNull(remoteOutcome)
        assertNull(remoteOutcome!!.retryDelayMillis)
        assertTrue(remoteOutcome.isRemote)
        assertFalse(manager.isCurrent(remoteSession))
        assertTrue(stores[1].closed)
        assertNull(manager.withActiveStore { it.events.toList() })
    }

    @Test
    fun retryAttemptIsolatesPreviousFailedAttemptCallbacks() {
        val stores = mutableListOf<FakeStore>()
        val manager = ConnectionSessionManager<FakeStore> { it.close() }
        val backoff = ConnectionRetryBackoff()

        val (attempt1, _) = manager.beginSession(isRemote = false, retryBackoff = backoff)
        assertNotNull(manager.applyEvent(attempt1, { FakeStore().also(stores::add) }, { it.apply(1) }, backoff))
        val outcome1 = manager.onSessionError(attempt1, "EOF", backoff)
        assertEquals(1_000L, outcome1?.retryDelayMillis)
        assertTrue(stores[0].closed)

        val (attempt2, _) = manager.beginSession(isRemote = false)
        assertNotNull(manager.applyEvent(attempt2, { FakeStore().also(stores::add) }, { it.apply(2) }, backoff))

        // Stale disconnect/event from attempt 1 cannot disturb attempt 2.
        assertNull(manager.onSessionDisconnected(attempt1))
        assertNull(manager.applyEvent(attempt1, { FakeStore().also(stores::add) }, { it.apply(3) }, backoff))
        assertFalse(stores[1].closed)
        assertEquals(listOf(2), manager.withActiveStore { it.events.toList() })
    }

    @Test
    fun delayedStoreCloseCannotRegressPublishedRevision() {
        val storeACloseEntered = CountDownLatch(1)
        val allowStoreAClose = CountDownLatch(1)
        val stores = mutableListOf<FakeStore>()
        lateinit var storeA: FakeStore

        val manager = ConnectionSessionManager<FakeStore> { store ->
            if (store === storeA) {
                storeACloseEntered.countDown()
                assertTrue(allowStoreAClose.await(5, TimeUnit.SECONDS))
            }
            store.close()
        }

        val (sessionA, _) = manager.beginSession(isRemote = false)
        assertNotNull(
            manager.applyEvent(
                sessionA,
                {
                    FakeStore().also {
                        storeA = it
                        stores += it
                    }
                },
                { it.apply(1) },
            ),
        )

        val disconnectThread = Thread {
            manager.onSessionDisconnected(sessionA)
        }
        disconnectThread.start()
        assertTrue(storeACloseEntered.await(5, TimeUnit.SECONDS))

        val (sessionB, _) = manager.beginSession(isRemote = false)
        val revB = manager.applyEvent(sessionB, { FakeStore().also(stores::add) }, { it.apply(2) })!!
        assertEquals(revB, manager.currentRevision())
        assertEquals(revB, manager.revisionUpdates.value)

        allowStoreAClose.countDown()
        disconnectThread.join(5_000L)
        assertFalse(disconnectThread.isAlive)

        // Published revision must never regress below B's snapshot revision.
        assertEquals(revB, manager.currentRevision())
        assertEquals(revB, manager.revisionUpdates.value)
        assertFalse(stores[1].closed)
        assertEquals(listOf(2), manager.withActiveStore { it.events.toList() })
    }

    @Test
    fun terminalLocalErrorInvalidatesSessionAndReportsNonRemote() {
        val stores = mutableListOf<FakeStore>()
        val manager = ConnectionSessionManager<FakeStore> { it.close() }
        val backoff = ConnectionRetryBackoff()

        val (session, _) = manager.beginSession(isRemote = false, retryBackoff = backoff)
        assertNotNull(manager.applyEvent(session, { FakeStore().also(stores::add) }, { it.apply(7) }, backoff))

        val outcome = manager.onSessionError(
            session,
            "rpc error: code = Unauthenticated desc = bad secret",
            backoff,
        )
        assertNotNull(outcome)
        assertNull(outcome!!.retryDelayMillis)
        assertFalse(outcome.isRemote)
        assertFalse(manager.isCurrent(session))
        assertTrue(stores[0].closed)
        assertNull(manager.onSessionDisconnected(session))
    }
}

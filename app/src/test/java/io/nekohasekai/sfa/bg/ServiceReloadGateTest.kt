package io.nekohasekai.sfa.bg

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ServiceReloadGateTest {
    @Test
    fun shutdownDuringReconciliationPreventsNativeReloadAndDrainsCleanly() = runTest {
        val gate = ServiceReloadGate()
        val enteredReconcile = CompletableDeferred<Unit>()
        val finishReconcile = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()

        val reloadJob = launch {
            if (!gate.enterReload()) return@launch
            try {
                events += "reconcile-start"
                enteredReconcile.complete(Unit)
                finishReconcile.await()
                if (gate.isStopping()) {
                    events += "reload-aborted"
                    return@launch
                }
                events += "native-reload"
            } finally {
                gate.exitReload()
            }
        }

        enteredReconcile.await()
        val stopJob = launch {
            val drained = gate.beginStop()
            events += "stop-waiting"
            drained?.await()
            events += "release-resources"
        }

        runCurrent()
        assertEquals(listOf("reconcile-start", "stop-waiting"), events)
        assertFalse(stopJob.isCompleted)

        finishReconcile.complete(Unit)
        reloadJob.join()
        stopJob.join()

        assertEquals(listOf("reconcile-start", "stop-waiting", "reload-aborted", "release-resources"), events)
    }

    @Test
    fun shutdownWaitsForInFlightNativeReloadBeforeClosingCommandServerAndTun() = runTest {
        val gate = ServiceReloadGate()
        val enteredNative = CompletableDeferred<Unit>()
        val finishNative = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()

        val reloadJob = launch {
            if (!gate.enterReload()) return@launch
            try {
                events += "native-start"
                enteredNative.complete(Unit)
                finishNative.await()
                events += "tun-established"
            } finally {
                gate.exitReload()
            }
        }

        enteredNative.await()
        val stopJob = launch {
            gate.beginStop()?.await()
            events += "close-tun"
            events += "close-command-server"
        }

        runCurrent()
        assertEquals(listOf("native-start"), events)

        finishNative.complete(Unit)
        reloadJob.join()
        stopJob.join()

        assertEquals(
            listOf("native-start", "tun-established", "close-tun", "close-command-server"),
            events,
        )
    }

    @Test
    fun awaitDrainInterruptsBlockedNativeReloadBeforeReleasingResources() = runTest {
        val gate = ServiceReloadGate()
        val enteredNative = CompletableDeferred<Unit>()
        val nativeCancelled = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()

        val reloadJob = launch {
            if (!gate.enterReload()) return@launch
            try {
                events += "native-start"
                enteredNative.complete(Unit)
                // Only returns once native cancellation is triggered by shutdown.
                nativeCancelled.await()
                events += "native-unwound"
            } finally {
                gate.exitReload()
            }
        }

        enteredNative.await()
        val stopJob = launch {
            gate.awaitDrain(
                interruptNative = {
                    events += "native-interrupt"
                    nativeCancelled.complete(Unit)
                },
            )
            events += "close-tun"
            events += "close-command-server"
        }

        reloadJob.join()
        stopJob.join()

        assertEquals(
            listOf("native-start", "native-interrupt", "native-unwound", "close-tun", "close-command-server"),
            events,
        )
    }

    @Test
    fun awaitDrainRetriesInterruptWhenNativeStartsAfterBeginStop() = runTest {
        val gate = ServiceReloadGate()
        val enteredReload = CompletableDeferred<Unit>()
        val allowNativeStart = CompletableDeferred<Unit>()
        val nativeCancelled = CompletableDeferred<Unit>()
        var inNative = false
        var interruptCalls = 0
        val events = mutableListOf<String>()

        val reloadJob = launch {
            if (!gate.enterReload()) return@launch
            try {
                enteredReload.complete(Unit)
                allowNativeStart.await()
                inNative = true
                events += "native-start"
                nativeCancelled.await()
                events += "native-unwound"
            } finally {
                gate.exitReload()
            }
        }

        enteredReload.await()
        val stopJob = launch {
            gate.awaitDrain(
                interruptNative = {
                    interruptCalls++
                    if (inNative) {
                        events += "native-interrupt"
                        nativeCancelled.complete(Unit)
                    }
                },
                retryIntervalMillis = 50L,
            )
            events += "release-resources"
        }

        runCurrent()
        assertEquals(1, interruptCalls)
        assertFalse(stopJob.isCompleted)

        allowNativeStart.complete(Unit)
        runCurrent()
        advanceTimeBy(50L)
        reloadJob.join()
        stopJob.join()

        assertEquals(2, interruptCalls)
        assertEquals(listOf("native-start", "native-interrupt", "native-unwound", "release-resources"), events)
    }

    @Test
    fun withInterruptingLockUnblocksManagementStopAndRespectsStoppingGate() = runTest {
        val gate = ServiceReloadGate()
        val mutex = Mutex()
        val enteredReload = CompletableDeferred<Unit>()
        val nativeCancelled = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()

        val reloadJob = launch {
            if (!gate.enterReload()) return@launch
            try {
                mutex.withLock {
                    events += "reload-native-start"
                    enteredReload.complete(Unit)
                    nativeCancelled.await()
                    events += "reload-native-unwound"
                }
            } finally {
                gate.exitReload()
            }
        }

        enteredReload.await()
        val managedStopJob = launch {
            if (!gate.enterReload()) return@launch
            try {
                gate.withInterruptingLock(
                    mutex = mutex,
                    interruptNative = {
                        events += "managed-interrupt"
                        nativeCancelled.complete(Unit)
                    },
                ) {
                    if (gate.isStopping()) {
                        events += "managed-stop-aborted"
                        return@withInterruptingLock
                    }
                    events += "managed-notification-closed"
                    events += "managed-close-service"
                }
            } finally {
                gate.exitReload()
            }
        }

        reloadJob.join()
        managedStopJob.join()

        assertEquals(
            listOf(
                "reload-native-start",
                "managed-interrupt",
                "reload-native-unwound",
                "managed-notification-closed",
                "managed-close-service",
            ),
            events,
        )

        // Once stop has begun, a late management stop is rejected before touching state or notifications.
        gate.beginStop()
        var touchedState = false
        if (gate.enterReload()) {
            touchedState = true
            gate.exitReload()
        }
        assertFalse(touchedState)
    }

    @Test
    fun reloadRejectedAfterStopBeginsAndAllowedAfterReset() {
        val gate = ServiceReloadGate()
        assertNull(gate.beginStop())
        assertFalse(gate.enterReload())
        assertTrue(gate.isStopping())

        gate.reset()
        assertFalse(gate.isStopping())
        assertTrue(gate.enterReload())
        gate.exitReload()
    }

    @Test
    fun stopAndWaitSkipsUnreachableOrphanedSocketWithoutTimeout() = runTest {
        var stopSent = 0
        BoxService.stopAndWaitInternal(
            isServiceActive = { false },
            isSocketReachable = { false },
            sendStop = { stopSent++ },
            waitStep = {},
        )
        assertEquals(0, stopSent)
    }

    @Test
    fun stopAndWaitWaitsForLiveSocketUntilShutdownCompletes() = runTest {
        var polls = 0
        var stopSent = 0
        BoxService.stopAndWaitInternal(
            isServiceActive = { false },
            isSocketReachable = {
                polls++
                polls < 3
            },
            sendStop = { stopSent++ },
            waitStep = {},
        )
        assertEquals(1, stopSent)
        assertEquals(3, polls)
    }

    @Test
    fun stopAndWaitRechecksServiceActiveAfterUnsuccessfulSocketProbe() = runTest {
        var serviceActive = false
        var stopSent = 0
        var probeCount = 0
        BoxService.stopAndWaitInternal(
            isServiceActive = { serviceActive },
            isSocketReachable = {
                probeCount++
                if (probeCount == 1) {
                    // Simulate service starting while the initial socket probe returns false.
                    serviceActive = true
                }
                false
            },
            sendStop = {
                stopSent++
            },
            waitStep = {
                // Service shuts down after receiving stop broadcast.
                serviceActive = false
            },
        )
        assertEquals(1, stopSent)
        assertEquals(2, probeCount)
    }

    @Test(expected = IllegalStateException::class)
    fun stopAndWaitTimesOutAfterMaxAttempts() = runTest {
        var polls = 0
        BoxService.stopAndWaitInternal(
            isServiceActive = { true },
            isSocketReachable = { false },
            sendStop = {},
            waitStep = { polls++ },
            maxAttempts = 3,
            timeoutMessage = { "timeout after $polls" },
        )
    }
}

package io.nekohasekai.sfa.bg

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext

/**
 * Coordinates in-flight service reload operations with service shutdown without holding
 * a monitor across suspending or native calls. Once [beginStop] is called, new reloads
 * are rejected and shutdown can interrupt and await in-flight native calls before
 * closing TUN or native command-server handles.
 */
internal class ServiceReloadGate {
    private val lock = Any()
    private var stopping = false
    private var activeReloads = 0
    private var drainedSignal: CompletableDeferred<Unit>? = null

    fun reset() {
        synchronized(lock) {
            stopping = false
        }
    }

    fun isStopping(): Boolean = synchronized(lock) { stopping }

    fun enterReload(): Boolean = synchronized(lock) {
        if (stopping) {
            false
        } else {
            activeReloads++
            true
        }
    }

    fun exitReload() {
        val signalToComplete: CompletableDeferred<Unit>?
        synchronized(lock) {
            if (activeReloads <= 0) return
            activeReloads--
            if (activeReloads == 0) {
                signalToComplete = drainedSignal
                drainedSignal = null
            } else {
                signalToComplete = null
            }
        }
        signalToComplete?.complete(Unit)
    }

    fun beginStop(): CompletableDeferred<Unit>? = synchronized(lock) {
        stopping = true
        if (activeReloads > 0) {
            drainedSignal ?: CompletableDeferred<Unit>().also { drainedSignal = it }
        } else {
            null
        }
    }

    suspend fun awaitDrain(
        awaitStartup: (suspend () -> Unit)? = null,
        interruptNative: (suspend () -> Unit)? = null,
        retryIntervalMillis: Long = 50L,
    ) {
        val drained = beginStop()
        if (awaitStartup == null && drained == null) return
        coroutineScope {
            val waiter = launch(start = CoroutineStart.UNDISPATCHED) {
                awaitStartup?.invoke()
                drained?.await()
            }
            val interrupter = if (interruptNative != null && waiter.isActive) {
                launch {
                    while (waiter.isActive) {
                        interruptNative()
                        if (waiter.isActive) {
                            delay(retryIntervalMillis)
                        }
                    }
                }
            } else {
                null
            }
            try {
                waiter.join()
            } finally {
                if (interrupter != null) {
                    withContext(NonCancellable) {
                        interrupter.cancelAndJoin()
                    }
                }
            }
        }
    }

    suspend fun withInterruptingLock(
        mutex: Mutex,
        interruptNative: suspend () -> Unit,
        retryIntervalMillis: Long = 50L,
        block: suspend () -> Unit,
    ) {
        if (!mutex.tryLock()) {
            var locked = false
            try {
                coroutineScope {
                    val acquired = CompletableDeferred<Unit>()
                    val interrupter = launch {
                        while (!acquired.isCompleted) {
                            interruptNative()
                            if (!acquired.isCompleted) {
                                delay(retryIntervalMillis)
                            }
                        }
                    }
                    try {
                        mutex.lock()
                        locked = true
                        acquired.complete(Unit)
                    } finally {
                        withContext(NonCancellable) {
                            interrupter.cancelAndJoin()
                        }
                    }
                }
            } catch (e: Throwable) {
                if (locked) {
                    mutex.unlock()
                }
                throw e
            }
        }
        try {
            block()
        } finally {
            mutex.unlock()
        }
    }
}

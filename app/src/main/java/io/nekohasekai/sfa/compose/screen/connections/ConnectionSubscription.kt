package io.nekohasekai.sfa.compose.screen.connections

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Tracks bounded exponential backoff for recoverable local connection-stream errors.
 * Native ConnectionEvents are applied synchronously in the callback so borrowed FFI
 * handles never outlive the callback; retries simply reconnect for a fresh snapshot.
 */
internal class ConnectionRetryBackoff(
    private val nowMillis: () -> Long = { System.nanoTime() / 1_000_000 },
    private val initialDelayMillis: Long = 1_000L,
    private val maxDelayMillis: Long = 30_000L,
    private val healthyWindowMillis: Long = 30_000L,
) {
    private val access = Any()
    private var retryDelay = initialDelayMillis
    private var firstEventAt: Long? = null

    fun reset() {
        synchronized(access) {
            retryDelay = initialDelayMillis
            firstEventAt = null
        }
    }

    fun onEventReceived() {
        synchronized(access) {
            if (firstEventAt == null) {
                firstEventAt = nowMillis()
            }
        }
    }

    fun nextRetryDelayMillis(message: String, isRemote: Boolean): Long? {
        if (!isRetryableConnectionError(message, isRemote)) {
            return null
        }
        synchronized(access) {
            // A handshake alone does not make a repeatedly failing stream healthy.
            if (firstEventAt?.let { nowMillis() - it >= healthyWindowMillis } == true) {
                retryDelay = initialDelayMillis
            }
            firstEventAt = null
            val delay = retryDelay
            retryDelay = (retryDelay * 2).coerceAtMost(maxDelayMillis)
            return delay
        }
    }
}

internal data class SessionErrorOutcome(
    val revision: Long,
    val retryDelayMillis: Long?,
    val isRemote: Boolean,
)

/**
 * Owns per-attempt connection stores and guards every callback against stale sessions.
 * Revision publication and retry accounting happen inside the generation-validated critical
 * section so delayed handle teardown outside the lock can never regress the published
 * revision or corrupt backoff state for a newer session.
 */
internal class ConnectionSessionManager<S>(
    private val closeStore: (S) -> Unit,
) {
    private class Session<S>(
        val generation: Long,
        val isRemote: Boolean,
        var store: S? = null,
    )

    private val lock = Any()
    private var generation = 0L
    private var revision = 0L
    private var activeSession: Session<S>? = null
    private val _revisionUpdates = MutableStateFlow(0L)
    val revisionUpdates: StateFlow<Long> = _revisionUpdates.asStateFlow()

    private fun publishRevisionLocked(): Long {
        val next = ++revision
        _revisionUpdates.update { current -> maxOf(current, next) }
        return next
    }

    fun beginSession(isRemote: Boolean, retryBackoff: ConnectionRetryBackoff? = null): Pair<Long, Long> {
        val previousStore: S?
        val newGeneration: Long
        val newRevision: Long
        synchronized(lock) {
            previousStore = activeSession?.store
            newGeneration = ++generation
            activeSession = Session(newGeneration, isRemote)
            retryBackoff?.reset()
            newRevision = publishRevisionLocked()
        }
        if (previousStore != null) {
            closeStore(previousStore)
        }
        return newGeneration to newRevision
    }

    fun clearActiveSession(retryBackoff: ConnectionRetryBackoff? = null): Long {
        val previousStore: S?
        val newRevision: Long
        synchronized(lock) {
            previousStore = activeSession?.store
            generation++
            activeSession = null
            retryBackoff?.reset()
            newRevision = publishRevisionLocked()
        }
        if (previousStore != null) {
            closeStore(previousStore)
        }
        return newRevision
    }

    fun isCurrent(sessionGeneration: Long): Boolean = synchronized(lock) {
        activeSession?.generation == sessionGeneration
    }

    fun currentRevision(): Long = synchronized(lock) { revision }

    fun applyEvent(
        sessionGeneration: Long,
        createStore: () -> S,
        apply: (S) -> Unit,
        retryBackoff: ConnectionRetryBackoff? = null,
    ): Long? = synchronized(lock) {
        val session = activeSession ?: return null
        if (session.generation != sessionGeneration) return null
        val store = session.store ?: createStore().also { session.store = it }
        apply(store)
        retryBackoff?.onEventReceived()
        publishRevisionLocked()
    }

    fun onSessionDisconnected(sessionGeneration: Long): Long? {
        val detachedStore: S?
        val newRevision: Long
        synchronized(lock) {
            val session = activeSession ?: return null
            if (session.generation != sessionGeneration) return null
            detachedStore = session.store
            session.store = null
            newRevision = publishRevisionLocked()
        }
        if (detachedStore != null) {
            closeStore(detachedStore)
        }
        return newRevision
    }

    fun onSessionError(
        sessionGeneration: Long,
        message: String,
        retryBackoff: ConnectionRetryBackoff,
    ): SessionErrorOutcome? {
        val detachedStore: S?
        val newRevision: Long
        val isRemote: Boolean
        val delayMillis: Long?
        synchronized(lock) {
            val session = activeSession ?: return null
            if (session.generation != sessionGeneration) return null
            isRemote = session.isRemote
            detachedStore = session.store
            session.store = null
            delayMillis = retryBackoff.nextRetryDelayMillis(message, isRemote)
            if (delayMillis == null) {
                generation++
                activeSession = null
            }
            newRevision = publishRevisionLocked()
        }
        if (detachedStore != null) {
            closeStore(detachedStore)
        }
        return SessionErrorOutcome(newRevision, delayMillis, isRemote)
    }

    fun <R> withActiveStore(block: (S) -> R): R? = synchronized(lock) {
        activeSession?.store?.let(block)
    }
}

// Remote errors follow the monitor's no-retry policy; local streams may recover.
internal fun isRetryableConnectionError(message: String, isRemote: Boolean = false): Boolean = !isRemote && listOf(
    "Unauthenticated",
    "PermissionDenied",
    "InvalidArgument",
    "Unimplemented",
).none { message.contains("code = $it ") }

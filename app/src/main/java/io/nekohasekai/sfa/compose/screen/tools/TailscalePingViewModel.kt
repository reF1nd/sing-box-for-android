package io.nekohasekai.sfa.compose.screen.tools

import androidx.lifecycle.viewModelScope
import io.nekohasekai.libbox.TailscalePingHandler
import io.nekohasekai.libbox.TailscalePingResult
import io.nekohasekai.libbox.TailscalePingSession
import io.nekohasekai.sfa.compose.base.BaseViewModel
import io.nekohasekai.sfa.utils.CommandTarget
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class TailscalePingState(
    val isRunning: Boolean = false,
    val hasResult: Boolean = false,
    val latencyMs: Double = 0.0,
    val isDirect: Boolean = false,
    val derpRegionCode: String = "",
    val endpoint: String = "",
    val peerRelay: String = "",
    val error: String = "",
    val latencyHistory: List<Float> = emptyList(),
)

class TailscalePingViewModel : BaseViewModel<TailscalePingState, Nothing>() {
    private val maxHistorySize = 30
    private val sessionLock = Any()
    private var pingSession: TailscalePingSession? = null
    private var sessionGeneration = 0L
    private var sessionActive = false

    override fun createInitialState() = TailscalePingState()

    fun startPing(endpointTag: String, peerIP: String) {
        val previous: TailscalePingSession?
        val generation: Long
        synchronized(sessionLock) {
            generation = ++sessionGeneration
            sessionActive = true
            previous = pingSession
            pingSession = null
        }
        previous?.let(::closeSessionAsync)
        updateState {
            copy(
                isRunning = true,
                hasResult = false,
                error = "",
                latencyHistory = emptyList(),
            )
        }

        viewModelScope.launch(Dispatchers.IO) {
            try {
                val session =
                    CommandTarget.useStandaloneClient {
                        it.startTailscalePing(
                            endpointTag,
                            peerIP,
                            object : TailscalePingHandler {
                                override fun onPingResult(result: TailscalePingResult) {
                                    viewModelScope.launch {
                                        if (!isCurrentSession(generation)) return@launch
                                        if (result.error.isNotEmpty()) {
                                            updateState { copy(error = result.error) }
                                            return@launch
                                        }
                                        val newHistory = currentState.latencyHistory.toMutableList()
                                        newHistory.add(result.latencyMs.toFloat())
                                        if (newHistory.size > maxHistorySize) {
                                            newHistory.removeFirstOrNull()
                                        }
                                        updateState {
                                            copy(
                                                hasResult = true,
                                                latencyMs = result.latencyMs,
                                                isDirect = result.isDirect,
                                                derpRegionCode = result.derpRegionCode,
                                                endpoint = result.endpoint,
                                                peerRelay = result.peerRelay,
                                                error = "",
                                                latencyHistory = newHistory,
                                            )
                                        }
                                    }
                                }

                                override fun onError(message: String) {
                                    viewModelScope.launch {
                                        if (!closeCurrentSessionIfMatches(generation)) return@launch
                                        updateState { copy(isRunning = false) }
                                    }
                                }
                            },
                        )
                    }
                if (session != null) {
                    setCurrentSession(generation, session)
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    if (!closeCurrentSessionIfMatches(generation)) return@withContext
                    updateState { copy(isRunning = false) }
                }
            }
        }
    }

    private fun isCurrentSession(generation: Long): Boolean = synchronized(sessionLock) {
        sessionGeneration == generation && sessionActive
    }

    @OptIn(DelicateCoroutinesApi::class)
    private fun closeSessionAsync(session: TailscalePingSession) {
        GlobalScope.launch(Dispatchers.IO) {
            runCatching { session.use { it.goClose() } }
        }
    }

    private fun closeCurrentSessionIfMatches(generation: Long): Boolean {
        val current: TailscalePingSession?
        synchronized(sessionLock) {
            if (sessionGeneration != generation || !sessionActive) return false
            sessionActive = false
            current = pingSession
            pingSession = null
        }
        current?.let(::closeSessionAsync)
        return true
    }

    private fun setCurrentSession(generation: Long, session: TailscalePingSession) {
        val toClose: TailscalePingSession? = synchronized(sessionLock) {
            if (sessionGeneration == generation && sessionActive) {
                val previous = pingSession
                pingSession = session
                previous
            } else {
                session
            }
        }
        toClose?.let(::closeSessionAsync)
    }

    fun stopPing() {
        val current: TailscalePingSession?
        synchronized(sessionLock) {
            sessionGeneration++
            sessionActive = false
            current = pingSession
            pingSession = null
        }
        current?.let(::closeSessionAsync)
        updateState { copy(isRunning = false) }
    }

    override fun onCleared() {
        super.onCleared()
        stopPing()
    }
}

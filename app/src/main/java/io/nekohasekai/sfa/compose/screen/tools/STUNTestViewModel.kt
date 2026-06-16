package io.nekohasekai.sfa.compose.screen.tools

import androidx.lifecycle.viewModelScope
import io.nekohasekai.libbox.Libbox
import io.nekohasekai.libbox.STUNTestHandler
import io.nekohasekai.libbox.STUNTestProgress
import io.nekohasekai.libbox.STUNTestResult
import io.nekohasekai.libbox.STUNTestSession
import io.nekohasekai.sfa.compose.base.BaseViewModel
import io.nekohasekai.sfa.utils.CommandTarget
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class STUNTestState(
    val phase: Int = -1,
    val externalAddr: String = "",
    val latencyMs: Int = 0,
    val natMapping: Int = 0,
    val natFiltering: Int = 0,
    val natTypeSupported: Boolean = false,
    val isRunning: Boolean = false,
    val server: String = Libbox.STUNDefaultServer,
    val selectedOutbound: String = "",
)

class STUNTestViewModel : BaseViewModel<STUNTestState, Nothing>() {
    private val sessionLock = Any()
    private var standaloneTest: io.nekohasekai.libbox.STUNTest? = null
    private var stunSession: STUNTestSession? = null
    private var sessionGeneration = 0L
    private var sessionActive = false

    override fun createInitialState() = STUNTestState()

    fun updateServer(server: String) {
        updateState { copy(server = server) }
    }

    fun selectOutbound(tag: String) {
        updateState { copy(selectedOutbound = tag) }
    }

    fun onVpnDisconnected() {
        cancelTest()
        updateState { copy(selectedOutbound = "") }
    }

    fun startTest(vpnRunning: Boolean) {
        val previousSession: STUNTestSession?
        val previousStandalone: io.nekohasekai.libbox.STUNTest?
        val generation: Long
        synchronized(sessionLock) {
            generation = ++sessionGeneration
            sessionActive = true
            previousSession = stunSession
            stunSession = null
            previousStandalone = standaloneTest
            standaloneTest = null
        }
        previousSession?.let(::closeSessionAsync)
        previousStandalone?.let(::cancelStandaloneTestAsync)
        updateState {
            copy(
                phase = -1,
                externalAddr = "",
                latencyMs = 0,
                natMapping = 0,
                natFiltering = 0,
                natTypeSupported = false,
                isRunning = true,
            )
        }

        val server = currentState.server
        val outboundTag = currentState.selectedOutbound
        val handler = createHandler(generation)

        if (vpnRunning) {
            viewModelScope.launch(Dispatchers.IO) {
                try {
                    val newSession =
                        CommandTarget.standaloneClient()
                            .startSTUNTest(server, outboundTag, handler)
                    setCurrentSession(generation, newSession)
                } catch (e: Exception) {
                    withContext(Dispatchers.Main) {
                        if (!closeCurrentSessionIfMatches(generation)) return@withContext
                        updateState { copy(isRunning = false) }
                        sendError(e)
                    }
                }
            }
        } else {
            val test = Libbox.newSTUNTest()
            val installed = synchronized(sessionLock) {
                if (sessionGeneration == generation && sessionActive) {
                    standaloneTest = test
                    true
                } else {
                    false
                }
            }
            if (!installed) {
                cancelStandaloneTestAsync(test)
                return
            }
            launch {
                withContext(Dispatchers.IO) {
                    val isOwner = synchronized(sessionLock) {
                        standaloneTest === test && sessionGeneration == generation && sessionActive
                    }
                    if (!isOwner) return@withContext
                    test.start(server, handler)
                }
            }
        }
    }

    private fun isCurrentSession(generation: Long): Boolean = synchronized(sessionLock) {
        sessionGeneration == generation && sessionActive
    }

    @OptIn(DelicateCoroutinesApi::class)
    private fun closeSessionAsync(session: STUNTestSession) {
        GlobalScope.launch(Dispatchers.IO) {
            runCatching {
                session.close()
            }
        }
    }

    @OptIn(DelicateCoroutinesApi::class)
    private fun cancelStandaloneTestAsync(test: io.nekohasekai.libbox.STUNTest) {
        GlobalScope.launch(Dispatchers.IO) {
            runCatching {
                test.cancel()
            }
        }
    }

    private fun closeCurrentSessionIfMatches(generation: Long): Boolean {
        val currentSession: STUNTestSession?
        val currentStandalone: io.nekohasekai.libbox.STUNTest?
        synchronized(sessionLock) {
            if (sessionGeneration != generation || !sessionActive) return false
            sessionActive = false
            currentSession = stunSession
            stunSession = null
            currentStandalone = standaloneTest
            standaloneTest = null
        }
        currentSession?.let(::closeSessionAsync)
        currentStandalone?.let(::cancelStandaloneTestAsync)
        return true
    }

    private fun setCurrentSession(generation: Long, session: STUNTestSession) {
        val toClose: STUNTestSession? = synchronized(sessionLock) {
            if (sessionGeneration == generation && sessionActive) {
                val previous = stunSession
                stunSession = session
                previous
            } else {
                session
            }
        }
        toClose?.let(::closeSessionAsync)
    }

    fun cancelTest() {
        val currentSession: STUNTestSession?
        val currentStandalone: io.nekohasekai.libbox.STUNTest?
        synchronized(sessionLock) {
            sessionGeneration++
            sessionActive = false
            currentSession = stunSession
            stunSession = null
            currentStandalone = standaloneTest
            standaloneTest = null
        }
        currentSession?.let(::closeSessionAsync)
        currentStandalone?.let(::cancelStandaloneTestAsync)
        updateState { copy(isRunning = false) }
    }

    override fun onCleared() {
        cancelTest()
        super.onCleared()
    }

    private fun createHandler(generation: Long): STUNTestHandler {
        return object : STUNTestHandler {
            override fun onProgress(progress: STUNTestProgress?) {
                progress ?: return
                viewModelScope.launch {
                    if (!isCurrentSession(generation)) return@launch
                    updateState {
                        copy(
                            phase = progress.phase.toInt(),
                            externalAddr = progress.externalAddr,
                            latencyMs = progress.latencyMs.toInt(),
                            natMapping = progress.natMapping.toInt(),
                            natFiltering = progress.natFiltering.toInt(),
                        )
                    }
                }
            }

            override fun onResult(result: STUNTestResult?) {
                result ?: return
                viewModelScope.launch {
                    if (!closeCurrentSessionIfMatches(generation)) return@launch
                    updateState {
                        copy(
                            phase = Libbox.STUNPhaseDone.toInt(),
                            isRunning = false,
                            externalAddr = result.externalAddr,
                            latencyMs = result.latencyMs.toInt(),
                            natMapping = result.natMapping.toInt(),
                            natFiltering = result.natFiltering.toInt(),
                            natTypeSupported = result.natTypeSupported,
                        )
                    }
                }
            }

            override fun onError(message: String?) {
                viewModelScope.launch {
                    if (!closeCurrentSessionIfMatches(generation)) return@launch
                    updateState { copy(isRunning = false) }
                    if (!message.isNullOrEmpty()) {
                        sendErrorMessage(message)
                    }
                }
            }
        }
    }
}

package io.nekohasekai.sfa.compose.screen.tools

import android.content.Context
import android.net.ConnectivityManager
import androidx.lifecycle.viewModelScope
import io.nekohasekai.libbox.NetworkQualityDefaultConfigURL
import io.nekohasekai.libbox.NetworkQualityPhaseDone
import io.nekohasekai.libbox.NetworkQualityProgress
import io.nekohasekai.libbox.NetworkQualityResult
import io.nekohasekai.libbox.NetworkQualityTestHandler
import io.nekohasekai.libbox.NetworkQualityTestSession
import io.nekohasekai.libbox.newNetworkQualityTest
import io.nekohasekai.sfa.R
import io.nekohasekai.sfa.compose.base.BaseViewModel
import io.nekohasekai.sfa.utils.CommandTarget
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class MaxRuntimeOption(val seconds: Int, val labelRes: Int) {
    THIRTY(30, R.string.network_quality_max_runtime_30s),
    SIXTY(60, R.string.network_quality_max_runtime_60s),
}

data class NetworkQualityState(
    val phase: Int = -1,
    val idleLatencyMs: Int = 0,
    val downloadCapacity: Long = 0,
    val uploadCapacity: Long = 0,
    val downloadRPM: Int = 0,
    val uploadRPM: Int = 0,
    val downloadCapacityAccuracy: Int = 0,
    val uploadCapacityAccuracy: Int = 0,
    val downloadRPMAccuracy: Int = 0,
    val uploadRPMAccuracy: Int = 0,
    val isRunning: Boolean = false,
    val configURL: String = NetworkQualityDefaultConfigURL,
    val serial: Boolean = false,
    val http3: Boolean = false,
    val maxRuntime: MaxRuntimeOption = MaxRuntimeOption.THIRTY,
    val selectedOutbound: String = "",
    val showMeteredWarning: Boolean = false,
)

class NetworkQualityViewModel : BaseViewModel<NetworkQualityState, Nothing>() {
    private val sessionLock = Any()
    private var standaloneTest: io.nekohasekai.libbox.NetworkQualityTest? = null
    private var nqSession: NetworkQualityTestSession? = null
    private var sessionGeneration = 0L
    private var sessionActive = false

    override fun createInitialState() = NetworkQualityState()

    fun updateConfigURL(url: String) {
        updateState { copy(configURL = url) }
    }

    fun selectOutbound(tag: String) {
        updateState { copy(selectedOutbound = tag) }
    }

    fun setSerial(value: Boolean) {
        updateState { copy(serial = value) }
    }

    fun setHttp3(value: Boolean) {
        updateState { copy(http3 = value) }
    }

    fun setMaxRuntime(option: MaxRuntimeOption) {
        updateState { copy(maxRuntime = option) }
    }

    fun onVpnDisconnected() {
        cancelTest()
        updateState { copy(selectedOutbound = "") }
    }

    fun requestStartTest(context: Context, vpnRunning: Boolean) {
        val connectivityManager =
            context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        if (connectivityManager.isActiveNetworkMetered) {
            updateState { copy(showMeteredWarning = true) }
        } else {
            startTest(vpnRunning)
        }
    }

    fun dismissMeteredWarning() {
        updateState { copy(showMeteredWarning = false) }
    }

    fun confirmMeteredStart(vpnRunning: Boolean) {
        updateState { copy(showMeteredWarning = false) }
        startTest(vpnRunning)
    }

    private fun startTest(vpnRunning: Boolean) {
        val previousSession: NetworkQualityTestSession?
        val previousStandalone: io.nekohasekai.libbox.NetworkQualityTest?
        val generation: Long
        synchronized(sessionLock) {
            generation = ++sessionGeneration
            sessionActive = true
            previousSession = nqSession
            nqSession = null
            previousStandalone = standaloneTest
            standaloneTest = null
        }
        previousSession?.let(::closeSessionAsync)
        previousStandalone?.let(::cancelStandaloneTestAsync)
        updateState {
            copy(
                phase = -1,
                idleLatencyMs = 0,
                downloadCapacity = 0,
                uploadCapacity = 0,
                downloadRPM = 0,
                uploadRPM = 0,
                downloadCapacityAccuracy = 0,
                uploadCapacityAccuracy = 0,
                downloadRPMAccuracy = 0,
                uploadRPMAccuracy = 0,
                isRunning = true,
            )
        }

        val configURL = currentState.configURL
        val outboundTag = currentState.selectedOutbound
        val serial = currentState.serial
        val http3 = currentState.http3
        val maxRuntimeSeconds = currentState.maxRuntime.seconds
        val handler = createHandler(generation)

        if (vpnRunning) {
            viewModelScope.launch(Dispatchers.IO) {
                try {
                    val session =
                        CommandTarget.useStandaloneClient {
                            it.startNetworkQualityTest(
                                configURL,
                                outboundTag,
                                serial,
                                maxRuntimeSeconds,
                                http3,
                                handler,
                            )
                        }
                    if (session != null) {
                        setCurrentSession(generation, session)
                    }
                } catch (e: Exception) {
                    withContext(Dispatchers.Main) {
                        if (!closeCurrentSessionIfMatches(generation)) return@withContext
                        updateState { copy(isRunning = false) }
                        sendError(e)
                    }
                }
            }
        } else {
            val test = checkNotNull(newNetworkQualityTest())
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
                    try {
                        test.start(configURL, serial, maxRuntimeSeconds, http3, handler)
                    } catch (e: IllegalStateException) {
                        val stillOwner = synchronized(sessionLock) {
                            standaloneTest === test && sessionGeneration == generation && sessionActive
                        }
                        if (stillOwner) throw e
                    }
                }
            }
        }
    }

    private fun isCurrentSession(generation: Long): Boolean = synchronized(sessionLock) {
        sessionGeneration == generation && sessionActive
    }

    @OptIn(DelicateCoroutinesApi::class)
    private fun closeSessionAsync(session: NetworkQualityTestSession) {
        GlobalScope.launch(Dispatchers.IO) {
            runCatching { session.use { it.goClose() } }
        }
    }

    @OptIn(DelicateCoroutinesApi::class)
    private fun cancelStandaloneTestAsync(test: io.nekohasekai.libbox.NetworkQualityTest) {
        GlobalScope.launch(Dispatchers.IO) {
            runCatching { test.use { it.cancel() } }
        }
    }

    private fun closeCurrentSessionIfMatches(generation: Long): Boolean {
        val currentSession: NetworkQualityTestSession?
        val currentStandalone: io.nekohasekai.libbox.NetworkQualityTest?
        synchronized(sessionLock) {
            if (sessionGeneration != generation || !sessionActive) return false
            sessionActive = false
            currentSession = nqSession
            nqSession = null
            currentStandalone = standaloneTest
            standaloneTest = null
        }
        currentSession?.let(::closeSessionAsync)
        currentStandalone?.let(::cancelStandaloneTestAsync)
        return true
    }

    private fun setCurrentSession(generation: Long, session: NetworkQualityTestSession) {
        val toClose: NetworkQualityTestSession? = synchronized(sessionLock) {
            if (sessionGeneration == generation && sessionActive) {
                val previous = nqSession
                nqSession = session
                previous
            } else {
                session
            }
        }
        toClose?.let(::closeSessionAsync)
    }

    fun cancelTest() {
        val currentSession: NetworkQualityTestSession?
        val currentStandalone: io.nekohasekai.libbox.NetworkQualityTest?
        synchronized(sessionLock) {
            sessionGeneration++
            sessionActive = false
            currentSession = nqSession
            nqSession = null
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

    private fun createHandler(generation: Long): NetworkQualityTestHandler {
        return object : NetworkQualityTestHandler {
            override fun onProgress(progress: NetworkQualityProgress) {
                viewModelScope.launch {
                    if (!isCurrentSession(generation)) return@launch
                    updateState {
                        copy(
                            phase = progress.phase,
                            idleLatencyMs = progress.idleLatencyMs,
                            downloadCapacity = progress.downloadCapacity,
                            uploadCapacity = progress.uploadCapacity,
                            downloadRPM = progress.downloadRPM,
                            uploadRPM = progress.uploadRPM,
                            downloadCapacityAccuracy = progress.downloadCapacityAccuracy,
                            uploadCapacityAccuracy = progress.uploadCapacityAccuracy,
                            downloadRPMAccuracy = progress.downloadRPMAccuracy,
                            uploadRPMAccuracy = progress.uploadRPMAccuracy,
                        )
                    }
                }
            }

            override fun onResult(result: NetworkQualityResult) {
                viewModelScope.launch {
                    if (!closeCurrentSessionIfMatches(generation)) return@launch
                    updateState {
                        copy(
                            phase = NetworkQualityPhaseDone,
                            idleLatencyMs = result.idleLatencyMs,
                            downloadCapacity = result.downloadCapacity,
                            uploadCapacity = result.uploadCapacity,
                            downloadRPM = result.downloadRPM,
                            uploadRPM = result.uploadRPM,
                            downloadCapacityAccuracy = result.downloadCapacityAccuracy,
                            uploadCapacityAccuracy = result.uploadCapacityAccuracy,
                            downloadRPMAccuracy = result.downloadRPMAccuracy,
                            uploadRPMAccuracy = result.uploadRPMAccuracy,
                            isRunning = false,
                        )
                    }
                }
            }

            override fun onError(message: String) {
                viewModelScope.launch {
                    if (!closeCurrentSessionIfMatches(generation)) return@launch
                    updateState { copy(isRunning = false) }
                    if (message.isNotEmpty()) {
                        sendErrorMessage(message)
                    }
                }
            }
        }
    }
}

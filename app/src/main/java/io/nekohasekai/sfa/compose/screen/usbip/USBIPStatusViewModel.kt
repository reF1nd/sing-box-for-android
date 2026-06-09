package io.nekohasekai.sfa.compose.screen.usbip

import androidx.lifecycle.viewModelScope
import io.nekohasekai.libbox.USBIPServerStatus
import io.nekohasekai.libbox.USBIPServerStatusHandler
import io.nekohasekai.libbox.USBIPServerStatusSubscription
import io.nekohasekai.libbox.USBIPServerStatusUpdate
import io.nekohasekai.libbox.USBSharedDevice
import io.nekohasekai.sfa.compose.base.BaseViewModel
import io.nekohasekai.sfa.constant.Status
import io.nekohasekai.sfa.utils.AppLifecycleObserver
import io.nekohasekai.sfa.utils.CommandTarget
import io.nekohasekai.sfa.utils.RemoteControlManager
import io.nekohasekai.sfa.utils.StreamSubscription
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

data class UsbSharedInterfaceData(
    val interfaceClass: Int,
    val interfaceSubClass: Int,
    val interfaceProtocol: Int,
)

data class UsbSharedDeviceData(
    val busId: String,
    val stableId: String,
    val backend: Int,
    val state: Int,
    val deviceId: String,
    val busNum: Int,
    val devNum: Int,
    val speed: Int,
    val vendorId: Int,
    val productId: Int,
    val bcdDevice: Int,
    val deviceClass: Int,
    val deviceSubClass: Int,
    val deviceProtocol: Int,
    val configurationValue: Int,
    val numConfigurations: Int,
    val serial: String,
    val product: String,
    val interfaces: List<UsbSharedInterfaceData>,
) {
    val key: String get() = stableId.ifEmpty { busId }
}

data class UsbipServerData(
    val serverTag: String,
    val readOnly: Boolean,
    val devices: List<UsbSharedDeviceData>,
)

data class USBIPStatusState(
    val servers: List<UsbipServerData> = emptyList(),
    val isSubscribed: Boolean = false,
)

class USBIPStatusViewModel : BaseViewModel<USBIPStatusState, Nothing>() {
    companion object {
        private const val MIN_API_VERSION_USBIP = 2
    }

    private val statusSubscription = StreamSubscription<USBIPServerStatusSubscription> { it.use { sub -> sub.goClose() } }

    private val routeActiveFlow = MutableStateFlow(false)
    private val serviceStatusFlow = MutableStateFlow(Status.Stopped)

    override fun createInitialState() = USBIPStatusState()

    init {
        viewModelScope.launch {
            combine(
                AppLifecycleObserver.isForeground,
                RemoteControlManager.remoteServer,
                routeActiveFlow,
                serviceStatusFlow,
            ) { foreground, remoteServer, routeActive, status ->
                SubscriptionTarget(
                    active = foreground && routeActive && (remoteServer != null || status == Status.Started),
                    remoteServerId = remoteServer?.id,
                )
            }.distinctUntilChanged().collect { target ->
                cancel()
                if (target.active) {
                    subscribe()
                }
            }
        }
    }

    private data class SubscriptionTarget(val active: Boolean, val remoteServerId: Long?)

    fun updateRouteState(active: Boolean, status: Status) {
        routeActiveFlow.value = active
        serviceStatusFlow.value = status
    }

    fun subscribe() {
        if (currentState.isSubscribed) return
        val token = statusSubscription.open()
        updateState { copy(isSubscribed = true) }

        viewModelScope.launch(Dispatchers.IO) {
            try {
                val session = CommandTarget.useStandaloneClient { client ->
                    if (client.getAPIVersion() < MIN_API_VERSION_USBIP) {
                        viewModelScope.launch {
                            if (!statusSubscription.discard(token)) return@launch
                            updateState { copy(servers = emptyList(), isSubscribed = false) }
                        }
                        return@useStandaloneClient null
                    }
                    client.subscribeUSBIPServerStatus(
                        object : USBIPServerStatusHandler {
                            override fun onStatusUpdate(status: USBIPServerStatusUpdate) {
                                val servers = convertUpdate(status)
                                viewModelScope.launch {
                                    if (!statusSubscription.isCurrent(token) || !currentState.isSubscribed) return@launch
                                    updateState { copy(servers = servers) }
                                }
                            }

                            override fun onError(message: String) {
                                viewModelScope.launch {
                                    if (!statusSubscription.discard(token)) return@launch
                                    updateState { copy(servers = emptyList(), isSubscribed = false) }
                                    sendErrorMessage(message)
                                }
                            }
                        },
                    )
                }
                if (session != null) {
                    statusSubscription.store(token, session)
                }
            } catch (_: Exception) {
                viewModelScope.launch {
                    if (!statusSubscription.discard(token)) return@launch
                    updateState { copy(servers = emptyList(), isSubscribed = false) }
                }
            }
        }
    }

    fun cancel() {
        statusSubscription.close()
        updateState { copy(servers = emptyList(), isSubscribed = false) }
    }

    fun server(tag: String): UsbipServerData? = currentState.servers.firstOrNull { it.serverTag == tag }

    override fun onCleared() {
        cancel()
        super.onCleared()
    }

    private fun convertUpdate(status: USBIPServerStatusUpdate): List<UsbipServerData> = status.servers.map(::convertServer)

    private fun convertServer(server: USBIPServerStatus): UsbipServerData = UsbipServerData(
        serverTag = server.serverTag,
        readOnly = server.readOnly,
        devices = server.devices.map(::convertDevice),
    )

    private fun convertDevice(device: USBSharedDevice): UsbSharedDeviceData = UsbSharedDeviceData(
        busId = device.busID,
        stableId = device.stableID,
        backend = device.backend,
        state = device.state,
        deviceId = device.deviceID,
        busNum = device.busNum,
        devNum = device.devNum,
        speed = device.speed,
        vendorId = device.vendorID,
        productId = device.productID,
        bcdDevice = device.bcdDevice,
        deviceClass = device.deviceClass,
        deviceSubClass = device.deviceSubClass,
        deviceProtocol = device.deviceProtocol,
        configurationValue = device.configurationValue,
        numConfigurations = device.numConfigurations,
        serial = device.serial,
        product = device.product,
        interfaces = device.interfaces.map { iface ->
            UsbSharedInterfaceData(
                interfaceClass = iface.interfaceClass,
                interfaceSubClass = iface.interfaceSubClass,
                interfaceProtocol = iface.interfaceProtocol,
            )
        },
    )
}

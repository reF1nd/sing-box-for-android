package io.nekohasekai.sfa.bg

import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.util.Log
import io.nekohasekai.libbox.InterfaceUpdateListenerRef
import io.nekohasekai.sfa.Application
import java.net.NetworkInterface
import java.util.concurrent.atomic.AtomicReference

object DefaultNetworkMonitor {
    private const val TAG = "DefaultNetworkMonitor"

    internal data class DefaultNetworkState(
        val network: Network? = null,
        val linkProperties: LinkProperties? = null,
        val networkCapabilities: NetworkCapabilities? = null,
    )

    private val defaultNetworkState = AtomicReference(DefaultNetworkState())
    val defaultNetwork: Network?
        get() = defaultNetworkState.get().network

    internal fun currentState(): DefaultNetworkState = defaultNetworkState.get()

    private val lock = Any()

    @Volatile
    private var listener: CloseableLease<InterfaceUpdateListenerRef>? = null

    suspend fun start() {
        val initialState = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val currentNetwork = Application.connectivity.activeNetwork
            val capabilities = currentNetwork?.let(Application.connectivity::getNetworkCapabilities)
            if (currentNetwork != null && capabilities != null && !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                DefaultNetworkState(
                    currentNetwork,
                    Application.connectivity.getLinkProperties(currentNetwork),
                    capabilities,
                )
            } else {
                DefaultNetworkState()
            }
        } else {
            DefaultNetworkState()
        }
        defaultNetworkState.set(initialState)
        DefaultNetworkListener.start(this) { network, linkProperties, networkCapabilities ->
            defaultNetworkState.set(DefaultNetworkState(network, linkProperties, networkCapabilities))
            checkDefaultInterfaceUpdate(network, linkProperties)
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            DefaultNetworkListener.get()
        }
    }

    suspend fun stop() {
        DefaultNetworkListener.stop(this)
        defaultNetworkState.set(DefaultNetworkState())
        setListener(null)
    }

    suspend fun require(): Network {
        val network = defaultNetwork
        if (network != null) {
            return network
        }
        return DefaultNetworkListener.get()
    }

    fun setListener(listener: InterfaceUpdateListenerRef?) {
        val previous: CloseableLease<InterfaceUpdateListenerRef>?
        val current: CloseableLease<InterfaceUpdateListenerRef>?
        synchronized(lock) {
            previous = this.listener
            if (previous != null && previous.value === listener) {
                return
            }
            current = listener?.let(::CloseableLease)
            this.listener = current
        }
        previous?.close()
        if (current != null) {
            val state = defaultNetworkState.get()
            checkDefaultInterfaceUpdate(state.network, state.linkProperties)
        }
    }

    private fun checkDefaultInterfaceUpdate(newNetwork: Network?, linkProperties: LinkProperties?) {
        val listener = listener ?: return
        if (newNetwork == null) {
            listener.use { it.updateDefaultInterface("", -1, false, false) }
            return
        }
        val interfaceName = linkProperties?.interfaceName ?: return
        repeat(10) {
            if (listener.isClosed) return
            val interfaceIndex =
                try {
                    NetworkInterface.getByName(interfaceName).index
                } catch (e: Exception) {
                    Thread.sleep(100)
                    return@repeat
                }
            listener.use { it.updateDefaultInterface(interfaceName, interfaceIndex, false, false) }
            return
        }
        Log.w(TAG, "failed to resolve interface index for $interfaceName")
    }
}

internal class CloseableLease<T : AutoCloseable>(val value: T) {
    private var active = 1

    @Volatile
    var isClosed = false
        private set

    fun <R> use(block: (T) -> R): R? {
        synchronized(this) {
            if (isClosed) return null
            active++
        }
        return try {
            block(value)
        } finally {
            val shouldClose = synchronized(this) {
                --active == 0
            }
            if (shouldClose) {
                value.close()
            }
        }
    }

    fun close() {
        val shouldClose = synchronized(this) {
            if (isClosed) return
            isClosed = true
            --active == 0
        }
        if (shouldClose) {
            value.close()
        }
    }
}

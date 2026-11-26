package io.nekohasekai.sfa.bg

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.MutableLiveData
import io.nekohasekai.libbox.CommandServer
import io.nekohasekai.libbox.CommandServerHandler
import io.nekohasekai.libbox.Notification
import io.nekohasekai.libbox.OverrideOptions
import io.nekohasekai.libbox.PlatformInterface
import io.nekohasekai.libbox.SystemProxyStatus
import io.nekohasekai.libbox.discardPowerReportDraft
import io.nekohasekai.libbox.newCommandServer
import io.nekohasekai.libbox.promoteOOMDraft
import io.nekohasekai.sfa.Application
import io.nekohasekai.sfa.R
import io.nekohasekai.sfa.compose.MainActivity
import io.nekohasekai.sfa.constant.Action
import io.nekohasekai.sfa.constant.Alert
import io.nekohasekai.sfa.constant.Status
import io.nekohasekai.sfa.database.ProfileManager
import io.nekohasekai.sfa.database.Settings
import io.nekohasekai.sfa.ktx.hasPermission
import io.nekohasekai.sfa.utils.AppLanguage
import io.nekohasekai.sfa.vendor.Vendor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

class BoxService(private val service: Service, private val platformInterface: PlatformInterface) : CommandServerHandler {
    companion object {
        private const val PROFILE_UPDATE_INTERVAL = 15L * 60 * 1000 // 15 minutes in milliseconds
        private const val TAG = "BoxService"

        @Volatile
        private var activeService: BoxService? = null

        @JvmOverloads
        @OptIn(DelicateCoroutinesApi::class)
        fun start(shouldStart: () -> Boolean = { true }) = GlobalScope.launch(Dispatchers.Main.immediate) {
            try {
                startNow(shouldStart)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "start foreground service", e)
            }
        }

        internal suspend fun startNow(shouldStart: () -> Boolean = { true }): Boolean = runStartForegroundService(
            prepareStart = {
                Settings.dataStore.initialize()
                withContext(Dispatchers.IO) {
                    Settings.rebuildServiceMode()
                }
            },
            shouldStart = shouldStart,
            startService = {
                val intent = Intent(Application.application, Settings.serviceClass())
                ContextCompat.startForegroundService(Application.application, intent)
            },
        )

        internal suspend fun runStartForegroundService(
            prepareStart: suspend () -> Unit,
            shouldStart: () -> Boolean,
            startService: () -> Unit,
        ): Boolean {
            prepareStart()
            if (!shouldStart()) return false
            startService()
            return true
        }

        fun stop() {
            Application.application.sendBroadcast(
                Intent(Action.SERVICE_CLOSE).setPackage(
                    Application.application.packageName,
                ),
            )
        }

        private suspend fun isCommandSocketReachable(socketFile: File): Boolean = withContext(Dispatchers.IO) {
            if (!socketFile.exists()) return@withContext false
            val socket = LocalSocket()
            try {
                socket.connect(LocalSocketAddress(socketFile.path, LocalSocketAddress.Namespace.FILESYSTEM))
                true
            } catch (_: IOException) {
                false
            } finally {
                runCatching { socket.close() }
            }
        }

        private suspend fun isServiceRunningOrReachable(
            isServiceActive: () -> Boolean,
            isSocketReachable: suspend () -> Boolean,
        ): Boolean {
            if (isServiceActive()) return true
            if (isSocketReachable()) return true
            // Recheck activeService after the suspending socket probe in case a service started mid-probe.
            return isServiceActive()
        }

        internal suspend fun stopAndWaitInternal(
            isServiceActive: () -> Boolean,
            isSocketReachable: suspend () -> Boolean,
            sendStop: () -> Unit,
            waitStep: suspend () -> Unit = { delay(100) },
            maxAttempts: Int = 150,
            timeoutMessage: () -> String = { "Timeout waiting for VPN service to stop" },
        ) {
            if (!isServiceRunningOrReachable(isServiceActive, isSocketReachable)) {
                return
            }
            sendStop()
            repeat(maxAttempts) {
                waitStep()
                if (!isServiceRunningOrReachable(isServiceActive, isSocketReachable)) {
                    return
                }
            }
            error(timeoutMessage())
        }

        suspend fun stopAndWait() {
            val commandSocket = File(Application.application.filesDir, "command.sock")
            stopAndWaitInternal(
                isServiceActive = { activeService != null },
                isSocketReachable = { isCommandSocketReachable(commandSocket) },
                sendStop = ::stop,
                timeoutMessage = { Application.application.getString(R.string.error_stop_vpn_timeout) },
            )
        }
    }

    private val fileDescriptorLock = Any()

    @Volatile
    var fileDescriptor: ParcelFileDescriptor? = null

    internal fun replaceFileDescriptor(newFd: ParcelFileDescriptor?) {
        val previous = synchronized(fileDescriptorLock) {
            val old = fileDescriptor
            fileDescriptor = newFd
            old
        }
        if (previous != null && previous !== newFd) {
            runCatching { previous.close() }
        }
    }

    private fun takeFileDescriptor(): ParcelFileDescriptor? = synchronized(fileDescriptorLock) {
        val current = fileDescriptor
        fileDescriptor = null
        current
    }

    private val status = MutableLiveData(Status.Stopped)
    private val binder = ServiceBinder(status)
    private val notification = ServiceNotification(status, service)
    private val commandServerLock = Any()
    private var commandServer: CommandServer? = null
    private val reloadGate = ServiceReloadGate()
    private val serviceOperationMutex = Mutex()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val startup = ServiceStartTask(serviceScope)
    private var stopJob: Job? = null
    private var shutdownComplete = false
    private var destroyed = false
    private val idleModeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var idleModeUpdates: Channel<Boolean>? = null
    private var idleModeJob: Job? = null

    private var receiverRegistered = false
    private val receiver =
        object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.action) {
                    Action.SERVICE_CLOSE -> {
                        stopService()
                    }

                    PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED -> {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                            serviceUpdateIdleMode()
                        }
                    }
                }
            }
        }

    private suspend fun startCommandServer() {
        currentCoroutineContext().ensureActive()
        AppLanguage.applyCoreLocale(service)
        promoteOOMDraft()
        discardPowerReportDraft()
        currentCoroutineContext().ensureActive()
        val commandServer = checkNotNull(newCommandServer(this, platformInterface))
        try {
            commandServer.start()
        } catch (e: Throwable) {
            commandServer.use { it.goClose() }
            throw e
        }
        val updates = Channel<Boolean>(Channel.UNLIMITED)
        val job = idleModeScope.launch {
            for (idle in updates) {
                if (idle) {
                    commandServer.pause()
                } else {
                    commandServer.wake()
                }
            }
        }
        synchronized(commandServerLock) {
            this.commandServer = commandServer
            idleModeUpdates = updates
            idleModeJob = job
        }
        currentCoroutineContext().ensureActive()
    }

    private var lastProfileName = ""

    private suspend fun startService() {
        try {
            val selectedProfileId = Settings.selectedProfile
            if (selectedProfileId == -1L) {
                stopAndAlert(Alert.EmptyConfiguration)
                return
            }

            val profile = ProfileManager.get(selectedProfileId)
            if (profile == null) {
                stopAndAlert(Alert.EmptyConfiguration)
                return
            }

            val content = File(profile.typed.path).readText()
            currentCoroutineContext().ensureActive()
            if (content.isBlank()) {
                stopAndAlert(Alert.EmptyConfiguration)
                return
            }

            lastProfileName = profile.name
            withContext(Dispatchers.Main) {
                notification.show(lastProfileName, R.string.status_starting)
            }

            DefaultNetworkMonitor.start()
            currentCoroutineContext().ensureActive()
            if (Vendor.isPerAppProxyAvailable() && Settings.perAppProxyEnabled && Settings.perAppProxyManagedMode) {
                AppChangeReceiver.reconcileManagedListIfNeeded()
                currentCoroutineContext().ensureActive()
            }

            val server = synchronized(commandServerLock) { commandServer } ?: return
            try {
                server.startOrReloadService(content, overrideOptions())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                stopAndAlert(Alert.CreateService, e.message)
                return
            }

            currentCoroutineContext().ensureActive()
            if (server.needWIFIState()) {
                val wifiPermission =
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                        android.Manifest.permission.ACCESS_FINE_LOCATION
                    } else {
                        android.Manifest.permission.ACCESS_BACKGROUND_LOCATION
                    }
                if (!service.hasPermission(wifiPermission)) {
                    stopAndAlert(Alert.RequestLocationPermission)
                    return
                }
            }

            notification.start()
            withContext(Dispatchers.Main) {
                status.value = Status.Started
                notification.show(lastProfileName, R.string.status_started)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            stopAndAlert(Alert.StartService, e.message)
            return
        }
    }

    override fun serviceStop() {
        runBlocking(Dispatchers.IO) {
            if (!reloadGate.enterReload()) return@runBlocking
            try {
                reloadGate.withInterruptingLock(
                    mutex = serviceOperationMutex,
                    interruptNative = {
                        synchronized(commandServerLock) {
                            if (reloadGate.isStopping()) null else commandServer
                        }?.let(::closeService)
                    },
                ) {
                    if (reloadGate.isStopping()) return@withInterruptingLock
                    withContext(Dispatchers.Main.immediate) {
                        if (reloadGate.isStopping()) return@withContext
                        notification.close()
                        status.value = Status.Starting
                    }
                    if (reloadGate.isStopping()) return@withInterruptingLock
                    takeFileDescriptor()?.close()
                    synchronized(commandServerLock) {
                        if (reloadGate.isStopping()) null else commandServer
                    }?.let(::closeService)
                }
            } finally {
                reloadGate.exitReload()
            }
        }
    }

    override fun serviceReload() {
        runBlocking {
            serviceReload0()
        }
    }

    suspend fun serviceReload0() {
        if (!reloadGate.enterReload()) return
        try {
            serviceOperationMutex.withLock {
                if (reloadGate.isStopping()) return
                val selectedProfileId = Settings.selectedProfile
                if (selectedProfileId == -1L) {
                    stopAndAlert(Alert.EmptyConfiguration)
                    return
                }

                val profile = ProfileManager.get(selectedProfileId)
                if (profile == null) {
                    stopAndAlert(Alert.EmptyConfiguration)
                    return
                }

                val content = File(profile.typed.path).readText()
                if (content.isBlank()) {
                    stopAndAlert(Alert.EmptyConfiguration)
                    return
                }
                if (reloadGate.isStopping()) return
                lastProfileName = profile.name
                if (Vendor.isPerAppProxyAvailable() && Settings.perAppProxyEnabled && Settings.perAppProxyManagedMode) {
                    AppChangeReceiver.reconcileManagedListIfNeeded()
                }
                if (reloadGate.isStopping()) return
                val server = synchronized(commandServerLock) {
                    if (reloadGate.isStopping()) null else commandServer
                } ?: return
                try {
                    server.startOrReloadService(content, overrideOptions())
                } catch (e: Exception) {
                    if (!reloadGate.isStopping()) {
                        stopAndAlert(Alert.CreateService, e.message)
                    }
                    return
                }

                if (reloadGate.isStopping()) return
                if (server.needWIFIState()) {
                    val wifiPermission =
                        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                            android.Manifest.permission.ACCESS_FINE_LOCATION
                        } else {
                            android.Manifest.permission.ACCESS_BACKGROUND_LOCATION
                        }
                    if (!service.hasPermission(wifiPermission)) {
                        stopAndAlert(Alert.RequestLocationPermission)
                        return
                    }
                }
            }
        } finally {
            reloadGate.exitReload()
        }
    }

    private fun overrideOptions(): OverrideOptions {
        var includePackage = emptyList<String>()
        var excludePackage = emptyList<String>()
        if (Vendor.isPerAppProxyAvailable() && Settings.perAppProxyEnabled) {
            val appList = Settings.getEffectivePerAppProxyList()
            if (Settings.getEffectivePerAppProxyMode() == Settings.PER_APP_PROXY_INCLUDE) {
                includePackage = (appList + Application.application.packageName).toList()
            } else {
                excludePackage = (appList - Application.application.packageName).toList()
            }
        }
        return OverrideOptions(Settings.autoRedirect, includePackage, excludePackage)
    }

    override fun getSystemProxyStatus(): SystemProxyStatus = if (service is VPNService) {
        SystemProxyStatus(service.systemProxyAvailable, service.systemProxyEnabled)
    } else {
        SystemProxyStatus(available = false, enabled = false)
    }

    override fun setSystemProxyEnabled(enabled: Boolean) {
        serviceReload()
    }

    @RequiresApi(Build.VERSION_CODES.M)
    private fun serviceUpdateIdleMode() {
        idleModeUpdates?.trySend(Application.powerManager.isDeviceIdleMode)
    }

    private fun stopService() {
        requestStop()
    }

    private suspend fun closeCommandServer() {
        val updates: Channel<Boolean>?
        val job: Job?
        val server: CommandServer?
        synchronized(commandServerLock) {
            updates = idleModeUpdates
            idleModeUpdates = null
            job = idleModeJob
            idleModeJob = null
            server = commandServer
            commandServer = null
        }
        updates?.cancel()
        job?.cancelAndJoin()
        if (server != null) {
            closeService(server)
            server.use {
                it.goClose()
            }
        }
    }

    private fun closeService(server: CommandServer) {
        runCatching {
            server.closeService()
        }.onFailure {
            server.setError("android: close service: ${it.message}")
        }
    }

    private fun stopAndAlert(type: Alert, message: String? = null) {
        requestStop(type, message)
    }

    private fun requestStop(type: Alert? = null, message: String? = null, clearStartedByUser: Boolean = true) {
        serviceScope.launch(Dispatchers.Main.immediate) {
            if (stopJob?.isActive == true) return@launch
            if (!destroyed && status.value == Status.Stopped && type == null) return@launch
            status.value = Status.Stopping
            reloadGate.beginStop()
            val startupJob = if (destroyed) startup.destroy() else startup.cancel()
            if (receiverRegistered) {
                service.unregisterReceiver(receiver)
                receiverRegistered = false
            }
            notification.close()
            if (type != null && !destroyed) {
                binder.broadcast { callback ->
                    callback.onServiceAlert(type.ordinal, message)
                }
            }
            // Interrupt any in-flight native start/reload before waiting for it to
            // unwind, and only close TUN / command server once it has exited.
            stopJob = serviceScope.launch(start = CoroutineStart.LAZY) {
                try {
                    reloadGate.awaitDrain(
                        awaitStartup = startupJob?.let { job ->
                            {
                                job.join()
                            }
                        },
                        interruptNative = {
                            synchronized(commandServerLock) { commandServer }?.let(::closeService)
                        },
                    )
                    releaseResources()
                    if (clearStartedByUser) {
                        cleanup("persist service stop") {
                            Settings.startedByUser = false
                            Settings.dataStore.flush()
                        }
                    }
                } finally {
                    withContext(NonCancellable + Dispatchers.Main.immediate) {
                        shutdownComplete = true
                        stopJob = null
                        notification.close()
                        if (activeService === this@BoxService) activeService = null
                        if (!destroyed) {
                            status.value = Status.Stopped
                            service.stopSelf()
                        } else {
                            serviceScope.cancel()
                        }
                    }
                }
            }
            stopJob?.start()
        }
    }

    private suspend fun releaseResources() {
        val pfd = takeFileDescriptor()
        cleanup("close TUN") { pfd?.close() }
        val hadServer = synchronized(commandServerLock) { commandServer != null }
        cleanup("stop network monitor") { DefaultNetworkMonitor.stop() }
        if (hadServer) {
            cleanup("close command server") { closeCommandServer() }
            cleanup("discard power report draft") { discardPowerReportDraft() }
            cleanup("refresh power reports") { PowerReportManager.refresh() }
        }
    }

    private suspend fun cleanup(name: String, block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, name, e)
        }
    }

    @Suppress("SameReturnValue")
    internal fun onStartCommand(): Int {
        if (destroyed) {
            service.stopSelf()
            return Service.START_NOT_STICKY
        }

        // Promote before dispatching any initialization or command-server I/O.
        // Repeated starts during shutdown also carry a foreground obligation.
        try {
            notification.show(
                lastProfileName,
                when (status.value) {
                    Status.Started -> R.string.status_started
                    Status.Stopping -> R.string.status_stopping
                    else -> R.string.status_starting
                },
            )
        } catch (e: Exception) {
            stopAndAlert(Alert.StartService, e.message)
            service.stopSelf()
            return Service.START_NOT_STICKY
        }
        if (status.value != Status.Stopped) return Service.START_NOT_STICKY
        status.value = Status.Starting
        shutdownComplete = false
        reloadGate.reset()
        activeService = this

        if (!receiverRegistered) {
            ContextCompat.registerReceiver(
                service,
                receiver,
                IntentFilter().apply {
                    addAction(Action.SERVICE_CLOSE)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
                    }
                },
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            receiverRegistered = true
        }

        startup.start(
            initialize = { Application.application.setupLibbox() },
            startService = {
                Settings.startedByUser = true
                try {
                    startCommandServer()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    currentCoroutineContext().ensureActive()
                    stopAndAlert(Alert.StartCommandServer, e.message)
                    return@start
                }
                startService()
            },
            onFailure = { stopAndAlert(Alert.StartService, it.message) },
        )
        return Service.START_NOT_STICKY
    }

    internal fun onBind(): IBinder = binder

    internal fun onDestroy() {
        val wasRunning = status.value != Status.Stopped || synchronized(commandServerLock) { commandServer != null }
        destroyed = true
        reloadGate.beginStop()
        startup.destroy()
        val updates = synchronized(commandServerLock) {
            idleModeUpdates.also { idleModeUpdates = null }
        }
        updates?.cancel()
        idleModeScope.cancel()
        if (receiverRegistered) {
            service.unregisterReceiver(receiver)
            receiverRegistered = false
        }
        notification.close()
        if (shutdownComplete || !wasRunning) {
            if (activeService === this) activeService = null
            serviceScope.cancel()
        } else {
            // Destruction alone must not disable the user's boot-start setting.
            requestStop(clearStartedByUser = false)
        }
        binder.close()
    }

    internal fun onRevoke() {
        stopService()
    }

    internal fun sendNotification(notification: Notification) {
        val channel = "notification-${notification.typeID}"
        val builder =
            NotificationCompat.Builder(service, channel).setShowWhen(false)
                .setContentTitle(notification.title).setContentText(notification.body)
                .setOnlyAlertOnce(true).setSmallIcon(R.drawable.ic_menu)
                .setCategory(NotificationCompat.CATEGORY_EVENT)
                .setPriority(NotificationCompat.PRIORITY_HIGH).setAutoCancel(true)
        if (notification.subtitle.isNotBlank()) {
            builder.setContentInfo(notification.subtitle)
        }
        if (notification.openURL.isNotBlank()) {
            builder.setContentIntent(
                PendingIntent.getActivity(
                    service,
                    0,
                    Intent(
                        service,
                        MainActivity::class.java,
                    ).apply {
                        setAction(Action.OPEN_URL).setData(Uri.parse(notification.openURL))
                        setFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                    },
                    ServiceNotification.flags,
                ),
            )
        }
        GlobalScope.launch(Dispatchers.Main) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Application.notification.createNotificationChannel(
                    NotificationChannel(
                        channel,
                        notification.typeName,
                        NotificationManager.IMPORTANCE_HIGH,
                    ),
                )
            }
            Application.notification.notify(notification.identifier, notification.typeID, builder.build())
        }
    }

    internal fun cancelNotification(identifier: String, typeID: Int) {
        GlobalScope.launch(Dispatchers.Main) {
            Application.notification.cancel(identifier, typeID)
        }
    }

    override fun triggerNativeCrash() {
        Thread {
            Thread.sleep(200)
            throw RuntimeException("debug native crash")
        }.start()
    }

    override fun writeDebugMessage(message: String) {
        Log.d("sing-box", message)
    }

    override fun connectSSHAgent(): Int = -1
}

package io.nekohasekai.sfa

import android.app.Application
import android.app.NotificationManager
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.net.ConnectivityManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import android.util.Log
import androidx.core.content.getSystemService
import io.nekohasekai.libbox.SetupOptions
import io.nekohasekai.libbox.setup
import io.nekohasekai.sfa.bg.AppChangeReceiver
import io.nekohasekai.sfa.bg.CrashReportManager
import io.nekohasekai.sfa.bg.OOMReportManager
import io.nekohasekai.sfa.bg.PowerReportManager
import io.nekohasekai.sfa.bg.UpdateProfileWork
import io.nekohasekai.sfa.compose.screen.tools.TaildropFiles
import io.nekohasekai.sfa.constant.Bugs
import io.nekohasekai.sfa.database.Settings
import io.nekohasekai.sfa.utils.AppLanguage
import io.nekohasekai.sfa.utils.AppLifecycleObserver
import io.nekohasekai.sfa.utils.HookModuleUpdateNotifier
import io.nekohasekai.sfa.utils.HookStatusClient
import io.nekohasekai.sfa.utils.PrivilegeSettingsClient
import io.nekohasekai.sfa.utils.RetryableInitialization
import io.nekohasekai.sfa.vendor.PackageQueryManager
import io.nekohasekai.sfa.vendor.Vendor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File
import io.nekohasekai.libbox.reloadSetupOptions as libboxReloadSetupOptions
import io.nekohasekai.sfa.Application as BoxApplication

class Application : Application() {
    private val backgroundScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val libboxInitialization = RetryableInitialization(backgroundScope) { initializeLibbox() }

    @Volatile
    internal var reportsInstalled = false
        private set

    override fun attachBaseContext(base: Context?) {
        super.attachBaseContext(base)
        application = this
    }

    override fun onCreate() {
        super.onCreate()
        AppLifecycleObserver.register(this)

        AppLanguage.applyCoreLocale(this)

        val baseDir = filesDir
        baseDir.mkdirs()
        val workingDir = getExternalFilesDir(null)
        val tempDir = cacheDir
        tempDir.mkdirs()
        if (workingDir != null) {
            runCatching { installReports(baseDir, workingDir) }.onFailure {
                Log.e("Application", "install reports", it)
            }
        }

        launchStartupTask("initialize libbox") { setupLibbox() }
        launchStartupTask("sync hook settings") {
            Settings.dataStore.initialize()
            HookStatusClient.register(this@Application)
            PrivilegeSettingsClient.register(this@Application)
            HookModuleUpdateNotifier.sync(this@Application)
        }
        launchStartupTask("register package query listeners") {
            Settings.dataStore.initialize()
            PackageQueryManager.registerListeners()
        }
        launchStartupTask("configure profile updates") {
            Settings.dataStore.initialize()
            UpdateProfileWork.reconfigureUpdater()
        }
        launchStartupTask("clean Taildrop cache") { TaildropFiles.cleanCache() }

        registerReceiver(
            AppChangeReceiver(),
            IntentFilter().apply {
                addAction(Intent.ACTION_PACKAGE_ADDED)
                addAction(Intent.ACTION_PACKAGE_REMOVED)
                addAction(Intent.ACTION_PACKAGE_REPLACED)
                addDataScheme("package")
            },
        )
        if (Vendor.isPerAppProxyAvailable()) {
            launchStartupTask("reconcile managed per-app proxy") {
                Settings.dataStore.initialize()
                AppChangeReceiver.reconcileManagedListIfNeeded()
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        AppLanguage.applyCoreLocale(this, newConfig)
    }

    private fun launchStartupTask(name: String, block: suspend () -> Unit) {
        backgroundScope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("Application", name, e)
            }
        }
    }

    suspend fun setupLibbox() = libboxInitialization.await(30_000)

    private suspend fun initializeLibbox() {
        Settings.dataStore.initialize()
        // Resolve paths on every attempt: external storage can become available
        // after the application was created during boot.
        val baseDir = filesDir.apply { mkdirs() }
        val workingDir = checkNotNull(getExternalFilesDir(null)) { "External files directory is unavailable" }
        val tempDir = cacheDir.apply { mkdirs() }
        installReports(baseDir, workingDir)
        setup(createSetupOptions(baseDir, workingDir, tempDir))
    }

    @Synchronized
    private fun installReports(baseDir: File, workingDir: File) {
        if (reportsInstalled) return
        workingDir.mkdirs()
        CrashReportManager.install(workingDir, baseDir)
        OOMReportManager.install(workingDir)
        PowerReportManager.install(workingDir)
        reportsInstalled = true
    }

    fun reloadSetupOptions() {
        val dir = getExternalFilesDir(null) ?: return
        libboxReloadSetupOptions(createSetupOptions(filesDir, dir, cacheDir))
    }

    private fun createSetupOptions(baseDir: File, workingDir: File, tempDir: File): SetupOptions = SetupOptions(
        basePath = baseDir.path,
        workingPath = workingDir.path,
        tempPath = tempDir.path,
        fixAndroidStack = Bugs.fixAndroidStack,
        commandServerListenPort = 0,
        commandServerSecret = "",
        logMaxLines = 3000,
        debug = BuildConfig.DEBUG,
        crashReportSource = "Application",
        appVersion = BuildConfig.VERSION_CODE.toString(),
        appMarketingVersion = BuildConfig.VERSION_NAME,
        oomKillerEnabled = Settings.oomKillerEnabled,
        oomKillerDisabled = Settings.oomKillerDisabled,
        oomMemoryLimit = Settings.oomMemoryLimitMB.toLong() * 1024L * 1024L,
        powerReportEnabled = Settings.powerReportEnabled,
        platformMetadata = JSONObject().apply {
            put("os", "Android " + Build.VERSION.RELEASE)
            put("sdk", Build.VERSION.SDK_INT)
            put("manufacturer", Build.MANUFACTURER)
            put("model", Build.MODEL)
        }.toString(),
    )

    companion object {
        lateinit var application: BoxApplication
        val notification by lazy { application.getSystemService<NotificationManager>()!! }
        val connectivity by lazy { application.getSystemService<ConnectivityManager>()!! }
        val packageManager by lazy { application.packageManager }
        val powerManager by lazy { application.getSystemService<PowerManager>()!! }
        val notificationManager by lazy { application.getSystemService<NotificationManager>()!! }
        val wifiManager by lazy { application.getSystemService<WifiManager>()!! }
        val clipboard by lazy { application.getSystemService<ClipboardManager>()!! }
    }
}

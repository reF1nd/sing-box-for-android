package io.nekohasekai.sfa

import android.app.Application
import android.app.NotificationManager
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import android.util.Log
import androidx.core.content.getSystemService
import io.nekohasekai.libbox.Libbox
import io.nekohasekai.libbox.SetupOptions
import io.nekohasekai.sfa.bg.AppChangeReceiver
import io.nekohasekai.sfa.bg.CrashReportManager
import io.nekohasekai.sfa.bg.OOMReportManager
import io.nekohasekai.sfa.bg.PowerReportManager
import io.nekohasekai.sfa.bg.UpdateProfileWork
import io.nekohasekai.sfa.compose.screen.tools.TaildropFiles
import io.nekohasekai.sfa.constant.Bugs
import io.nekohasekai.sfa.database.Settings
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
import java.util.Locale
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

//        Seq.setContext(this)
        runCatching {
            Libbox.setLocale(Locale.getDefault().toLanguageTag())
        }.onFailure {
            Log.d("Application", "set locale: ${it.message}")
        }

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
        Libbox.setup(createSetupOptions(baseDir, workingDir, tempDir))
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
        Libbox.reloadSetupOptions(createSetupOptions(filesDir, dir, cacheDir))
    }

    private fun createSetupOptions(baseDir: File, workingDir: File, tempDir: File): SetupOptions = SetupOptions().also {
        it.basePath = baseDir.path
        it.workingPath = workingDir.path
        it.tempPath = tempDir.path
        it.fixAndroidStack = Bugs.fixAndroidStack
        it.logMaxLines = 3000
        it.debug = BuildConfig.DEBUG
        it.crashReportSource = "Application"
        it.appVersion = BuildConfig.VERSION_CODE.toString()
        it.appMarketingVersion = BuildConfig.VERSION_NAME
        it.oomKillerEnabled = Settings.oomKillerEnabled
        it.oomKillerDisabled = Settings.oomKillerDisabled
        it.oomMemoryLimit = Settings.oomMemoryLimitMB.toLong() * 1024L * 1024L
        it.powerReportEnabled = Settings.powerReportEnabled
        it.platformMetadata = JSONObject().apply {
            put("os", "Android " + Build.VERSION.RELEASE)
            put("sdk", Build.VERSION.SDK_INT)
            put("manufacturer", Build.MANUFACTURER)
            put("model", Build.MODEL)
        }.toString()
    }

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

package io.nekohasekai.sfa.vendor

import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.util.Log
import io.nekohasekai.sfa.Application
import io.nekohasekai.sfa.BuildConfig
import io.nekohasekai.sfa.bg.RootClient
import io.nekohasekai.sfa.database.Settings
import io.nekohasekai.sfa.utils.HookStatusClient
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import java.util.concurrent.atomic.AtomicReference

object PackageQueryManager {
    private const val TAG = "PackageQueryManager"
    private const val SNAPSHOT_RELOAD_INTERVAL = 10_000L
    private const val PER_USER_UID_RANGE = 100_000

    val strategy: PackageQueryStrategy
        get() = when {
            HookStatusClient.status.value?.active == true -> PackageQueryStrategy.ForcedRoot
            BuildConfig.FLAVOR == "play" -> PackageQueryStrategy.UserSelected(queryMode.value)
            else -> PackageQueryStrategy.Direct
        }

    val showModeSelector: Boolean
        get() = strategy is PackageQueryStrategy.UserSelected

    private val _queryMode by lazy { MutableStateFlow(Settings.perAppProxyPackageQueryMode) }
    val queryMode: StateFlow<String> get() = _queryMode

    val shizukuInstalled: StateFlow<Boolean> get() = ShizukuPackageManager.shizukuInstalled
    val shizukuBinderReady: StateFlow<Boolean> get() = ShizukuPackageManager.binderReady
    val shizukuPermissionGranted: StateFlow<Boolean> get() = ShizukuPackageManager.permissionGranted
    val rootAvailable: StateFlow<Boolean?> get() = RootClient.rootAvailable

    fun isShizukuAvailable(): Boolean = ShizukuPackageManager.isAvailable() && ShizukuPackageManager.checkPermission()

    fun registerListeners() {
        if (BuildConfig.FLAVOR == "play") {
            ShizukuPackageManager.registerListeners()
        }
    }

    fun requestShizukuPermission() {
        ShizukuPackageManager.requestPermission()
    }

    fun refreshShizukuState() {
        ShizukuPackageManager.refresh()
    }

    suspend fun checkRootAvailable(): Boolean = RootClient.checkRootAvailable()

    fun setQueryMode(mode: String) {
        _queryMode.value = mode
        invalidateCache()
    }

    suspend fun getInstalledPackages(flags: Int): List<PackageInfo> = when (val s = strategy) {
        is PackageQueryStrategy.ForcedRoot -> {
            HookStatusClient.getInstalledPackages(Application.application, flags.toLong(), myUserId())
                ?: RootClient.getInstalledPackages(flags)
        }
        is PackageQueryStrategy.UserSelected -> when (s.mode) {
            Settings.PACKAGE_QUERY_MODE_ROOT -> RootClient.getInstalledPackages(flags)
            else -> ShizukuPackageManager.getInstalledPackages(flags)
        }
        is PackageQueryStrategy.Direct -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Application.packageManager.getInstalledPackages(
                PackageManager.PackageInfoFlags.of(flags.toLong()),
            )
        } else {
            @Suppress("DEPRECATION")
            Application.packageManager.getInstalledPackages(flags)
        }
    }

    private class PackageSnapshot(packages: List<PackageInfo>) {
        val applications: Map<String, ApplicationInfo> = packages
            .mapNotNull { info -> info.applicationInfo?.let { info.packageName to it } }
            .toMap()
        val packagesByUid: Map<Int, List<String>> = applications.values
            .groupBy({ it.uid }, { it.packageName })
    }

    private val snapshotCache = PackageSnapshotCache<PackageSnapshot>(SNAPSHOT_RELOAD_INTERVAL)

    fun invalidateCache() {
        snapshotCache.invalidate()
    }

    fun getPackagesForUid(uid: Int): List<String> {
        val strategy = strategy
        Application.packageManager.getPackagesForUid(uid)?.let { return it.toList() }
        if (strategy is PackageQueryStrategy.Direct) return emptyList()
        querySnapshot(strategy, false)?.packagesByUid?.get(uid)?.let { return it }
        val appId = uid % PER_USER_UID_RANGE
        if (appId < Process.FIRST_APPLICATION_UID || appId > Process.LAST_APPLICATION_UID) return emptyList()
        return querySnapshot(strategy, true)?.packagesByUid?.get(uid).orEmpty()
    }

    fun getApplicationInfo(packageName: String): ApplicationInfo? {
        val strategy = strategy
        try {
            return Application.packageManager.getApplicationInfo(packageName, 0)
        } catch (_: PackageManager.NameNotFoundException) {
        }
        if (strategy is PackageQueryStrategy.Direct) return null
        querySnapshot(strategy, false)?.applications?.get(packageName)?.let { return it }
        return querySnapshot(strategy, true)?.applications?.get(packageName)
    }

    private fun querySnapshot(strategy: PackageQueryStrategy, reload: Boolean): PackageSnapshot? = snapshotCache.query(
        reload = reload,
        nowMs = SystemClock::elapsedRealtime,
        isReady = { isSnapshotSourceReady(strategy) },
        load = {
            val packages = try {
                loadSnapshotPackages(strategy)
            } catch (e: Exception) {
                Log.w(TAG, "load package snapshot", e)
                null
            }
            packages?.let(::PackageSnapshot)
        },
    )

    private fun isSnapshotSourceReady(strategy: PackageQueryStrategy): Boolean = when (strategy) {
        is PackageQueryStrategy.ForcedRoot -> true
        is PackageQueryStrategy.UserSelected -> when (strategy.mode) {
            Settings.PACKAGE_QUERY_MODE_ROOT -> RootClient.rootGranted
            else -> isShizukuAvailable()
        }
        is PackageQueryStrategy.Direct -> false
    }

    private fun loadSnapshotPackages(strategy: PackageQueryStrategy): List<PackageInfo>? = when (strategy) {
        is PackageQueryStrategy.ForcedRoot ->
            HookStatusClient.getInstalledPackages(Application.application, 0, myUserId())
                ?: if (RootClient.rootGranted) runBlocking { RootClient.getInstalledPackages(0) } else null
        is PackageQueryStrategy.UserSelected -> when (strategy.mode) {
            Settings.PACKAGE_QUERY_MODE_ROOT ->
                if (RootClient.rootGranted) runBlocking { RootClient.getInstalledPackages(0) } else null
            else -> runBlocking { ShizukuPackageManager.getInstalledPackages(0) }
        }
        is PackageQueryStrategy.Direct -> null
    }

    private fun myUserId(): Int = Process.myUserHandle().hashCode()
}

internal class PackageSnapshotCache<T>(private val reloadIntervalMs: Long) {
    private data class State<T>(val generation: Long, val snapshot: T?, val loadedAt: Long)

    private val lock = Any()
    private val state = AtomicReference(State<T>(0L, null, 0L))

    fun invalidate() {
        while (true) {
            val current = state.get()
            val next = State<T>(current.generation + 1L, null, 0L)
            if (state.compareAndSet(current, next)) return
        }
    }

    fun query(reload: Boolean, nowMs: () -> Long, isReady: () -> Boolean, load: () -> T?): T? {
        val initial = state.get()
        if (initial.snapshot != null && !reload) return initial.snapshot
        if (!isReady()) return initial.snapshot
        synchronized(lock) {
            val latest = state.get()
            if (latest.snapshot != null && latest.snapshot !== initial.snapshot) return latest.snapshot
            val now = nowMs()
            if (latest.loadedAt != 0L && now - latest.loadedAt < reloadIntervalMs) return latest.snapshot
            val loadingState = State(latest.generation, latest.snapshot, now)
            if (!state.compareAndSet(latest, loadingState)) {
                return null
            }
            val loaded = load() ?: return state.get().snapshot
            val published = State<T>(loadingState.generation, loaded, now)
            if (!state.compareAndSet(loadingState, published)) {
                return null
            }
            return loaded
        }
    }
}

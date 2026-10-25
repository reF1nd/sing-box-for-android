package io.nekohasekai.sfa.bg

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import android.widget.Toast
import io.nekohasekai.sfa.Application
import io.nekohasekai.sfa.R
import io.nekohasekai.sfa.compose.screen.profileoverride.PerAppProxyScanner
import io.nekohasekai.sfa.database.Settings
import io.nekohasekai.sfa.vendor.PackageQueryManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal enum class SinglePackageScanOutcome {
    CHINA_APP,
    NOT_CHINA_APP,
    UNAVAILABLE,
}

internal fun <P, A> classifySinglePackage(
    lookupPackage: () -> P?,
    scanPackage: (P) -> Boolean,
    lookupFallback: () -> A?,
    scanFallback: (A) -> Boolean,
): SinglePackageScanOutcome {
    val packageInfo = lookupPackage()
    if (packageInfo != null) {
        return if (scanPackage(packageInfo)) {
            SinglePackageScanOutcome.CHINA_APP
        } else {
            SinglePackageScanOutcome.NOT_CHINA_APP
        }
    }
    val applicationInfo = lookupFallback() ?: return SinglePackageScanOutcome.UNAVAILABLE
    return if (scanFallback(applicationInfo)) {
        SinglePackageScanOutcome.CHINA_APP
    } else {
        SinglePackageScanOutcome.NOT_CHINA_APP
    }
}

internal fun resolveSinglePackageUpdate(
    managedList: Set<String>,
    packageName: String,
    removed: Boolean,
    scanPackage: () -> SinglePackageScanOutcome,
): Pair<Set<String>, Boolean> {
    if (removed) {
        return (managedList - packageName) to true
    }
    return when (scanPackage()) {
        SinglePackageScanOutcome.CHINA_APP -> (managedList + packageName) to true
        SinglePackageScanOutcome.NOT_CHINA_APP -> (managedList - packageName) to true
        SinglePackageScanOutcome.UNAVAILABLE -> managedList to false
    }
}

internal class ManagedPackageReconciler {
    private val access = Mutex()
    private var reconciled = false

    suspend fun reconcileIfNeeded(
        isEnabled: () -> Boolean,
        scanAll: suspend () -> Set<String>?,
        saveList: suspend (Set<String>) -> Unit,
    ): Boolean = access.withLock {
        if (reconciled || !isEnabled()) {
            return false
        }
        val scanned = scanAll() ?: return false
        saveList(scanned)
        reconciled = true
        true
    }

    suspend fun updatePackage(
        isEnabled: () -> Boolean,
        scanAll: suspend () -> Set<String>?,
        saveList: suspend (Set<String>) -> Unit,
        updateSingle: suspend () -> Boolean,
        onScanError: (Exception) -> Unit = {},
    ) = access.withLock {
        if (!isEnabled()) {
            return
        }
        if (!reconciled) {
            val scanned = try {
                scanAll()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onScanError(e)
                null
            }
            if (scanned != null) {
                saveList(scanned)
                reconciled = true
                return
            }
        }
        if (!updateSingle()) {
            reconciled = false
        }
    }
}

class AppChangeReceiver : BroadcastReceiver() {
    companion object {
        private const val TAG = "AppChangeReceiver"

        // Serialize cold-start reconciliation and concurrent package broadcasts.
        private val reconciler = ManagedPackageReconciler()

        private suspend fun scanInstalledChinaAppsForReconcile(): Set<String>? {
            val result = PerAppProxyScanner.scanInstalledChinaApps()
            if (result == null) {
                Log.w(TAG, "Installed package query returned empty; deferring managed list reconciliation")
            }
            return result
        }

        suspend fun reconcileManagedListIfNeeded() {
            try {
                val reconciled = reconciler.reconcileIfNeeded(
                    isEnabled = { Settings.perAppProxyEnabled && Settings.perAppProxyManagedMode },
                    scanAll = ::scanInstalledChinaAppsForReconcile,
                    saveList = { chinaApps ->
                        if (Settings.perAppProxyManagedList != chinaApps) {
                            Settings.perAppProxyManagedList = chinaApps
                        }
                        Settings.dataStore.flush()
                        Log.d(TAG, "cold-start reconciliation complete, found ${chinaApps.size} china apps")
                    },
                )
                if (!reconciled) {
                    return
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed to reconcile managed per-app proxy list", e)
            }
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        Log.d(TAG, "onReceive: ${intent.action}")
        PackageQueryManager.invalidateCache()
        val packageName = intent.data?.schemeSpecificPart ?: return
        // An update sends REMOVED and ADDED with EXTRA_REPLACING before
        // REPLACED, so only the final REPLACED broadcast is handled.
        if (intent.action != Intent.ACTION_PACKAGE_REPLACED &&
            intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)
        ) {
            return
        }
        val removed = intent.action == Intent.ACTION_PACKAGE_REMOVED
        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                if (!Settings.perAppProxyEnabled) {
                    Log.d(TAG, "per app proxy disabled")
                    return@launch
                }
                if (!Settings.perAppProxyManagedMode) {
                    Log.d(TAG, "managed mode disabled")
                    return@launch
                }
                reconciler.updatePackage(
                    isEnabled = { Settings.perAppProxyEnabled && Settings.perAppProxyManagedMode },
                    scanAll = ::scanInstalledChinaAppsForReconcile,
                    saveList = { chinaApps ->
                        if (Settings.perAppProxyManagedList != chinaApps) {
                            Settings.perAppProxyManagedList = chinaApps
                        }
                        Log.d(TAG, "reconciled managed list before broadcast, found ${chinaApps.size} china apps")
                    },
                    updateSingle = { rescanPackageLocked(packageName, removed) },
                    onScanError = { e ->
                        Log.e(
                            TAG,
                            "Failed to reconcile managed list before broadcast; falling back to single-package rescan",
                            e,
                        )
                    },
                )
                Settings.dataStore.flush()
            } catch (e: Exception) {
                Log.e(TAG, "Failed to rescan $packageName", e)
                withContext(Dispatchers.Main) {
                    Toast.makeText(context, R.string.error_title, Toast.LENGTH_SHORT).show()
                }
            } finally {
                pendingResult.finish()
            }
        }
    }

    private fun rescanPackageLocked(packageName: String, removed: Boolean): Boolean {
        val managedList = Settings.perAppProxyManagedList
        val (newList, resolved) = resolveSinglePackageUpdate(
            managedList = managedList,
            packageName = packageName,
            removed = removed,
            scanPackage = { scanSinglePackage(packageName) },
        )
        if (!resolved) {
            Log.w(TAG, "Package $packageName unavailable; preserving managed list entry and scheduling reconciliation")
            return false
        }
        if (newList != managedList) {
            Settings.perAppProxyManagedList = newList
        }
        Log.d(TAG, "rescan complete, $packageName china app: ${packageName in newList}")
        return true
    }

    private fun scanSinglePackage(packageName: String): SinglePackageScanOutcome = classifySinglePackage(
        lookupPackage = { getPackageInfo(packageName) },
        scanPackage = PerAppProxyScanner::scanChinaPackage,
        lookupFallback = { PackageQueryManager.getApplicationInfo(packageName) },
        scanFallback = { appInfo -> PerAppProxyScanner.scanChinaPackage(packageName, appInfo) },
    )

    private fun getPackageInfo(packageName: String): PackageInfo? = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Application.packageManager.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            Application.packageManager.getPackageInfo(packageName, 0)
        }
    } catch (_: PackageManager.NameNotFoundException) {
        null
    }
}

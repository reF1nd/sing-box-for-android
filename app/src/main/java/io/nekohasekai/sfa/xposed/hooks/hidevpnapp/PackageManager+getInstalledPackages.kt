package io.nekohasekai.sfa.xposed.hooks.hidevpnapp

import android.content.pm.ResolveInfo
import android.os.Binder
import android.os.Build
import android.os.Process
import io.nekohasekai.sfa.BuildConfig
import io.nekohasekai.sfa.xposed.HookErrorStore
import io.nekohasekai.sfa.xposed.PrivilegeSettingsStore
import io.nekohasekai.sfa.xposed.VpnAppStore
import io.nekohasekai.sfa.xposed.hooks.SafeMethodHook
import io.nekohasekai.sfa.xposed.hooks.XHook
import io.nekohasekai.sfa.xposed.hooks.XposedApi
import io.nekohasekai.sfa.xposed.hooks.XposedUnhook
import java.lang.reflect.Method

class HookPackageManagerGetInstalledPackages internal constructor(
    private val api: XposedApi,
    private val classLoader: ClassLoader,
    private val sdkInt: Int,
    private val logInfo: (String) -> Unit,
    private val logWarn: (String, Throwable?) -> Unit,
    private val logError: (String) -> Unit,
    private val logUriWarn: (String, Throwable?) -> Unit = logWarn,
    private val logUriError: (String, Throwable) -> Unit = { message, error -> logWarn(message, error) },
) : XHook {
    constructor(api: XposedApi, classLoader: ClassLoader) : this(
        api = api,
        classLoader = classLoader,
        sdkInt = Build.VERSION.SDK_INT,
        logInfo = { message -> HookErrorStore.i(SOURCE, message) },
        logWarn = { message, error -> HookErrorStore.w(SOURCE, message, error) },
        logError = { message -> HookErrorStore.e(SOURCE, message) },
        logUriWarn = { message, error -> HookErrorStore.w(UriPermissionScope.SOURCE, message, error) },
        logUriError = { message, error -> HookErrorStore.e(UriPermissionScope.SOURCE, message, error) },
    )

    private companion object {
        private const val SOURCE = "HookPMGetInstalledPackages"
        private const val PER_USER_RANGE = 100000
    }

    private val uriPermissions = UriPermissionScope(
        api = api,
        classLoader = classLoader,
        sdkInt = sdkInt,
        logWarn = logUriWarn,
        logError = logUriError,
    )

    @Volatile
    private var allTargetsHooked = false

    @Volatile
    private var lastPackageNameClass: Class<*>? = null
    private var getPackageNameMethod: Method? = null

    override fun isInstalled(): Boolean = allTargetsHooked

    override fun injectHook() {
        val hooked = ArrayList<String>()
        val filterHooked = when {
            // VANILLA_ICE_CREAM
            sdkInt >= 35 -> {
                val appsFilterHooked = hookAppsFilter33Plus(hooked)
                val archivedHooked = hookArchivedPackageInternal(hooked)
                appsFilterHooked && archivedHooked
            }
            sdkInt >= Build.VERSION_CODES.TIRAMISU -> {
                hookAppsFilter33Plus(hooked)
            }
            sdkInt >= Build.VERSION_CODES.R -> {
                hookAppsFilter30(hooked)
            }
            else -> {
                hookPmsLegacy(hooked)
            }
        }
        val uriHooked = if (hooked.isNotEmpty() && sdkInt >= Build.VERSION_CODES.Q) {
            uriPermissions.install(hooked)
        } else {
            true
        }
        allTargetsHooked = filterHooked && uriHooked
        if (hooked.isNotEmpty()) {
            logInfo("Hooked hide applist: ${hooked.joinToString()}")
        } else {
            logWarn("Hide applist hook not applied", null)
        }
    }

    private fun hookAppsFilter33Plus(hooked: MutableList<String>): Boolean {
        val cls = api.findClassIfExists("com.android.server.pm.AppsFilterBase", classLoader)
            ?: api.findClassIfExists("com.android.server.pm.AppsFilterImpl", classLoader)
        if (cls == null) {
            logError("Class com.android.server.pm.AppsFilterBase not found")
            return false
        }
        val unhooks = try {
            api.hookAllMethods(
                cls,
                "shouldFilterApplication",
                object : SafeMethodHook(SOURCE) {
                    override fun beforeHook(param: MethodHookParam) {
                        val callingUid = param.args[1] as Int
                        if (shouldFilterApplication(callingUid, param.args[3], param.args.last() as Int)) {
                            param.result = true
                        }
                    }
                },
            )
        } catch (e: Throwable) {
            logWarn("Skip ${cls.simpleName}.shouldFilterApplication: ${e.message}", e)
            emptySet<XposedUnhook>()
        }
        if (unhooks.isNotEmpty()) {
            hooked.add("${cls.simpleName}.shouldFilterApplication")
            return true
        }
        return false
    }

    private fun hookAppsFilter30(hooked: MutableList<String>): Boolean {
        val cls = api.findClassIfExists("com.android.server.pm.AppsFilter", classLoader)
        if (cls == null) {
            logError("Class com.android.server.pm.AppsFilter not found")
            return false
        }
        val unhooks = try {
            api.hookAllMethods(
                cls,
                "shouldFilterApplication",
                object : SafeMethodHook(SOURCE) {
                    override fun beforeHook(param: MethodHookParam) {
                        val callingUid = param.args[0] as Int
                        if (shouldFilterApplication(callingUid, param.args[2], param.args.last() as Int)) {
                            param.result = true
                        }
                    }
                },
            )
        } catch (e: Throwable) {
            logWarn("Skip AppsFilter.shouldFilterApplication: ${e.message}", e)
            emptySet<XposedUnhook>()
        }
        if (unhooks.isNotEmpty()) {
            hooked.add("AppsFilter.shouldFilterApplication")
            return true
        }
        return false
    }

    private fun hookArchivedPackageInternal(hooked: MutableList<String>): Boolean {
        val cls = api.findClassIfExists("com.android.server.pm.PackageManagerService", classLoader)
        if (cls == null) {
            logError("Class com.android.server.pm.PackageManagerService not found")
            return false
        }
        val unhooks = try {
            api.hookAllMethods(
                cls,
                "getArchivedPackageInternal",
                object : SafeMethodHook(SOURCE) {
                    override fun beforeHook(param: MethodHookParam) {
                        val callingUid = Binder.getCallingUid()
                        val callerPackages = getCallerPackages(callingUid) ?: return
                        val targetPackage = param.args[0]!!.toString()
                        if (shouldHidePackage(callingUid, callerPackages, targetPackage)) {
                            param.result = null
                        }
                    }
                },
            )
        } catch (e: Throwable) {
            logWarn("Skip PackageManagerService.getArchivedPackageInternal: ${e.message}", e)
            emptySet<XposedUnhook>()
        }
        if (unhooks.isNotEmpty()) {
            hooked.add("PackageManagerService.getArchivedPackageInternal")
            return true
        }
        return false
    }

    private fun hookPmsLegacy(hooked: MutableList<String>): Boolean {
        val cls = api.findClassIfExists("com.android.server.pm.PackageManagerService", classLoader)
        if (cls == null) {
            logError("Class com.android.server.pm.PackageManagerService not found")
            return false
        }
        val filterHooks = try {
            api.hookAllMethods(
                cls,
                "filterAppAccessLPr",
                object : SafeMethodHook(SOURCE) {
                    override fun beforeHook(param: MethodHookParam) {
                        val callingUid = param.args[1] as Int
                        if (shouldFilterApplication(callingUid, param.args[0], param.args.last() as Int)) {
                            param.result = true
                        }
                    }
                },
            )
        } catch (e: Throwable) {
            logWarn("Skip PackageManagerService.filterAppAccessLPr: ${e.message}", e)
            emptySet<XposedUnhook>()
        }
        if (filterHooks.isNotEmpty()) {
            hooked.add("PackageManagerService.filterAppAccessLPr")
        }

        val resolutionHooks = try {
            api.hookAllMethods(
                cls,
                "applyPostResolutionFilter",
                object : SafeMethodHook(SOURCE) {
                    override fun afterHook(param: MethodHookParam) {
                        val callingUid = param.args[3] as Int
                        val callerPackages = getCallerPackages(callingUid) ?: return
                        val rawResult = param.result ?: return
                        when (rawResult) {
                            is MutableCollection<*> -> {
                                @Suppress("UNCHECKED_CAST")
                                val result = rawResult as MutableCollection<ResolveInfo>
                                val iterator = result.iterator()
                                while (iterator.hasNext()) {
                                    val info = iterator.next()
                                    val targetPackage = with(info) {
                                        activityInfo?.packageName
                                            ?: serviceInfo?.packageName
                                            ?: providerInfo?.packageName
                                            ?: resolvePackageName
                                    }
                                    if (targetPackage != null &&
                                        shouldHidePackage(callingUid, callerPackages, targetPackage)
                                    ) {
                                        iterator.remove()
                                    }
                                }
                            }
                            is List<*> -> {
                                val filtered = rawResult.filterNot { item ->
                                    val info = item as? ResolveInfo ?: return@filterNot false
                                    val targetPackage = with(info) {
                                        activityInfo?.packageName
                                            ?: serviceInfo?.packageName
                                            ?: providerInfo?.packageName
                                            ?: resolvePackageName
                                    }
                                    targetPackage != null &&
                                        shouldHidePackage(callingUid, callerPackages, targetPackage)
                                }
                                param.result = filtered
                            }
                        }
                    }
                },
            )
        } catch (e: Throwable) {
            logWarn("Skip PackageManagerService.applyPostResolutionFilter: ${e.message}", e)
            emptySet<XposedUnhook>()
        }
        if (resolutionHooks.isNotEmpty()) {
            hooked.add("PackageManagerService.applyPostResolutionFilter")
        }
        return filterHooks.isNotEmpty() && resolutionHooks.isNotEmpty()
    }

    private fun shouldFilterApplication(callingUid: Int, target: Any?, userId: Int): Boolean {
        val callerPackages = getCallerPackages(callingUid) ?: return false
        val targetPackage = extractPackageName(target) ?: return false
        return shouldHidePackage(callingUid, callerPackages, targetPackage) &&
            !uriPermissions.allows(callingUid, targetPackage, userId)
    }

    private fun getCallerPackages(callingUid: Int): List<String>? {
        if (callingUid < Process.FIRST_APPLICATION_UID) {
            return null
        }
        if (!PrivilegeSettingsStore.shouldHideUid(callingUid)) {
            return null
        }
        val packages = VpnAppStore.getPackagesForUid(callingUid)
        if (packages.isEmpty()) {
            return null
        }
        if (packages.contains(BuildConfig.APPLICATION_ID)) {
            return null
        }
        return packages
    }

    private fun shouldHidePackage(
        callingUid: Int,
        callerPackages: List<String>,
        targetPackage: String,
    ): Boolean {
        if (callerPackages.contains(targetPackage)) {
            return false
        }
        val userId = callingUid / PER_USER_RANGE
        if (!VpnAppStore.isVpnPackage(targetPackage, userId)) {
            return false
        }
        return true
    }

    private fun extractPackageName(arg: Any?): String? {
        if (arg == null) return null
        try {
            val argClass = arg.javaClass
            val method = if (lastPackageNameClass == argClass && getPackageNameMethod != null) {
                getPackageNameMethod!!
            } else {
                argClass.getMethod("getPackageName").also {
                    lastPackageNameClass = argClass
                    getPackageNameMethod = it
                }
            }
            val result = method.invoke(arg) as String?
            if (!result.isNullOrEmpty()) {
                return result
            }
        } catch (_: NoSuchMethodException) {
        } catch (e: Throwable) {
            HookErrorStore.w(SOURCE, "extractPackageName via getPackageName() failed for ${arg.javaClass.name}", e)
        }
        val fields = arrayOf("packageName", "mPackageName", "name", "mName")
        for (name in fields) {
            val field = api.findFieldIfExists(arg.javaClass, name) ?: continue
            try {
                val result = field.get(arg) as String?
                if (!result.isNullOrEmpty()) {
                    return result
                }
            } catch (e: Throwable) {
                HookErrorStore.w(SOURCE, "extractPackageName via field $name failed for ${arg.javaClass.name}", e)
            }
        }
        HookErrorStore.w(SOURCE, "extractPackageName failed for ${arg.javaClass.name}")
        return null
    }
}

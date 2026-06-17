package io.nekohasekai.sfa.xposed.hooks.hidevpnapp

import android.content.ContentResolver
import android.content.pm.ProviderInfo
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.Process
import io.nekohasekai.sfa.xposed.HookErrorStore
import io.nekohasekai.sfa.xposed.PrivilegeSettingsStore
import io.nekohasekai.sfa.xposed.VpnAppStore
import io.nekohasekai.sfa.xposed.hooks.MethodHook
import io.nekohasekai.sfa.xposed.hooks.XposedApi
import java.lang.reflect.Executable

internal class UriPermissionScope internal constructor(
    private val api: XposedApi,
    private val classLoader: ClassLoader,
    private val sdkInt: Int,
    private val logWarn: (String, Throwable?) -> Unit,
    private val logError: (String, Throwable) -> Unit,
    private val resolveAccessOverride: ((String, Array<Any?>) -> Access?)? = null,
) : MethodHook {
    constructor(
        api: XposedApi,
        classLoader: ClassLoader,
        sdkInt: Int = Build.VERSION.SDK_INT,
        logWarn: (String, Throwable?) -> Unit = { message, error -> HookErrorStore.w(SOURCE, message, error) },
        logError: (String, Throwable) -> Unit = { message, error -> HookErrorStore.e(SOURCE, message, error) },
    ) : this(
        api = api,
        classLoader = classLoader,
        sdkInt = sdkInt,
        logWarn = logWarn,
        logError = logError,
        resolveAccessOverride = null,
    )

    internal companion object {
        const val SOURCE = "UriPermissionScope"
        private const val PER_USER_RANGE = 100000
    }

    internal data class Access(val callingUid: Int, val userId: Int, val packages: List<String>)

    private class Frame(
        val method: Executable,
        val access: Access?,
        val previous: Frame?,
    )

    private val current = ThreadLocal<Frame>()
    private val grants by lazy {
        val services = api.findClass("com.android.server.LocalServices", classLoader)
        val type = api.findClass("com.android.server.uri.UriGrantsManagerInternal", classLoader)
        api.findMethod(services, "getService", Class::class.java).invoke(null, type)
    }

    fun install(hooked: MutableList<String>): Boolean {
        val intType = Int::class.javaPrimitiveType!!
        var allHooked = true
        if (sdkInt >= Build.VERSION_CODES.S) {
            allHooked = hook(
                hooked,
                "am.ActivityManagerService",
                "checkUriPermission",
                Uri::class.java,
                intType,
                intType,
                intType,
                intType,
                IBinder::class.java,
            ) && allHooked
        }
        val resolverHooked = when {
            sdkInt >= Build.VERSION_CODES.TIRAMISU ->
                hook(
                    hooked,
                    "pm.ComputerEngine",
                    "resolveContentProvider",
                    String::class.java,
                    Long::class.javaPrimitiveType!!,
                    intType,
                    intType,
                )
            sdkInt >= Build.VERSION_CODES.S ->
                hook(
                    hooked,
                    "pm.PackageManagerService",
                    "resolveContentProviderInternal",
                    String::class.java,
                    intType,
                    intType,
                    intType,
                )
            else ->
                hook(
                    hooked,
                    "pm.PackageManagerService",
                    "resolveContentProviderInternal",
                    String::class.java,
                    intType,
                    intType,
                )
        }
        return allHooked && resolverHooked
    }

    private fun hook(hooked: MutableList<String>, owner: String, name: String, vararg types: Class<*>): Boolean = try {
        val target = api.findClass("com.android.server.$owner", classLoader)
        api.findAndHookMethod(target, name, *types, this)
        hooked.add("${owner.substringAfterLast('.')}.$name")
        true
    } catch (e: Throwable) {
        logWarn("Skip $owner.$name: ${e.message}", e)
        false
    }

    override fun before(param: MethodHookParam) {
        val previous = current.get()
        val access = try {
            resolveAccessOverride?.invoke(param.method.name, param.args) ?: if (param.method.name == "checkUriPermission") {
                checkPermission(param.args)
            } else {
                resolveProvider(param.args)
            }
        } catch (e: Throwable) {
            logError("Failed to check URI access", e)
            null
        }
        if (access != null || previous != null) {
            current.set(Frame(param.method, access, previous))
        }
    }

    override fun after(param: MethodHookParam) {
        val frame = current.get() ?: return
        if (frame.method != param.method) return
        if (frame.previous == null) {
            current.remove()
        } else {
            current.set(frame.previous)
        }
    }

    fun allows(callingUid: Int, targetPackage: String, userId: Int): Boolean {
        val access = current.get()?.access ?: return false
        return access.callingUid == callingUid && access.userId == userId && targetPackage in access.packages
    }

    internal fun hasActiveFrame(): Boolean = current.get() != null

    private fun checkPermission(args: Array<Any?>): Access? {
        val callingUid = Binder.getCallingUid()
        val targetUid = args[2] as Int
        if (callingUid == targetUid || !Process.isApplicationUid(targetUid) ||
            callingUid < Process.FIRST_APPLICATION_UID ||
            !PrivilegeSettingsStore.shouldHideUid(callingUid)
        ) {
            return null
        }
        val uri = args[0] as? Uri ?: return null
        if (uri.scheme != ContentResolver.SCHEME_CONTENT) return null
        val authority = uri.authority ?: return null
        val provider = VpnAppStore.resolveContentProvider(authority, args[4] as Int) ?: return null
        if (provider.applicationInfo.uid != callingUid) return null
        return Access(callingUid, targetUid / PER_USER_RANGE, VpnAppStore.getPackagesForUid(targetUid))
    }

    private fun resolveProvider(args: Array<Any?>): Access? {
        val callingUid = args.getOrNull(3) as? Int ?: Binder.getCallingUid()
        if (callingUid < Process.FIRST_APPLICATION_UID || !PrivilegeSettingsStore.shouldHideUid(callingUid)) return null
        val name = args[0] as? String ?: return null
        val separator = name.lastIndexOf('@')
        val userId = if (separator < 0) args[2] as Int else name.substring(0, separator).toIntOrNull() ?: return null
        val authority = name.substring(separator + 1)
        val info = ProviderInfo().apply { this.authority = authority }
        val grantsService = grants ?: return null
        if (api.callMethod(grantsService, "checkAuthorityGrants", callingUid, info, userId, true) != true) return null
        val provider = VpnAppStore.resolveContentProvider(authority, userId) ?: return null
        return Access(callingUid, userId, listOf(provider.packageName))
    }
}

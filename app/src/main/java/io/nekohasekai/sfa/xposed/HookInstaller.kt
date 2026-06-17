package io.nekohasekai.sfa.xposed

import android.content.Context
import io.nekohasekai.sfa.xposed.hooks.HookIConnectivityManagerOnTransact
import io.nekohasekai.sfa.xposed.hooks.XHook
import io.nekohasekai.sfa.xposed.hooks.XposedApi
import io.nekohasekai.sfa.xposed.hooks.hidevpn.ConnectivityServiceHookHelper
import io.nekohasekai.sfa.xposed.hooks.hidevpn.HookNetworkCapabilitiesWriteToParcel
import io.nekohasekai.sfa.xposed.hooks.hidevpn.HookNetworkInterfaceGetName
import io.nekohasekai.sfa.xposed.hooks.hidevpnapp.HookPackageManagerGetInstalledPackages
import java.util.concurrent.atomic.AtomicBoolean

object HookInstaller {

    private const val TAG = "XposedInit"
    private val installed = AtomicBoolean(false)

    private val activityThreadClass by lazy { Class.forName("android.app.ActivityThread") }
    private val currentActivityThreadMethod by lazy { activityThreadClass.getMethod("currentActivityThread") }
    private val getSystemContextMethod by lazy { activityThreadClass.getMethod("getSystemContext") }

    fun install(api: XposedApi, classLoader: ClassLoader): Boolean {
        if (!installed.compareAndSet(false, true)) {
            HookErrorStore.i(TAG, "Hooks already installed")
            return true
        }
        PrivilegeSettingsStore.loadFromDisk()
        val systemContext = resolveSystemContext()
        HookErrorStore.i(TAG, "handleSystemServerLoaded")
        val hooks = arrayOf(
            ConnectivityServiceHookHelper(api, classLoader),
            HookIConnectivityManagerOnTransact(api, classLoader, systemContext),
            HookPackageManagerGetInstalledPackages(api, classLoader),
            HookNetworkCapabilitiesWriteToParcel(api),
            HookNetworkInterfaceGetName(api, classLoader),
        )

        return installHooks(hooks)
    }

    internal fun installHooks(
        hooks: Array<out XHook>,
        onError: (XHook, Throwable) -> Unit = { hook, error ->
            HookErrorStore.e(
                TAG,
                "Failed to inject ${hook.javaClass.simpleName}",
                error,
            )
        },
    ): Boolean {
        var allSucceeded = true
        hooks.forEach { hook ->
            try {
                hook.injectHook()
                if (!hook.isInstalled()) {
                    allSucceeded = false
                }
            } catch (e: Throwable) {
                allSucceeded = false
                onError(hook, e)
            }
        }
        return allSucceeded
    }

    private fun resolveSystemContext(): Context? = try {
        val currentThread = currentActivityThreadMethod.invoke(null)
        getSystemContextMethod.invoke(currentThread) as? Context
    } catch (e: Throwable) {
        HookErrorStore.e(TAG, "resolveSystemContext failed", e)
        null
    }
}

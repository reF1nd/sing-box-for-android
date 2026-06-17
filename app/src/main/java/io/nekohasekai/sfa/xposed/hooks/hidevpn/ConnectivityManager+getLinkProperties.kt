package io.nekohasekai.sfa.xposed.hooks.hidevpn

import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.os.Binder
import io.nekohasekai.sfa.xposed.HookErrorStore
import io.nekohasekai.sfa.xposed.VpnSanitizer
import io.nekohasekai.sfa.xposed.hooks.SafeMethodHook

class HookConnectivityManagerGetLinkProperties internal constructor(
    private val helper: ConnectivityServiceHookHelper,
    private val logWarn: (String, Throwable?) -> Unit,
) {
    constructor(helper: ConnectivityServiceHookHelper) : this(
        helper = helper,
        logWarn = { message, error -> HookErrorStore.w(SOURCE, message, error) },
    )

    private companion object {
        private const val SOURCE = "HookGetLinkProperties"
    }

    fun install(): Boolean {
        var allInstalled = true

        if (helper.sdkInt >= 30) {
            try {
                hookLinkPropertiesRestricted()
            } catch (e: Throwable) {
                allInstalled = false
                logWarn("hookLinkPropertiesRestricted failed: ${e.message}", e)
            }
        }

        try {
            hookGetLinkProperties()
        } catch (e: Throwable) {
            allInstalled = false
            logWarn("hookGetLinkProperties failed: ${e.message}", e)
        }

        try {
            hookGetLinkPropertiesForType()
        } catch (e: Throwable) {
            allInstalled = false
            logWarn("hookGetLinkPropertiesForType failed: ${e.message}", e)
        }

        return allInstalled
    }

    private fun hookLinkPropertiesRestricted() {
        // Renamed to sanitizeLinkPropertiesForCallerAndUid in the Android 17 QPR2 connectivity
        // module. The 3-argument overload only forwards to the 4-argument one, which callbacks
        // also call directly, so hook the 4-argument overload only.
        val method = helper.api.findMethodIfExists(
            helper.cls,
            "sanitizeLinkPropertiesForCallerAndUid",
            LinkProperties::class.java,
            Int::class.javaPrimitiveType!!,
            Int::class.javaPrimitiveType!!,
            Int::class.javaPrimitiveType!!,
        ) ?: helper.api.findMethod(
            helper.cls,
            "linkPropertiesRestrictedForCallerPermissions",
            LinkProperties::class.java,
            Int::class.javaPrimitiveType!!,
            Int::class.javaPrimitiveType!!,
        )
        helper.api.hook(
            method,
            object : SafeMethodHook(SOURCE) {
                override fun afterHook(param: MethodHookParam) {
                    val callerUid = param.args[2] as Int
                    val lp = param.result as? LinkProperties ?: return
                    if (!VpnSanitizer.shouldHide(callerUid)) return
                    val vpnInterfaceNames = helper.getVpnInterfaceNames(param.thisObject, callerUid)
                    if (!VpnSanitizer.hasVpnInterface(lp, vpnInterfaceNames)) return
                    val underlying = helper.getUnderlyingLinkProperties(param.thisObject, callerUid)
                    param.result = underlying ?: VpnSanitizer.sanitizeLinkProperties(lp, vpnInterfaceNames)
                }
            },
        )
    }

    private fun hookGetLinkProperties() {
        helper.api.findAndHookMethod(
            helper.cls,
            "getLinkProperties",
            Network::class.java,
            object : SafeMethodHook(SOURCE) {
                override fun afterHook(param: MethodHookParam) {
                    val uid = Binder.getCallingUid()
                    if (!helper.shouldHide(param.thisObject, uid)) return
                    val network = param.args[0] as? Network ?: return
                    val lp = param.result as? LinkProperties ?: return
                    if (!helper.isVpnNetwork(param.thisObject, network)) return
                    val underlying = helper.getUnderlyingLinkProperties(param.thisObject, uid)
                    param.result = underlying ?: VpnSanitizer.sanitizeLinkProperties(lp, setOfNotNull(lp.interfaceName))
                }
            },
        )
    }

    private fun hookGetLinkPropertiesForType() {
        helper.api.findAndHookMethod(
            helper.cls,
            "getLinkPropertiesForType",
            Int::class.javaPrimitiveType,
            object : SafeMethodHook(SOURCE) {
                override fun afterHook(param: MethodHookParam) {
                    val uid = Binder.getCallingUid()
                    if (!helper.shouldHide(param.thisObject, uid)) return
                    val networkType = param.args[0] as Int
                    if (networkType == ConnectivityManager.TYPE_VPN) {
                        param.result = null
                    }
                }
            },
        )
    }
}

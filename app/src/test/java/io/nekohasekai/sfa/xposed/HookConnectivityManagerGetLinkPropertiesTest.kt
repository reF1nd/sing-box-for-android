package io.nekohasekai.sfa.xposed

import android.net.LinkProperties
import android.net.Network
import io.nekohasekai.sfa.xposed.hooks.MethodHook
import io.nekohasekai.sfa.xposed.hooks.XposedApi
import io.nekohasekai.sfa.xposed.hooks.XposedUnhook
import io.nekohasekai.sfa.xposed.hooks.hidevpn.ConnectivityServiceHookHelper
import io.nekohasekai.sfa.xposed.hooks.hidevpn.HookConnectivityManagerGetLinkProperties
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Executable
import java.lang.reflect.Method

class HookConnectivityManagerGetLinkPropertiesTest {
    private class FakeNetworkAgentInfo {
        fun isVPN(): Boolean = false

        fun network(): Network? = null
    }

    private class Qpr2ConnectivityService {
        fun getVpnForUid(uid: Int): Any? = null

        fun getVpnUnderlyingNetworks(uid: Int): Array<Network>? = null

        fun getNetworkAgentInfoForNetwork(network: Network?): Any? = null

        fun getDefaultNetwork(): Any? = null

        fun sanitizeLinkPropertiesForCallerAndUid(lp: LinkProperties?, callerPid: Int, callerUid: Int): LinkProperties? = lp

        fun sanitizeLinkPropertiesForCallerAndUid(
            lp: LinkProperties?,
            callerPid: Int,
            callerUid: Int,
            flags: Int,
        ): LinkProperties? = lp

        fun getLinkProperties(network: Network?): LinkProperties? = null

        fun getLinkPropertiesForType(networkType: Int): LinkProperties? = null
    }

    private class LegacyConnectivityService {
        fun getVpnForUid(uid: Int): Any? = null

        fun getVpnUnderlyingNetworks(uid: Int): Array<Network>? = null

        fun getNetworkAgentInfoForNetwork(network: Network?): Any? = null

        fun getDefaultNetwork(): Any? = null

        fun linkPropertiesRestrictedForCallerPermissions(
            lp: LinkProperties?,
            callerPid: Int,
            callerUid: Int,
        ): LinkProperties? = lp

        fun getLinkProperties(network: Network?): LinkProperties? = null

        fun getLinkPropertiesForType(networkType: Int): LinkProperties? = null
    }

    private class RecordingXposedApi(
        private val failMethodName: String? = null,
    ) : XposedApi {
        val hookedMethods = ArrayList<Method>()

        override fun hook(executable: Executable, hook: MethodHook): XposedUnhook {
            val method = executable as Method
            if (method.name == failMethodName) {
                throw IllegalStateException("hook failed for ${method.name}")
            }
            hookedMethods.add(method)
            return object : XposedUnhook {
                override fun unhook() {}
            }
        }

        override fun invokeOriginal(executable: Executable, thisObject: Any?, args: Array<Any?>): Any? = null

        override fun findClass(name: String, classLoader: ClassLoader?): Class<*> {
            if (name.endsWith(".NetworkAgentInfo")) {
                return FakeNetworkAgentInfo::class.java
            }
            return super.findClass(name, classLoader)
        }
    }

    private fun createHelper(
        api: XposedApi,
        serviceClass: Class<*>,
        sdkInt: Int = 37,
    ): ConnectivityServiceHookHelper = ConnectivityServiceHookHelper(
        api = api,
        classLoader = serviceClass.classLoader!!,
        sdkInt = sdkInt,
        findConnectivityServiceClassOverride = { serviceClass },
        installSubHooksOverride = { helper ->
            HookConnectivityManagerGetLinkProperties(
                helper = helper,
                logWarn = { _, _ -> },
            ).install()
        },
        logInfo = {},
        logWarn = { _, _ -> },
    )

    @Test
    fun hooksQpr2FourArgSanitizeLinkPropertiesOverload() {
        val api = RecordingXposedApi()
        val helper = createHelper(api, Qpr2ConnectivityService::class.java)

        val allInstalled = HookInstaller.installHooks(
            hooks = arrayOf(helper),
            onError = { _, _ -> },
        )

        assertTrue(helper.isInstalled())
        assertTrue(allInstalled)
        assertEquals(
            listOf(
                "sanitizeLinkPropertiesForCallerAndUid:4",
                "getLinkProperties:1",
                "getLinkPropertiesForType:1",
            ),
            api.hookedMethods.map { "${it.name}:${it.parameterCount}" },
        )
    }

    @Test
    fun fallsBackToLegacyLinkPropertiesRestrictedMethod() {
        val api = RecordingXposedApi()
        val helper = createHelper(api, LegacyConnectivityService::class.java, sdkInt = 35)

        val allInstalled = HookInstaller.installHooks(
            hooks = arrayOf(helper),
            onError = { _, _ -> },
        )

        assertTrue(helper.isInstalled())
        assertTrue(allInstalled)
        assertEquals(
            listOf(
                "linkPropertiesRestrictedForCallerPermissions:3",
                "getLinkProperties:1",
                "getLinkPropertiesForType:1",
            ),
            api.hookedMethods.map { "${it.name}:${it.parameterCount}" },
        )
    }

    @Test
    fun preservesOldHooksWhenLinkPropertiesHookFailsPartially() {
        val api = RecordingXposedApi(failMethodName = "sanitizeLinkPropertiesForCallerAndUid")
        val helper = createHelper(api, Qpr2ConnectivityService::class.java)

        val allInstalled = HookInstaller.installHooks(
            hooks = arrayOf(helper),
            onError = { _, _ -> },
        )

        assertFalse(helper.isInstalled())
        assertFalse(allInstalled)
        assertEquals(
            listOf(
                "getLinkProperties:1",
                "getLinkPropertiesForType:1",
            ),
            api.hookedMethods.map { "${it.name}:${it.parameterCount}" },
        )

        var oldRestrictedUnhooked = false
        var oldGetLinkPropsUnhooked = false
        val summary = HotReloadHookReleaser.release(
            oldHooks = listOf(
                HotReloadOldHook(id = "restricted-id", unhook = { oldRestrictedUnhooked = true }),
                HotReloadOldHook(id = "get-lp-id", unhook = { oldGetLinkPropsUnhooked = true }),
            ),
            replacedHookIds = setOf("get-lp-id"),
            preserveUnreplaced = !allInstalled,
        )

        assertEquals(HotReloadReleaseSummary(replaced = 1, released = 0, preserved = 1), summary)
        assertFalse(oldRestrictedUnhooked)
        assertFalse(oldGetLinkPropsUnhooked)
    }
}

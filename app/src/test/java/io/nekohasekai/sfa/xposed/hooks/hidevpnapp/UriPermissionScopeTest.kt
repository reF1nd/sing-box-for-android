package io.nekohasekai.sfa.xposed.hooks.hidevpnapp

import io.nekohasekai.sfa.xposed.hooks.MethodHook
import io.nekohasekai.sfa.xposed.hooks.MethodHookParam
import io.nekohasekai.sfa.xposed.hooks.XposedApi
import io.nekohasekai.sfa.xposed.hooks.XposedUnhook
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Executable

class UriPermissionScopeTest {
    private class DummyTargets {
        fun checkUriPermission() {}
        fun resolveContentProvider() {}
    }

    private val noopApi = object : XposedApi {
        override fun hook(executable: Executable, hook: MethodHook): XposedUnhook = object : XposedUnhook {
            override fun unhook() {}
        }

        override fun invokeOriginal(executable: Executable, thisObject: Any?, args: Array<Any?>): Any? = null
    }

    private val checkUriMethod = DummyTargets::class.java.getDeclaredMethod("checkUriPermission")
    private val resolveProviderMethod = DummyTargets::class.java.getDeclaredMethod("resolveContentProvider")

    @Test
    fun cleansUpAcrossDistinctLegacyMethodHookParamInstances() {
        val scope = UriPermissionScope(
            api = noopApi,
            classLoader = javaClass.classLoader!!,
            sdkInt = 34,
            logWarn = { _, _ -> },
            logError = { _, _ -> },
            resolveAccessOverride = { methodName, _ ->
                if (methodName == "checkUriPermission") {
                    UriPermissionScope.Access(callingUid = 10123, userId = 0, packages = listOf("com.example.vpn"))
                } else {
                    null
                }
            },
        )

        val beforeParam = MethodHookParam(checkUriMethod, null, emptyArray())
        val afterParam = MethodHookParam(checkUriMethod, null, emptyArray())
        afterParam.switchToAfter()

        scope.before(beforeParam)
        assertTrue(scope.hasActiveFrame())
        assertTrue(scope.allows(callingUid = 10123, targetPackage = "com.example.vpn", userId = 0))
        assertFalse(scope.allows(callingUid = 10123, targetPackage = "com.example.other", userId = 0))

        // Distinct wrapper instance (as created by LegacyXposedApi.toHookParam()) must still pop cleanly.
        scope.after(afterParam)
        assertFalse(scope.hasActiveFrame())
        assertFalse(scope.allows(callingUid = 10123, targetPackage = "com.example.vpn", userId = 0))
    }

    @Test
    fun isolatesNestedScopesAndRestoresOuterFrameOnException() {
        var failNested = false
        val loggedErrors = mutableListOf<String>()
        val scope = UriPermissionScope(
            api = noopApi,
            classLoader = javaClass.classLoader!!,
            sdkInt = 34,
            logWarn = { _, _ -> },
            logError = { message, _ -> loggedErrors.add(message) },
            resolveAccessOverride = { methodName, _ ->
                when (methodName) {
                    "checkUriPermission" -> UriPermissionScope.Access(
                        callingUid = 10200,
                        userId = 0,
                        packages = listOf("com.example.vpn"),
                    )
                    "resolveContentProvider" -> {
                        if (failNested) throw IllegalStateException("boom")
                        null
                    }
                    else -> null
                }
            },
        )

        val outerBefore = MethodHookParam(checkUriMethod, null, emptyArray())
        scope.before(outerBefore)
        assertTrue(scope.allows(10200, "com.example.vpn", 0))

        // Nested unauthorized call must temporarily mask outer authorization, then restore it.
        failNested = true
        val innerBefore = MethodHookParam(resolveProviderMethod, null, emptyArray())
        scope.before(innerBefore)
        assertEquals(1, loggedErrors.size)
        assertFalse(scope.allows(10200, "com.example.vpn", 0))

        val innerAfter = MethodHookParam(resolveProviderMethod, null, emptyArray()).apply {
            setOriginalThrowable(RuntimeException("target failed"))
            switchToAfter()
        }
        scope.after(innerAfter)
        assertTrue(scope.allows(10200, "com.example.vpn", 0))

        val outerAfter = MethodHookParam(checkUriMethod, null, emptyArray()).apply {
            switchToAfter()
        }
        scope.after(outerAfter)
        assertFalse(scope.hasActiveFrame())
        assertFalse(scope.allows(10200, "com.example.vpn", 0))
    }
}

package io.nekohasekai.sfa.xposed

import io.nekohasekai.sfa.xposed.hooks.MethodHook
import io.nekohasekai.sfa.xposed.hooks.XHook
import io.nekohasekai.sfa.xposed.hooks.XposedApi
import io.nekohasekai.sfa.xposed.hooks.XposedUnhook
import io.nekohasekai.sfa.xposed.hooks.hidevpnapp.HookPackageManagerGetInstalledPackages
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Executable

class XposedHotReloadResolverTest {
    private class StubClassLoader(val supportsSystemServer: Boolean) : ClassLoader(null)

    private class FakeAppsFilterBase

    private class FakeActivityManagerService

    private class FakeComputerEngine

    private class FakeXposedApi(
        private val failShouldFilterApplication: Boolean = false,
        private val failUriHookMethod: String? = null,
    ) : XposedApi {
        val hookedMethods = mutableListOf<String>()

        override fun hook(executable: Executable, hook: MethodHook): XposedUnhook = object : XposedUnhook {
            override fun unhook() {}
        }

        override fun invokeOriginal(executable: Executable, thisObject: Any?, args: Array<Any?>): Any? = null

        override fun findClass(name: String, classLoader: ClassLoader?): Class<*> = findClassIfExists(name, classLoader)
            ?: throw ClassNotFoundException(name)

        override fun findClassIfExists(name: String, classLoader: ClassLoader?): Class<*>? = when (name) {
            "com.android.server.pm.AppsFilterBase" -> FakeAppsFilterBase::class.java
            "com.android.server.am.ActivityManagerService" -> FakeActivityManagerService::class.java
            "com.android.server.pm.ComputerEngine" -> FakeComputerEngine::class.java
            else -> null
        }

        override fun findAndHookMethod(
            target: Class<*>,
            methodName: String,
            vararg parameterTypesAndHook: Any?,
        ): XposedUnhook {
            if (methodName == failUriHookMethod) {
                throw IllegalStateException("uri hook failed: $methodName")
            }
            hookedMethods.add("${target.simpleName}.$methodName")
            return object : XposedUnhook {
                override fun unhook() {}
            }
        }

        override fun hookAllMethods(
            target: Class<*>,
            methodName: String,
            hook: MethodHook,
        ): Set<XposedUnhook> {
            if (methodName == "shouldFilterApplication" && failShouldFilterApplication) {
                throw IllegalStateException("hook failed")
            }
            hookedMethods.add("${target.simpleName}.$methodName")
            return setOf(
                object : XposedUnhook {
                    override fun unhook() {}
                },
            )
        }
    }

    @Test
    fun prefersSavedClassLoaderWhenValid() {
        val saved = StubClassLoader(supportsSystemServer = true)
        val oldSystemServer = StubClassLoader(supportsSystemServer = true)
        val resolved = SystemServerClassLoaderResolver.resolve(
            savedState = saved,
            candidateClassLoaders = sequenceOf(oldSystemServer),
            systemClassLoader = StubClassLoader(supportsSystemServer = false),
            canLoadSystemServer = { (it as? StubClassLoader)?.supportsSystemServer == true },
        )
        assertSame(saved, resolved)
    }

    @Test
    fun skipsBootClassLoaderAndSelectsSystemServerLoaderFromOldHooks() {
        val bootLike = StubClassLoader(supportsSystemServer = false)
        val systemServer = StubClassLoader(supportsSystemServer = true)
        val resolved = SystemServerClassLoaderResolver.resolve(
            savedState = null,
            candidateClassLoaders = sequenceOf(bootLike, systemServer),
            systemClassLoader = bootLike,
            canLoadSystemServer = { (it as? StubClassLoader)?.supportsSystemServer == true },
        )
        assertSame(systemServer, resolved)
    }

    @Test
    fun returnsNullWhenNoCandidateCanLoadSystemServer() {
        val bootLike = StubClassLoader(supportsSystemServer = false)
        val resolved = SystemServerClassLoaderResolver.resolve(
            savedState = bootLike,
            candidateClassLoaders = sequenceOf(bootLike),
            systemClassLoader = bootLike,
            canLoadSystemServer = { (it as? StubClassLoader)?.supportsSystemServer == true },
        )
        assertNull(resolved)
    }

    @Test
    fun preservesOldHideApplistHookWhenReinstallFailsInternally() {
        val failingPmHook = HookPackageManagerGetInstalledPackages(
            api = FakeXposedApi(failShouldFilterApplication = true),
            classLoader = StubClassLoader(supportsSystemServer = true),
            sdkInt = 34,
            logInfo = {},
            logWarn = { _, _ -> },
            logError = {},
        )
        val healthyHook = object : XHook {
            override fun injectHook() {}
        }

        val allInstalled = HookInstaller.installHooks(
            hooks = arrayOf(healthyHook, failingPmHook),
            onError = { _, _ -> },
        )
        assertFalse(failingPmHook.isInstalled())
        assertFalse(allInstalled)

        var oldHealthyUnhooked = false
        var oldFilterUnhooked = false
        val summary = HotReloadHookReleaser.release(
            oldHooks = listOf(
                HotReloadOldHook(id = "healthy-id", unhook = { oldHealthyUnhooked = true }),
                HotReloadOldHook(id = "should-filter-id", unhook = { oldFilterUnhooked = true }),
            ),
            replacedHookIds = setOf("healthy-id"),
            preserveUnreplaced = !allInstalled,
        )

        assertEquals(HotReloadReleaseSummary(replaced = 1, released = 0, preserved = 1), summary)
        assertFalse(oldHealthyUnhooked)
        assertFalse(oldFilterUnhooked)
    }

    @Test
    fun preservesOldHooksWhenUriPermissionHookFailsDuringHotReload() {
        val api = FakeXposedApi(failUriHookMethod = "checkUriPermission")
        val partialPmHook = HookPackageManagerGetInstalledPackages(
            api = api,
            classLoader = StubClassLoader(supportsSystemServer = true),
            sdkInt = 34,
            logInfo = {},
            logWarn = { _, _ -> },
            logError = {},
        )

        val allInstalled = HookInstaller.installHooks(
            hooks = arrayOf(partialPmHook),
            onError = { _, _ -> },
        )
        assertFalse(partialPmHook.isInstalled())
        assertFalse(allInstalled)

        var oldUriHookUnhooked = false
        val summary = HotReloadHookReleaser.release(
            oldHooks = listOf(
                HotReloadOldHook(id = "should-filter-id", unhook = {}),
                HotReloadOldHook(id = "check-uri-permission-id", unhook = { oldUriHookUnhooked = true }),
            ),
            replacedHookIds = setOf("should-filter-id"),
            preserveUnreplaced = !allInstalled,
        )

        assertEquals(HotReloadReleaseSummary(replaced = 1, released = 0, preserved = 1), summary)
        assertFalse(oldUriHookUnhooked)
    }

    @Test
    fun releasesObsoleteOldHooksWhenAllHooksReinstallSuccessfully() {
        val api = FakeXposedApi(failShouldFilterApplication = false)
        val succeedingPmHook = HookPackageManagerGetInstalledPackages(
            api = api,
            classLoader = StubClassLoader(supportsSystemServer = true),
            sdkInt = 34,
            logInfo = {},
            logWarn = { _, _ -> },
            logError = {},
        )

        val allInstalled = HookInstaller.installHooks(
            hooks = arrayOf(succeedingPmHook),
            onError = { _, _ -> },
        )
        assertTrue(succeedingPmHook.isInstalled())
        assertTrue(allInstalled)
        assertTrue(api.hookedMethods.contains("FakeActivityManagerService.checkUriPermission"))
        assertTrue(api.hookedMethods.contains("FakeComputerEngine.resolveContentProvider"))

        var replacedUnhooked = false
        var obsoleteUnhooked = false
        val summary = HotReloadHookReleaser.release(
            oldHooks = listOf(
                HotReloadOldHook(id = "should-filter-id", unhook = { replacedUnhooked = true }),
                HotReloadOldHook(id = "removed-legacy-id", unhook = { obsoleteUnhooked = true }),
            ),
            replacedHookIds = setOf("should-filter-id"),
            preserveUnreplaced = !allInstalled,
        )

        assertEquals(HotReloadReleaseSummary(replaced = 1, released = 1, preserved = 0), summary)
        assertFalse(replacedUnhooked)
        assertTrue(obsoleteUnhooked)
    }
}

package io.nekohasekai.sfa.xposed

import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface
import io.nekohasekai.sfa.xposed.hooks.ModernXposedApi

class XposedInit : XposedModule() {

    @Volatile
    private var systemServerClassLoader: ClassLoader? = null

    override fun onSystemServerStarting(param: XposedModuleInterface.SystemServerStartingParam) {
        systemServerClassLoader = param.classLoader
        HookErrorStore.i(TAG, "Using modern hooks for API $apiVersion")
        HookInstaller.install(ModernXposedApi(this), param.classLoader)
    }

    override fun onHotReloading(param: XposedModuleInterface.HotReloadingParam): Boolean {
        HookErrorStore.i(TAG, "Preparing API 102 hot reload")
        param.setSavedInstanceState(systemServerClassLoader)
        return true
    }

    override fun onHotReloaded(param: XposedModuleInterface.HotReloadedParam) {
        val oldHooks = param.oldHookHandles.map { OldHook(it, it.id) }
        if (!param.isSystemServer) {
            HookErrorStore.w(TAG, "Ignoring hot reload outside system_server")
            releaseOldHooks(oldHooks, emptySet(), preserveUnreplaced = false)
            return
        }

        val classLoader = SystemServerClassLoaderResolver.resolve(
            savedState = param.savedInstanceState,
            candidateClassLoaders = oldHooks.asSequence()
                .mapNotNull { it.handle.executable.declaringClass.classLoader },
            systemClassLoader = ClassLoader.getSystemClassLoader(),
            canLoadSystemServer = SystemServerClassLoaderResolver::canLoadSystemServerClasses,
        )
        if (classLoader == null) {
            HookErrorStore.e(TAG, "Unable to resolve system_server ClassLoader; preserving existing hooks")
            return
        }
        systemServerClassLoader = classLoader

        val api = ModernXposedApi(this)
        HookErrorStore.i(TAG, "Reinstalling hooks after API 102 hot reload")
        val allInstalled = HookInstaller.install(api, classLoader)
        releaseOldHooks(oldHooks, api.installedHookIds(), preserveUnreplaced = !allInstalled)
    }

    private fun releaseOldHooks(
        oldHooks: List<OldHook>,
        replacedHookIds: Set<String>,
        preserveUnreplaced: Boolean,
    ) {
        val summary = HotReloadHookReleaser.release(
            oldHooks = oldHooks.map { oldHook ->
                HotReloadOldHook(
                    id = oldHook.id,
                    unhook = { oldHook.handle.unhook() },
                )
            },
            replacedHookIds = replacedHookIds,
            preserveUnreplaced = preserveUnreplaced,
            onError = { e -> HookErrorStore.e(TAG, "Failed to release an old hook", e) },
        )
        HookErrorStore.i(
            TAG,
            "Hot reload completed: replaced=${summary.replaced}, released=${summary.released}, preserved=${summary.preserved}",
        )
    }

    private data class OldHook(
        val handle: XposedInterface.HookHandle,
        val id: String?,
    )

    companion object {
        const val TAG = "sing-box-lsposed"
    }
}

internal data class HotReloadOldHook(
    val id: String?,
    val unhook: () -> Unit,
)

internal data class HotReloadReleaseSummary(
    val replaced: Int,
    val released: Int,
    val preserved: Int,
)

internal object HotReloadHookReleaser {
    fun release(
        oldHooks: List<HotReloadOldHook>,
        replacedHookIds: Set<String>,
        preserveUnreplaced: Boolean,
        onError: (Throwable) -> Unit = {},
    ): HotReloadReleaseSummary {
        var replaced = 0
        var released = 0
        var preserved = 0
        oldHooks.forEach { oldHook ->
            if (oldHook.id?.let(replacedHookIds::contains) == true) {
                replaced++
                return@forEach
            }
            if (preserveUnreplaced) {
                preserved++
                return@forEach
            }
            try {
                oldHook.unhook()
                released++
            } catch (e: Throwable) {
                onError(e)
            }
        }
        return HotReloadReleaseSummary(
            replaced = replaced,
            released = released,
            preserved = preserved,
        )
    }
}

internal object SystemServerClassLoaderResolver {
    private const val PACKAGE_MANAGER_SERVICE_CLASS = "com.android.server.pm.PackageManagerService"

    fun canLoadSystemServerClasses(classLoader: ClassLoader): Boolean = try {
        Class.forName(PACKAGE_MANAGER_SERVICE_CLASS, false, classLoader)
        true
    } catch (_: Throwable) {
        false
    }

    fun resolve(
        savedState: Any?,
        candidateClassLoaders: Sequence<ClassLoader>,
        systemClassLoader: ClassLoader?,
        canLoadSystemServer: (ClassLoader) -> Boolean,
    ): ClassLoader? {
        val savedLoader = savedState as? ClassLoader
        if (savedLoader != null && canLoadSystemServer(savedLoader)) {
            return savedLoader
        }
        candidateClassLoaders.firstOrNull(canLoadSystemServer)?.let { return it }
        return systemClassLoader?.takeIf(canLoadSystemServer)
    }
}

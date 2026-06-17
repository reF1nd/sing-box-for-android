package io.nekohasekai.sfa.xposed.hooks.hidevpn

import android.content.Context
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkInfo
import android.os.Build
import android.os.IBinder
import android.os.Parcel
import android.util.SparseArray
import io.nekohasekai.sfa.xposed.HookErrorStore
import io.nekohasekai.sfa.xposed.PrivilegeSettingsStore
import io.nekohasekai.sfa.xposed.VpnAppStore
import io.nekohasekai.sfa.xposed.VpnSanitizer
import io.nekohasekai.sfa.xposed.hooks.SafeMethodHook
import io.nekohasekai.sfa.xposed.hooks.XHook
import io.nekohasekai.sfa.xposed.hooks.XposedApi
import io.nekohasekai.sfa.xposed.hooks.XposedUnhook
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

class ConnectivityServiceHookHelper internal constructor(
    val api: XposedApi,
    private val classLoader: ClassLoader,
    val sdkInt: Int,
    private val findConnectivityServiceClassOverride: (() -> Class<*>?)? = null,
    private val installSubHooksOverride: ((ConnectivityServiceHookHelper) -> Boolean)? = null,
    private val logInfo: (String) -> Unit = { message -> HookErrorStore.i(SOURCE, message) },
    private val logWarn: (String, Throwable?) -> Unit = { message, error -> HookErrorStore.w(SOURCE, message, error) },
) : XHook {
    constructor(api: XposedApi, classLoader: ClassLoader) : this(
        api = api,
        classLoader = classLoader,
        sdkInt = Build.VERSION.SDK_INT,
    )

    companion object {
        private const val SOURCE = "ConnectivityServiceHookHelper"
    }

    private val hooked = AtomicBoolean(false)
    private val allSubHooksInstalled = AtomicBoolean(false)
    private val initializerHooked = AtomicBoolean(false)
    private var classLoadUnhook: XposedUnhook? = null
    private var onTransactUnhook: XposedUnhook? = null
    private val serviceManagerHooked = AtomicBoolean(false)
    private var connectivityClassLoader: ClassLoader = classLoader
    private val skipLogKeys = ConcurrentHashMap<String, Boolean>()

    lateinit var cls: Class<*>
        private set

    private val serviceManagerClass by lazy { Class.forName("android.os.ServiceManager") }
    private val checkServiceMethod by lazy { serviceManagerClass.getMethod("checkService", String::class.java) }

    private var getVpnForUidMethod: Method? = null
    private lateinit var getVpnUnderlyingNetworksMethod: Method
    private lateinit var getNetworkAgentInfoForNetworkMethod: Method
    private var getFilteredNetworkInfoMethod: Method? = null
    private lateinit var getDefaultNetworkMethod: Method
    private lateinit var isVPNMethod: Method
    private var networkMethod: Method? = null
    private var networkForNetIdField: Field? = null

    override fun isInstalled(): Boolean = hooked.get() && allSubHooksInstalled.get()

    override fun injectHook() {
        val foundClass = findConnectivityServiceClassOverride?.invoke() ?: findConnectivityServiceClass()
        if (foundClass != null) {
            installHooks(foundClass, "direct")
            return
        }
        hookConnectivityServiceInitializer()
        hookClassLoaderFallback()
        hookOnTransactFallback()
        tryHookFromServiceManager()
    }

    private fun installHooks(cls: Class<*>, source: String) {
        if (!hooked.compareAndSet(false, true)) {
            return
        }
        this.cls = cls
        connectivityClassLoader = cls.classLoader ?: classLoader
        initMethodCache()
        logInfo(
            "Installing ConnectivityService hooks ($source) cls=${cls.name} loader=${connectivityClassLoader.javaClass.name}",
        )

        val subHooksInstalled = installSubHooksOverride?.invoke(this) ?: installAllSubHooks()
        allSubHooksInstalled.set(subHooksInstalled)

        logInfo("Hooked ConnectivityService ($source) cls=${cls.name}")
    }

    private fun installAllSubHooks(): Boolean {
        // Install all individual hooks
        HookConnectivityManagerGetActiveNetwork(this).install()
        HookConnectivityManagerGetActiveNetworkInfo(this).install()
        HookConnectivityManagerGetNetworkInfo(this).install()
        HookConnectivityManagerGetAllNetworkInfo(this).install()
        HookConnectivityManagerGetAllNetworks(this).install()
        HookConnectivityManagerGetNetworkForType(this).install()
        HookConnectivityManagerGetNetworkCapabilities(this).install()
        val linkPropertiesInstalled = HookConnectivityManagerGetLinkProperties(this).install()
        HookConnectivityManagerRequestNetwork(this).install()
        HookConnectivityManagerGetDefaultProxy(this).install()
        HookConnectivityManagerConnectivityAction(this).install()
        HookConnectivityManagerProxyChangeAction(this).install()
        return linkPropertiesInstalled
    }

    private fun initMethodCache() {
        val intType = Int::class.javaPrimitiveType!!
        val booleanType = Boolean::class.javaPrimitiveType!!
        val naiClass = resolveConnectivityModuleClass("NetworkAgentInfo", "connectivity")
        if (sdkInt >= 31) {
            getVpnForUidMethod = findDeclaredMethod(cls, "getVpnForUid", intType)
            if (getVpnForUidMethod == null) {
                logWarn("getVpnForUid not found; falling back to underlying networks", null)
            }
        }
        getVpnUnderlyingNetworksMethod = requireDeclaredMethod(cls, "getVpnUnderlyingNetworks", intType)
        getNetworkAgentInfoForNetworkMethod = requireDeclaredMethod(cls, "getNetworkAgentInfoForNetwork", Network::class.java)
        if (sdkInt >= 31) {
            getFilteredNetworkInfoMethod = findDeclaredMethod(
                cls,
                "getFilteredNetworkInfo",
                naiClass,
                intType,
                booleanType,
            )
            if (getFilteredNetworkInfoMethod == null) {
                logWarn("getFilteredNetworkInfo not found; network info sanitization disabled", null)
            }
        }
        getDefaultNetworkMethod = requireDeclaredMethod(cls, "getDefaultNetwork")
        isVPNMethod = requireDeclaredMethod(naiClass, "isVPN")
        networkMethod = findDeclaredMethod(naiClass, "network")
        if (networkMethod == null) {
            logWarn("NetworkAgentInfo.network() not found; falling back to field access", null)
        }
        networkForNetIdField = api.findFieldIfExists(cls, "mNetworkForNetId")
        if (getVpnForUidMethod == null && networkForNetIdField == null) {
            logWarn("mNetworkForNetId not found; renamed VPN interfaces cannot be detected", null)
        }
    }

    // region Service Discovery

    private fun findConnectivityServiceClass(): Class<*>? {
        val candidates = listOf(
            "com.android.server.ConnectivityService",
        )
        val loaders = listOf(
            classLoader,
            classLoader.parent,
            Thread.currentThread().contextClassLoader,
            ClassLoader.getSystemClassLoader(),
            ClassLoader.getSystemClassLoader()?.parent,
        )
        for (name in candidates) {
            for (loader in loaders) {
                try {
                    val found = if (loader != null) {
                        Class.forName(name, false, loader)
                    } else {
                        Class.forName(name)
                    }
                    HookErrorStore.i(
                        SOURCE,
                        "ConnectivityService class found: $name via ${loader?.javaClass?.name ?: "null"}",
                    )
                    return found
                } catch (_: Throwable) {
                }
            }
        }
        HookErrorStore.i(SOURCE, "ConnectivityService class not found in known classloaders")

        val initializerNames = listOf(
            "com.android.server.ConnectivityServiceInitializer",
            "com.android.server.ConnectivityServiceInitializerB",
        )
        for (name in initializerNames) {
            for (loader in loaders) {
                val initCls = try {
                    if (loader != null) Class.forName(name, false, loader) else Class.forName(name)
                } catch (_: Throwable) {
                    null
                } ?: continue
                try {
                    val field = initCls.getDeclaredField("mConnectivity")
                    val fieldType = field.type
                    if (fieldType.name.endsWith(".ConnectivityService")) {
                        HookErrorStore.i(
                            SOURCE,
                            "ConnectivityService class found via $name.mConnectivity: ${fieldType.name}",
                        )
                        return fieldType
                    }
                } catch (_: Throwable) {
                }
            }
        }

        return null
    }

    private fun hookConnectivityServiceInitializer() {
        if (sdkInt < 31) {
            HookErrorStore.d(SOURCE, "Skip ConnectivityServiceInitializer: sdk=$sdkInt (requires API 31+)")
            return
        }
        val candidates = listOf(
            "com.android.server.ConnectivityServiceInitializer",
            "com.android.server.ConnectivityServiceInitializerB",
        )
        val loaders = listOf(
            classLoader,
            classLoader.parent,
            Thread.currentThread().contextClassLoader,
            ClassLoader.getSystemClassLoader(),
            ClassLoader.getSystemClassLoader()?.parent,
        )
        for (name in candidates) {
            for (loader in loaders) {
                val cls = try {
                    if (loader != null) {
                        Class.forName(name, false, loader)
                    } else {
                        Class.forName(name)
                    }
                } catch (_: Throwable) {
                    null
                } ?: continue
                try {
                    if (initializerHooked.get()) {
                        return
                    }
                    api.findAndHookConstructor(
                        cls,
                        Context::class.java,
                        object : SafeMethodHook(SOURCE) {
                            override fun afterHook(param: MethodHookParam) {
                                if (hooked.get()) return
                                val instance = param.thisObject ?: return
                                val connectivity = findConnectivityServiceInstance(instance) ?: return
                                installHooks(connectivity.javaClass, "initializer_ctor")
                            }
                        },
                    )
                    api.findAndHookMethod(
                        cls,
                        "onStart",
                        object : SafeMethodHook(SOURCE) {
                            override fun afterHook(param: MethodHookParam) {
                                if (hooked.get()) return
                                val instance = param.thisObject ?: return
                                val connectivity = findConnectivityServiceInstance(instance) ?: return
                                installHooks(connectivity.javaClass, "initializer")
                            }
                        },
                    )
                    initializerHooked.set(true)
                    HookErrorStore.i(
                        SOURCE,
                        "Hooked $name (ctor/onStart) via ${loader?.javaClass?.name ?: "null"}",
                    )
                    return
                } catch (e: Throwable) {
                    HookErrorStore.w(SOURCE, "Hook $name failed: ${e.message}", e)
                }
            }
        }
        HookErrorStore.d(SOURCE, "ConnectivityServiceInitializer not found in known classloaders")
    }

    private fun hookClassLoaderFallback() {
        if (classLoadUnhook != null) {
            return
        }
        try {
            classLoadUnhook = api.findAndHookMethod(
                ClassLoader::class.java,
                "loadClass",
                String::class.java,
                Boolean::class.javaPrimitiveType,
                object : SafeMethodHook(SOURCE) {
                    override fun afterHook(param: MethodHookParam) {
                        val name = param.args[0] as? String ?: return
                        if (hooked.get()) {
                            classLoadUnhook?.unhook()
                            classLoadUnhook = null
                            return
                        }
                        when {
                            name == "com.android.server.ConnectivityService" ||
                                name.endsWith(".com.android.server.ConnectivityService") -> {
                                val cls = param.result as? Class<*> ?: return
                                HookErrorStore.i(
                                    SOURCE,
                                    "ConnectivityService loaded via ${param.thisObject?.javaClass?.name ?: "null"}: $name",
                                )
                                installHooks(cls, "loadClass")
                                classLoadUnhook?.unhook()
                                classLoadUnhook = null
                            }
                            name == "com.android.server.ConnectivityServiceInitializer" ||
                                name == "com.android.server.ConnectivityServiceInitializerB" -> {
                                if (sdkInt < 31) return
                                if (initializerHooked.get()) return
                                val cls = param.result as? Class<*> ?: return
                                HookErrorStore.i(
                                    SOURCE,
                                    "ConnectivityServiceInitializer loaded via ${param.thisObject?.javaClass?.name ?: "null"}",
                                )
                                hookConnectivityServiceInitializerClass(cls)
                            }
                        }
                    }
                },
            )
            HookErrorStore.i(SOURCE, "Hooked ClassLoader.loadClass for ConnectivityService")
        } catch (e: Throwable) {
            HookErrorStore.w(SOURCE, "Hook ClassLoader.loadClass failed: ${e.message}", e)
        }
    }

    private fun tryHookFromServiceManager() {
        if (hooked.get()) return
        val binder = try {
            checkServiceMethod.invoke(null, Context.CONNECTIVITY_SERVICE) as? IBinder
        } catch (_: Throwable) {
            null
        }
        if (binder != null) {
            HookErrorStore.i(
                SOURCE,
                "ConnectivityService binder from ServiceManager: ${binder.javaClass.name}",
            )
            installHooks(binder.javaClass, "ServiceManager.checkService")
            return
        }
        hookServiceManagerAddService()
    }

    private fun hookServiceManagerAddService() {
        if (!serviceManagerHooked.compareAndSet(false, true)) {
            return
        }
        try {
            val serviceManager = Class.forName("android.os.ServiceManager")
            api.findAndHookMethod(
                serviceManager,
                "addService",
                String::class.java,
                IBinder::class.java,
                Boolean::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                object : SafeMethodHook(SOURCE) {
                    override fun afterHook(param: MethodHookParam) {
                        if (hooked.get()) return
                        val name = param.args[0] as? String ?: return
                        if (name != Context.CONNECTIVITY_SERVICE) return
                        val binder = param.args[1] as? IBinder ?: return
                        HookErrorStore.i(
                            SOURCE,
                            "ConnectivityService registered: ${binder.javaClass.name}",
                        )
                        installHooks(binder.javaClass, "ServiceManager.addService")
                    }
                },
            )
            HookErrorStore.i(SOURCE, "Hooked ServiceManager.addService for ConnectivityService")
        } catch (e: Throwable) {
            HookErrorStore.w(SOURCE, "Hook ServiceManager.addService failed: ${e.message}", e)
        }
    }

    private fun hookOnTransactFallback() {
        if (onTransactUnhook != null) return
        try {
            val stub = api.findClass("android.net.IConnectivityManager\$Stub", classLoader)
            onTransactUnhook = api.findAndHookMethod(
                stub,
                "onTransact",
                Int::class.javaPrimitiveType,
                Parcel::class.java,
                Parcel::class.java,
                Int::class.javaPrimitiveType,
                object : SafeMethodHook(SOURCE) {
                    override fun beforeHook(param: MethodHookParam) {
                        if (hooked.get()) {
                            onTransactUnhook?.unhook()
                            onTransactUnhook = null
                            return
                        }
                        val serviceClass = param.thisObject?.javaClass ?: return
                        HookErrorStore.i(
                            SOURCE,
                            "ConnectivityService discovered via onTransact: ${serviceClass.name}",
                        )
                        installHooks(serviceClass, "onTransact")
                        onTransactUnhook?.unhook()
                        onTransactUnhook = null
                    }
                },
            )
            HookErrorStore.i(SOURCE, "Hooked IConnectivityManager.Stub.onTransact for discovery")
        } catch (e: Throwable) {
            HookErrorStore.w(SOURCE, "Hook onTransact fallback failed: ${e.message}", e)
        }
    }

    private fun hookConnectivityServiceInitializerClass(cls: Class<*>) {
        if (sdkInt < 31) return
        if (initializerHooked.get()) return
        try {
            api.findAndHookConstructor(
                cls,
                Context::class.java,
                object : SafeMethodHook(SOURCE) {
                    override fun afterHook(param: MethodHookParam) {
                        if (hooked.get()) return
                        val instance = param.thisObject ?: return
                        val connectivity = findConnectivityServiceInstance(instance) ?: return
                        installHooks(connectivity.javaClass, "initializer_ctor")
                    }
                },
            )
            api.findAndHookMethod(
                cls,
                "onStart",
                object : SafeMethodHook(SOURCE) {
                    override fun afterHook(param: MethodHookParam) {
                        if (hooked.get()) return
                        val instance = param.thisObject ?: return
                        val connectivity = findConnectivityServiceInstance(instance) ?: return
                        installHooks(connectivity.javaClass, "initializer")
                    }
                },
            )
            initializerHooked.set(true)
            HookErrorStore.i(SOURCE, "Hooked ${cls.name} (ctor/onStart) via loadClass")
        } catch (e: Throwable) {
            HookErrorStore.w(SOURCE, "Hook ${cls.name} via loadClass failed: ${e.message}", e)
        }
    }

    private fun findConnectivityServiceInstance(instance: Any): Any? {
        try {
            val direct = api.getObjectField(instance, "mConnectivity")
            if (direct != null) {
                return direct
            }
        } catch (_: Throwable) {
        }
        return try {
            val fields = instance.javaClass.declaredFields
            for (field in fields) {
                if (field.type.name.endsWith(".ConnectivityService")) {
                    field.isAccessible = true
                    val value = field.get(instance)
                    if (value != null) {
                        return value
                    }
                }
            }
            null
        } catch (_: Throwable) {
            null
        }
    }

    // endregion

    // region Helper Methods

    fun shouldHide(connectivityService: Any?, uid: Int): Boolean {
        if (connectivityService == null) {
            logSkipOnce(uid, "no_service", "Skip hide: uid=$uid connectivity service unavailable")
            return false
        }
        if (!PrivilegeSettingsStore.isEnabled()) {
            logSkipOnce(uid, "hide_disabled", "Skip hide: uid=$uid hide settings disabled")
            return false
        }
        if (!PrivilegeSettingsStore.isUidSelected(uid)) {
            logSkipOnce(uid, "hide_not_selected", "Skip hide: uid=$uid not in hide list")
            return false
        }
        if (VpnAppStore.isVpnUidExcludeSelf(uid)) {
            logSkipOnce(uid, "uid_vpn_app", "Skip hide: uid=$uid vpn app")
            return false
        }
        val hasVpn = hasVpnForUid(connectivityService, uid)
        if (!hasVpn) {
            logSkipOnce(uid, "uid_no_vpn", "Skip hide: uid=$uid noVpnForUid")
        }
        return hasVpn
    }

    fun hasVpnForUid(connectivityService: Any, uid: Int): Boolean {
        if (sdkInt >= 31) {
            val vpnForUidMethod = getVpnForUidMethod
            if (vpnForUidMethod != null) {
                return vpnForUidMethod.invoke(connectivityService, uid) != null
            }
        }
        @Suppress("UNCHECKED_CAST")
        val networks = getVpnUnderlyingNetworksMethod.invoke(connectivityService, uid) as? Array<Network>
        return networks != null && networks.isNotEmpty()
    }

    fun isVpnNetwork(connectivityService: Any?, network: Network): Boolean {
        if (connectivityService == null) return false
        val nai = getNetworkAgentInfoForNetworkMethod.invoke(connectivityService, network) ?: return false
        return isVpnNai(nai)
    }

    fun isVpnNai(nai: Any): Boolean = isVPNMethod.invoke(nai) as Boolean

    fun getVpnInterfaceNames(connectivityService: Any?, uid: Int): Set<String> {
        if (connectivityService == null) return emptySet()
        val vpnForUidMethod = getVpnForUidMethod
        val vpnNais = if (vpnForUidMethod != null) {
            listOfNotNull(vpnForUidMethod.invoke(connectivityService, uid))
        } else {
            getVpnNais(connectivityService)
        }
        val names = HashSet<String>()
        for (nai in vpnNais) {
            val lp = api.getObjectField(nai, "linkProperties") as LinkProperties? ?: continue
            val iface = lp.interfaceName
            if (!iface.isNullOrEmpty()) {
                names.add(iface)
            }
        }
        return names
    }

    private fun getVpnNais(connectivityService: Any): List<Any> {
        val field = networkForNetIdField ?: return emptyList()
        val networkForNetId = field.get(connectivityService) as? SparseArray<*> ?: return emptyList()
        val nais = synchronized(networkForNetId) {
            (0 until networkForNetId.size()).mapNotNull { networkForNetId.valueAt(it) }
        }
        return nais.filter { isVpnNai(it) }
    }

    fun getUnderlyingNetwork(connectivityService: Any?, uid: Int): Network? {
        if (connectivityService == null) return null
        val nai = getUnderlyingNai(connectivityService, uid) ?: return null
        val method = networkMethod
        return if (method != null) {
            method.invoke(nai) as Network?
        } else {
            api.getObjectField(nai, "network") as? Network
        }
    }

    fun getUnderlyingLinkProperties(connectivityService: Any?, uid: Int): LinkProperties? {
        if (connectivityService == null) return null
        val nai = getUnderlyingNai(connectivityService, uid) ?: return null
        val lp = api.getObjectField(nai, "linkProperties") as LinkProperties? ?: return null
        return VpnSanitizer.cloneLinkProperties(lp)
    }

    fun getUnderlyingNetworkInfo(connectivityService: Any?, uid: Int): NetworkInfo? {
        if (connectivityService == null) return null
        val nai = getUnderlyingNai(connectivityService, uid) ?: return null
        val method = getFilteredNetworkInfoMethod
        if (method != null) {
            return method.invoke(connectivityService, nai, uid, false) as NetworkInfo?
        }
        return api.getObjectField(nai, "networkInfo") as? NetworkInfo
    }

    fun getUnderlyingNai(connectivityService: Any?, uid: Int): Any? {
        if (connectivityService == null) return null
        @Suppress("UNCHECKED_CAST")
        val networks = getVpnUnderlyingNetworksMethod.invoke(connectivityService, uid) as? Array<Network>
        if (networks != null && networks.isNotEmpty()) {
            return getNetworkAgentInfoForNetworkMethod.invoke(connectivityService, networks[0])
        }
        val defaultNai = getDefaultNetworkMethod.invoke(connectivityService)
        if (defaultNai != null && !isVpnNai(defaultNai)) {
            return defaultNai
        }
        return null
    }

    private fun findDeclaredMethod(target: Class<*>, name: String, vararg parameterTypes: Class<*>): Method? {
        var current: Class<*>? = target
        while (current != null) {
            try {
                return current.getDeclaredMethod(name, *parameterTypes).apply { isAccessible = true }
            } catch (_: NoSuchMethodException) {
                current = current.superclass
            }
        }
        return null
    }

    private fun requireDeclaredMethod(target: Class<*>, name: String, vararg parameterTypes: Class<*>): Method = findDeclaredMethod(target, name, *parameterTypes)
        ?: throw NoSuchMethodException("${target.name}#$name")

    /**
     * Resolves a class from the Connectivity module, handling APEX package rewriting.
     *
     * When the Connectivity module runs as an APEX (Android 12+), all classes get prefixed
     * with "android.net.connectivity.". This method derives the correct prefix from
     * the already-loaded ConnectivityService class.
     *
     * @param simpleClassName Simple class name (e.g., "ProxyTracker")
     * @param subPackage Sub-package under com.android.server (e.g., "connectivity"), or null
     */
    fun resolveConnectivityModuleClass(simpleClassName: String, subPackage: String? = null): Class<*> {
        val base = cls.name
        val serverPackage = if (base.endsWith(".ConnectivityService")) {
            base.removeSuffix(".ConnectivityService")
        } else {
            base.substringBeforeLast(".ConnectivityService", base)
        }

        val fullClassName = if (subPackage != null) {
            "$serverPackage.$subPackage.$simpleClassName"
        } else {
            "$serverPackage.$simpleClassName"
        }

        return api.findClass(fullClassName, connectivityClassLoader)
    }

    fun resolveNriAndNaiClasses(): Pair<Class<*>, Class<*>> {
        val nriClass = api.findClass(
            cls.name + '$' + "NetworkRequestInfo",
            connectivityClassLoader,
        )
        val naiClass = resolveConnectivityModuleClass("NetworkAgentInfo", "connectivity")
        return Pair(nriClass, naiClass)
    }

    fun getAsUid(nri: Any): Int {
        val fieldName = if (sdkInt >= 31) "mAsUid" else "mUid"
        return api.getIntField(nri, fieldName)
    }

    fun logSkipOnce(uid: Int, reason: String, message: String) {
        val key = "$uid:$reason"
        if (skipLogKeys.putIfAbsent(key, true) == null) {
            HookErrorStore.d(SOURCE, message)
        }
    }

    // endregion
}

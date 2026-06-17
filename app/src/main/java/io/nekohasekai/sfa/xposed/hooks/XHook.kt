package io.nekohasekai.sfa.xposed.hooks

interface XHook {
    fun injectHook()

    fun isInstalled(): Boolean = true
}

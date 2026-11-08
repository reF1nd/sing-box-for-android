package io.nekohasekai.sfa.utils

import android.content.Context
import android.os.RemoteException
import android.util.Log
import io.nekohasekai.sfa.bg.PackageEntry
import io.nekohasekai.sfa.bg.ParceledListSlice
import io.nekohasekai.sfa.bg.RootClient
import io.nekohasekai.sfa.database.Settings
import io.nekohasekai.sfa.utils.ConnectivityBinderUtils.TransactResult
import io.nekohasekai.sfa.xposed.HookModuleVersion
import io.nekohasekai.sfa.xposed.HookStatusKeys

object PrivilegeSettingsClient {
    private const val TAG = "PrivilegeSettingsClient"

    @Volatile
    private var appContext: Context? = null

    data class ExportResult(val outputPath: String?, val error: String?)

    fun register(context: Context) {
        appContext = context.applicationContext
        sync()
    }

    fun sync(): Throwable? {
        val context = appContext ?: return null
        if (isVersionMismatch()) return null
        val binder = ConnectivityBinderUtils.getBinder(context) ?: return null
        val result = ConnectivityBinderUtils.transact(
            binder = binder,
            code = HookStatusKeys.TRANSACTION_UPDATE_PRIVILEGE_SETTINGS,
            writeData = { data ->
                data.writeInt(if (Settings.privilegeSettingsEnabled) 1 else 0)
                ParceledListSlice(Settings.privilegeSettingsList.map { PackageEntry(it) }).writeToParcel(data, 0)
                data.writeInt(if (Settings.privilegeSettingsInterfaceRenameEnabled) 1 else 0)
                data.writeString(Settings.privilegeSettingsInterfacePrefix)
            },
            readReply = {},
        )
        return when (result) {
            is TransactResult.Success -> null
            TransactResult.NotHandled -> {
                val error = RemoteException()
                Log.w(TAG, "Privilege settings sync failed: transaction not handled", error)
                error
            }
            is TransactResult.Failure -> {
                val label = if (result.error is RemoteException) "remote exception" else "bad reply"
                Log.w(TAG, "Privilege settings sync failed: $label", result.error)
                result.error
            }
        }
    }

    suspend fun exportDebugInfo(outputPath: String): ExportResult = try {
        val service = RootClient.bindService()
        val path = service.exportDebugInfo(outputPath)
        ExportResult(path, null)
    } catch (e: Throwable) {
        Log.e(TAG, "Export debug info failed", e)
        ExportResult(null, e.message ?: "export failed")
    }

    private fun isVersionMismatch(): Boolean {
        val status = HookStatusClient.status.value ?: return false
        return status.version != HookModuleVersion.CURRENT
    }
}

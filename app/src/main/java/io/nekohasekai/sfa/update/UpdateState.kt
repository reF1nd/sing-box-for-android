package io.nekohasekai.sfa.update

import androidx.compose.runtime.mutableStateOf
import io.nekohasekai.sfa.BuildConfig
import io.nekohasekai.sfa.database.Settings
import java.io.File
import io.nekohasekai.libbox.compareSemver as libboxCompareSemver

object UpdateState {
    val hasUpdate = mutableStateOf(false)
    val updateInfo = mutableStateOf<UpdateInfo?>(null)
    val isChecking = mutableStateOf(false)

    val isDownloading = mutableStateOf(false)
    val downloadProgress = mutableStateOf<Float?>(null)
    val downloadError = mutableStateOf<String?>(null)

    val cachedApkFile = mutableStateOf<File?>(null)
    val cachedApkDownloadUrl = mutableStateOf<String?>(null)

    sealed class InstallStatus {
        data object Idle : InstallStatus()
        data object Installing : InstallStatus()
        data object Success : InstallStatus()
        data class Failed(val error: String) : InstallStatus()
    }

    val installStatus = mutableStateOf<InstallStatus>(InstallStatus.Idle)

    fun setUpdate(info: UpdateInfo?) {
        updateInfo.value = info
        hasUpdate.value = info != null
        val cachedUrl = cachedApkDownloadUrl.value ?: Settings.cachedApkDownloadUrl
        if (!shouldKeepCachedApk(cachedUrl, info)) {
            clearCachedApk()
        }
        saveToCache(info)
    }

    fun setInstallStatus(status: InstallStatus) {
        installStatus.value = status
    }

    fun clear() {
        hasUpdate.value = false
        updateInfo.value = null
        isDownloading.value = false
        downloadProgress.value = null
        downloadError.value = null
        installStatus.value = InstallStatus.Idle
        cachedApkFile.value = null
        cachedApkDownloadUrl.value = null
        clearCache()
    }

    fun resetDownload() {
        isDownloading.value = false
        downloadProgress.value = null
        downloadError.value = null
    }

    internal fun isNewerVersion(
        candidateVersionCode: Int,
        candidateVersionName: String,
        currentVersionCode: Int,
        currentVersionName: String,
        compareSemver: (String, String) -> Boolean = ::libboxCompareSemver,
    ): Boolean = if (candidateVersionCode != currentVersionCode) {
        candidateVersionCode > currentVersionCode
    } else if (candidateVersionName.isNotBlank() && currentVersionName.isNotBlank()) {
        compareSemver(candidateVersionName, currentVersionName)
    } else {
        false
    }

    internal fun shouldShowUpdateDialog(
        info: UpdateInfo,
        lastShownVersionCode: Int,
        lastShownVersionName: String,
        currentVersionCode: Int = BuildConfig.VERSION_CODE,
        currentVersionName: String = BuildConfig.VERSION_NAME,
        compareSemver: (String, String) -> Boolean = ::libboxCompareSemver,
    ): Boolean {
        if (lastShownVersionCode <= 0) {
            return true
        }
        if (lastShownVersionName.isBlank() &&
            info.versionCode == lastShownVersionCode &&
            info.versionName.isNotBlank() &&
            isNewerVersion(
                candidateVersionCode = info.versionCode,
                candidateVersionName = info.versionName,
                currentVersionCode = currentVersionCode,
                currentVersionName = currentVersionName,
                compareSemver = compareSemver,
            )
        ) {
            return true
        }
        return isNewerVersion(
            candidateVersionCode = info.versionCode,
            candidateVersionName = info.versionName,
            currentVersionCode = lastShownVersionCode,
            currentVersionName = lastShownVersionName,
            compareSemver = compareSemver,
        )
    }

    internal fun shouldKeepCachedApk(cachedDownloadUrl: String?, info: UpdateInfo?): Boolean = info != null &&
        !cachedDownloadUrl.isNullOrBlank() &&
        cachedDownloadUrl == info.downloadUrl

    internal fun resolveCachedApk(
        apkFile: File?,
        cachedDownloadUrl: String?,
        expectedDownloadUrl: String?,
    ): File? = if (
        apkFile != null &&
        !expectedDownloadUrl.isNullOrBlank() &&
        cachedDownloadUrl == expectedDownloadUrl &&
        apkFile.exists() &&
        apkFile.length() > 0L
    ) {
        apkFile
    } else {
        null
    }

    fun cachedApkFor(downloadUrl: String): File? = resolveCachedApk(
        apkFile = cachedApkFile.value,
        cachedDownloadUrl = cachedApkDownloadUrl.value,
        expectedDownloadUrl = downloadUrl,
    )

    fun loadFromCache() {
        val json = Settings.cachedUpdateInfo
        if (json.isBlank()) return

        val info = UpdateInfo.fromJson(json) ?: return
        if (!isNewerVersion(
                candidateVersionCode = info.versionCode,
                candidateVersionName = info.versionName,
                currentVersionCode = BuildConfig.VERSION_CODE,
                currentVersionName = BuildConfig.VERSION_NAME,
            )
        ) {
            clearCache()
            return
        }

        updateInfo.value = info
        hasUpdate.value = true

        val apkPath = Settings.cachedApkPath
        val apkUrl = Settings.cachedApkDownloadUrl
        if (apkPath.isNotBlank()) {
            val validApk = resolveCachedApk(
                apkFile = File(apkPath),
                cachedDownloadUrl = apkUrl,
                expectedDownloadUrl = info.downloadUrl,
            )
            if (validApk != null) {
                cachedApkFile.value = validApk
                cachedApkDownloadUrl.value = apkUrl
            } else {
                clearCachedApk()
            }
        } else if (apkUrl.isNotBlank()) {
            clearCachedApk()
        }
    }

    private fun saveToCache(info: UpdateInfo?) {
        Settings.cachedUpdateInfo = info?.toJson() ?: ""
    }

    fun saveApkPath(file: File, downloadUrl: String) {
        Settings.cachedApkPath = file.absolutePath
        Settings.cachedApkDownloadUrl = downloadUrl
        cachedApkFile.value = file
        cachedApkDownloadUrl.value = downloadUrl
    }

    private fun clearCachedApk() {
        cachedApkFile.value = null
        cachedApkDownloadUrl.value = null
        Settings.cachedApkPath = ""
        Settings.cachedApkDownloadUrl = ""
    }

    private fun clearCache() {
        Settings.cachedUpdateInfo = ""
        clearCachedApk()
        Settings.lastShownUpdateVersion = 0
        Settings.lastShownUpdateVersionName = ""
    }
}

package io.nekohasekai.sfa.vendor

import io.nekohasekai.libbox.HTTPResponseWriteToProgressHandler
import io.nekohasekai.libbox.Libbox
import io.nekohasekai.sfa.Application
import io.nekohasekai.sfa.update.UpdateState
import io.nekohasekai.sfa.utils.HTTPClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.File
import java.util.concurrent.atomic.AtomicReference

class ApkDownloader : Closeable {
    companion object {
        private val downloadMutex = Mutex()
        private val activeFilesLock = Any()
        private val activeInstallCounts = mutableMapOf<String, Int>()

        private fun retainFile(file: File) {
            val key = file.absolutePath
            synchronized(activeFilesLock) {
                activeInstallCounts[key] = (activeInstallCounts[key] ?: 0) + 1
            }
        }

        internal fun isFileInUse(file: File): Boolean = synchronized(activeFilesLock) {
            (activeInstallCounts[file.absolutePath] ?: 0) > 0
        }

        internal fun releaseAfterInstall(file: File) {
            val key = file.absolutePath
            val shouldDelete = synchronized(activeFilesLock) {
                val remaining = (activeInstallCounts[key] ?: 0) - 1
                if (remaining <= 0) {
                    activeInstallCounts.remove(key)
                    UpdateState.cachedApkFile.value?.absolutePath != key
                } else {
                    activeInstallCounts[key] = remaining
                    false
                }
            }
            if (shouldDelete) {
                runCatching { file.delete() }
            }
        }

        internal suspend fun <T> withRetainedApkForInstall(
            acquireAndRetain: suspend (AtomicReference<File?>) -> File,
            block: suspend (File) -> T,
        ): T {
            val retainedFile = AtomicReference<File?>(null)
            return try {
                val apkFile = withContext(Dispatchers.IO) {
                    acquireAndRetain(retainedFile)
                }
                block(apkFile)
            } finally {
                retainedFile.getAndSet(null)?.let(::releaseAfterInstall)
            }
        }

        internal fun retainForTest(file: File, holder: AtomicReference<File?>) {
            retainFile(file)
            holder.set(file)
        }

        suspend fun <T> withApkForInstall(
            url: String,
            expectedSize: Long = 0L,
            block: suspend (File) -> T,
        ): T = withRetainedApkForInstall(
            acquireAndRetain = { retainedFile ->
                downloadMutex.withLock {
                    val cached = UpdateState.cachedApkFor(url)
                    if (cached != null && (expectedSize <= 0L || cached.length() == expectedSize)) {
                        retainFile(cached)
                        retainedFile.set(cached)
                        return@withLock cached
                    }
                    ApkDownloader().use { downloader ->
                        downloader.downloadLocked(url, expectedSize, retainedFile)
                    }
                }
            },
            block = block,
        )
    }

    private val client = Libbox.newHTTPClient().apply {
        modernTLS()
        keepAlive()
    }

    suspend fun download(url: String, expectedSize: Long = 0L): File = withContext(Dispatchers.IO) {
        downloadMutex.withLock {
            val cached = UpdateState.cachedApkFor(url)
            if (cached != null && (expectedSize <= 0L || cached.length() == expectedSize)) {
                return@withLock cached
            }
            downloadLocked(url, expectedSize, retainedFile = null)
        }
    }

    private fun downloadLocked(
        url: String,
        expectedSize: Long,
        retainedFile: AtomicReference<File?>?,
    ): File {
        val cacheDir = File(Application.application.cacheDir, "updates")
        cacheDir.mkdirs()
        val tempFile = File.createTempFile("update-", ".apk.part", cacheDir)
        return try {
            val request = client.newRequest()
            request.setUserAgent(HTTPClient.userAgent)
            request.setURL(url)

            val response = request.execute()
            response.writeToWithProgress(
                tempFile.absolutePath,
                object : HTTPResponseWriteToProgressHandler {
                    override fun update(progress: Long, total: Long) {
                        UpdateState.downloadProgress.value =
                            if (total > 0) progress.toFloat() / total.toFloat() else null
                    }
                },
            )

            val downloadedSize = tempFile.length()
            if (!tempFile.exists() || downloadedSize == 0L) {
                throw Exception("Download failed: empty file")
            }
            if (expectedSize > 0L && downloadedSize != expectedSize) {
                throw Exception("Download failed: expected $expectedSize bytes, got $downloadedSize")
            }

            val publishedFile = File(cacheDir, "update-${System.nanoTime()}.apk")
            if (!tempFile.renameTo(publishedFile)) {
                throw Exception("Download failed: unable to publish APK")
            }

            if (retainedFile != null) {
                retainFile(publishedFile)
                retainedFile.set(publishedFile)
            }
            UpdateState.saveApkPath(publishedFile, url)
            cacheDir.listFiles()?.forEach { candidate ->
                if (
                    candidate != publishedFile &&
                    (candidate.name == "update.apk" || candidate.name.startsWith("update-")) &&
                    !isFileInUse(candidate)
                ) {
                    candidate.delete()
                }
            }
            publishedFile
        } catch (e: Throwable) {
            tempFile.delete()
            throw e
        }
    }

    override fun close() {
        client.close()
    }
}

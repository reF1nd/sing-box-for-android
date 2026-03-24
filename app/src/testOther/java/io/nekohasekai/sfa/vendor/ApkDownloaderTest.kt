package io.nekohasekai.sfa.vendor

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ApkDownloaderTest {
    @Test
    fun cancellationAfterRetainReleasesInstallRefCount() = runBlocking {
        val tempFile = File.createTempFile("apk-cancel-test-", ".apk")
        tempFile.writeText("apk")
        var blockEntered = false
        try {
            coroutineScope {
                val job = launch {
                    ApkDownloader.withRetainedApkForInstall(
                        acquireAndRetain = { holder ->
                            ApkDownloader.retainForTest(tempFile, holder)
                            assertTrue(ApkDownloader.isFileInUse(tempFile))
                            coroutineContext.cancel()
                            tempFile
                        },
                        block = {
                            blockEntered = true
                        },
                    )
                }
                job.join()
                assertTrue(job.isCancelled)
            }
            assertFalse("install block must not run after cancellation", blockEntered)
            assertFalse("refcount must be released even when cancelled before block", ApkDownloader.isFileInUse(tempFile))
            assertFalse("superseded uncached apk must be deleted on final release", tempFile.exists())
        } finally {
            tempFile.delete()
        }
    }

    @Test
    fun refCountHeldDuringInstallBlockAndReleasedAfterward() = runBlocking {
        val tempFile = File.createTempFile("apk-normal-test-", ".apk")
        tempFile.writeText("apk")
        var observedInUse = false
        try {
            ApkDownloader.withRetainedApkForInstall(
                acquireAndRetain = { holder ->
                    ApkDownloader.retainForTest(tempFile, holder)
                    tempFile
                },
                block = { file ->
                    observedInUse = ApkDownloader.isFileInUse(file)
                },
            )
            assertTrue(observedInUse)
            assertFalse(ApkDownloader.isFileInUse(tempFile))
            assertFalse(tempFile.exists())
        } finally {
            tempFile.delete()
        }
    }

    @Test
    fun cancellationInsideInstallBlockStillReleasesRefCount() = runBlocking {
        val tempFile = File.createTempFile("apk-block-cancel-", ".apk")
        tempFile.writeText("apk")
        var caughtCancellation = false
        try {
            try {
                ApkDownloader.withRetainedApkForInstall(
                    acquireAndRetain = { holder ->
                        ApkDownloader.retainForTest(tempFile, holder)
                        tempFile
                    },
                    block = {
                        throw CancellationException("simulated install cancel")
                    },
                )
            } catch (_: CancellationException) {
                caughtCancellation = true
            }
            assertTrue(caughtCancellation)
            assertFalse(ApkDownloader.isFileInUse(tempFile))
            assertFalse(tempFile.exists())
        } finally {
            tempFile.delete()
        }
    }
}

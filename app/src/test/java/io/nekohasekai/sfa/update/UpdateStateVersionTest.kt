package io.nekohasekai.sfa.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class UpdateStateVersionTest {
    private val compareForkSemver: (String, String) -> Boolean = { left, right ->
        val leftRev = left.substringAfter("-reF1nd.", "0").toIntOrNull() ?: 0
        val rightRev = right.substringAfter("-reF1nd.", "0").toIntOrNull() ?: 0
        leftRev > rightRev
    }

    @Test
    fun isNewerVersionPreservesSameCodeHigherForkRevision() {
        assertTrue(
            UpdateState.isNewerVersion(
                candidateVersionCode = 3012,
                candidateVersionName = "1.15.0-alpha.16-reF1nd.1",
                currentVersionCode = 3012,
                currentVersionName = "1.15.0-alpha.16-reF1nd",
                compareSemver = compareForkSemver,
            ),
        )
        assertFalse(
            UpdateState.isNewerVersion(
                candidateVersionCode = 3012,
                candidateVersionName = "1.15.0-alpha.16-reF1nd.1",
                currentVersionCode = 3012,
                currentVersionName = "1.15.0-alpha.16-reF1nd.1",
                compareSemver = compareForkSemver,
            ),
        )
    }

    @Test
    fun shouldShowUpdateDialogTracksVersionCodeAndName() {
        val baseRelease = UpdateInfo(
            versionCode = 3012,
            versionName = "1.15.0-alpha.16-reF1nd",
            downloadUrl = "https://example.invalid/base.apk",
            releaseUrl = "https://example.invalid/release",
            releaseNotes = null,
            isPrerelease = true,
            fileSize = 0L,
        )
        val revisionRelease = baseRelease.copy(versionName = "1.15.0-alpha.16-reF1nd.1")

        assertTrue(
            UpdateState.shouldShowUpdateDialog(
                info = baseRelease,
                lastShownVersionCode = 0,
                lastShownVersionName = "",
                currentVersionCode = 3011,
                currentVersionName = "1.15.0-alpha.15-reF1nd",
                compareSemver = compareForkSemver,
            ),
        )
        assertFalse(
            UpdateState.shouldShowUpdateDialog(
                info = baseRelease,
                lastShownVersionCode = 3012,
                lastShownVersionName = "1.15.0-alpha.16-reF1nd",
                currentVersionCode = 3011,
                currentVersionName = "1.15.0-alpha.15-reF1nd",
                compareSemver = compareForkSemver,
            ),
        )
        assertTrue(
            UpdateState.shouldShowUpdateDialog(
                info = revisionRelease,
                lastShownVersionCode = 3012,
                lastShownVersionName = "1.15.0-alpha.16-reF1nd",
                currentVersionCode = 3012,
                currentVersionName = "1.15.0-alpha.16-reF1nd",
                compareSemver = compareForkSemver,
            ),
        )
        // Legacy persisted dismissal (versionCode only, blank versionName):
        // suppresses same-or-older release relative to installed version, but prompts once
        // for a confirmed newer same-code revision so dismissal can record versionName.
        assertFalse(
            UpdateState.shouldShowUpdateDialog(
                info = baseRelease,
                lastShownVersionCode = 3012,
                lastShownVersionName = "",
                currentVersionCode = 3012,
                currentVersionName = "1.15.0-alpha.16-reF1nd",
                compareSemver = compareForkSemver,
            ),
        )
        assertTrue(
            UpdateState.shouldShowUpdateDialog(
                info = revisionRelease,
                lastShownVersionCode = 3012,
                lastShownVersionName = "",
                currentVersionCode = 3012,
                currentVersionName = "1.15.0-alpha.16-reF1nd",
                compareSemver = compareForkSemver,
            ),
        )
        assertTrue(
            UpdateState.shouldShowUpdateDialog(
                info = baseRelease,
                lastShownVersionCode = 3011,
                lastShownVersionName = "",
                currentVersionCode = 3011,
                currentVersionName = "1.15.0-alpha.15-reF1nd",
                compareSemver = compareForkSemver,
            ),
        )
    }

    @Test
    fun cachedApkIsInvalidatedWhenCandidateSwitchesToNewRevision() {
        val rev1 = UpdateInfo(
            versionCode = 2060,
            versionName = "1.14.7-reF1nd.1",
            downloadUrl = "https://example.invalid/SFA-1.14.7-reF1nd.1-arm64-v8a.apk",
            releaseUrl = "https://example.invalid/release/1",
            releaseNotes = null,
            isPrerelease = false,
            fileSize = 1024L,
        )
        val rev2 = rev1.copy(
            versionName = "1.14.7-reF1nd.2",
            downloadUrl = "https://example.invalid/SFA-1.14.7-reF1nd.2-arm64-v8a.apk",
            releaseUrl = "https://example.invalid/release/2",
        )
        val tempApk = File.createTempFile("sfa-update-test-", ".apk")
        try {
            tempApk.writeBytes(byteArrayOf(1, 2, 3, 4))

            assertTrue(UpdateState.shouldKeepCachedApk(rev1.downloadUrl, rev1))
            assertEquals(
                tempApk,
                UpdateState.resolveCachedApk(tempApk, rev1.downloadUrl, rev1.downloadUrl),
            )

            // Candidate moves from .1 to .2 with the same versionCode: old .1 APK must not be reused.
            assertFalse(UpdateState.shouldKeepCachedApk(rev1.downloadUrl, rev2))
            assertNull(UpdateState.resolveCachedApk(tempApk, rev1.downloadUrl, rev2.downloadUrl))

            // Legacy unbound cache or cleared update must not reuse the cached APK.
            assertFalse(UpdateState.shouldKeepCachedApk("", rev1))
            assertFalse(UpdateState.shouldKeepCachedApk(rev1.downloadUrl, null))
            assertNull(UpdateState.resolveCachedApk(tempApk, "", rev1.downloadUrl))
            assertNull(UpdateState.resolveCachedApk(tempApk, null, rev1.downloadUrl))
        } finally {
            tempApk.delete()
        }
    }
}

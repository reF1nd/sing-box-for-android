package io.nekohasekai.sfa.vendor

import io.nekohasekai.sfa.update.UpdateTrack
import io.nekohasekai.sfa.vendor.GitHubUpdateChecker.GitHubAsset
import io.nekohasekai.sfa.vendor.GitHubUpdateChecker.GitHubRelease
import io.nekohasekai.sfa.vendor.GitHubUpdateChecker.VersionMetadata
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class GitHubUpdateCheckerTest {
    // Ordering of actual published versions; the native semver implementation is
    // injected so these tests exercise update policy without loading Android JNI.
    private val versions = listOf(
        "1.14.0-reF1nd",
        "1.14.0-reF1nd.1",
        "1.14.2-reF1nd",
        "1.15.0-alpha.6-reF1nd",
        "1.15.0-alpha.8-reF1nd",
    )
    private val compareSemver: (String, String) -> Boolean = { left, right ->
        require(left in versions && right in versions)
        versions.indexOf(left) > versions.indexOf(right)
    }
    private val defaultSdk = 34
    private val defaultAbis = listOf("arm64-v8a")

    private fun releaseAssets(version: String) = listOf(
        GitHubAsset("SFA-$version-arm64-v8a.apk", "https://example.invalid/SFA-$version-arm64-v8a.apk"),
    )

    private val stable = GitHubRelease(tagName = "v1.14.2-reF1nd", assets = releaseAssets("1.14.2-reF1nd"))
    private val testing = GitHubRelease(
        tagName = "v1.15.0-alpha.8-reF1nd",
        prerelease = true,
        assets = releaseAssets("1.15.0-alpha.8-reF1nd"),
    )
    private val olderTesting = GitHubRelease(
        tagName = "v1.15.0-alpha.6-reF1nd",
        prerelease = true,
        assets = releaseAssets("1.15.0-alpha.6-reF1nd"),
    )

    @Test
    fun betaChoosesHighestVersionInsteadOfMostRecentlyPublished() {
        val downloads = mutableListOf<String>()
        val selected = GitHubUpdateChecker.selectRelease(
            listOf(stable, testing, olderTesting),
            UpdateTrack.BETA,
            compareSemver,
            sdkInt = defaultSdk,
            supportedAbis = defaultAbis,
        ) {
            downloads += it.tagName
            VersionMetadata(3005, it.version)
        }
        assertEquals(testing, selected?.release)
        assertEquals(listOf(testing.tagName), downloads)
    }

    @Test
    fun stableFallbackExcludesPrereleasesAndDrafts() {
        val selected = GitHubUpdateChecker.selectRelease(
            listOf(testing, olderTesting.copy(prerelease = false, draft = true), stable),
            UpdateTrack.STABLE,
            compareSemver,
            sdkInt = defaultSdk,
            supportedAbis = defaultAbis,
        ) { VersionMetadata(2056, it.version) }
        assertEquals(stable, selected?.release)
    }

    @Test
    fun betaAlsoAcceptsStableReleases() {
        val selected = GitHubUpdateChecker.selectRelease(
            listOf(stable),
            UpdateTrack.BETA,
            compareSemver,
            sdkInt = defaultSdk,
            supportedAbis = defaultAbis,
        ) {
            VersionMetadata(2056, it.version)
        }
        assertEquals(stable, selected?.release)
    }

    @Test
    fun missingOrInvalidMetadataFallsBackToNextCandidate() {
        val downloads = mutableListOf<String>()
        val selected = GitHubUpdateChecker.selectRelease(
            listOf(stable, testing, olderTesting),
            UpdateTrack.BETA,
            compareSemver,
            sdkInt = defaultSdk,
            supportedAbis = defaultAbis,
        ) {
            downloads += it.tagName
            when (it) {
                testing -> null
                olderTesting -> VersionMetadata()
                else -> VersionMetadata(2056, it.version)
            }
        }
        assertEquals(stable, selected?.release)
        assertEquals(listOf(testing.tagName, olderTesting.tagName, stable.tagName), downloads)
    }

    @Test
    fun incompatibleAbiReleaseFallsBackToNextUsableRelease() {
        val downloads = mutableListOf<String>()
        val x86OnlyTesting = testing.copy(
            assets = listOf(GitHubAsset("SFA-1.15.0-alpha.8-reF1nd-x86_64.apk", "https://example.invalid/x86_64.apk")),
        )
        val selected = GitHubUpdateChecker.selectRelease(
            listOf(x86OnlyTesting, olderTesting, stable),
            UpdateTrack.BETA,
            compareSemver,
            sdkInt = defaultSdk,
            supportedAbis = listOf("arm64-v8a"),
        ) {
            downloads += it.tagName
            VersionMetadata(3004, it.version)
        }
        assertEquals(olderTesting, selected?.release)
        assertEquals(listOf(olderTesting.tagName), downloads)
    }

    @Test
    fun nonSfaApkAssetsAreIgnored() {
        val assets = listOf(
            GitHubAsset("OtherClient-1.0.0-arm64-v8a.apk", "https://example.invalid/other.apk"),
            GitHubAsset("sing-box-helper-universal.apk", "https://example.invalid/helper.apk"),
            GitHubAsset("SFA-1.15.0-beta.2-reF1nd-arm64-v8a.apk", ""),
        )
        assertNull(GitHubUpdateChecker.selectApkAsset(assets, sdkInt = 34, supportedAbis = listOf("arm64-v8a")))
    }

    @Test
    fun noUsableMetadataReturnsNoCandidate() {
        assertNull(
            GitHubUpdateChecker.selectRelease(
                listOf(stable),
                UpdateTrack.STABLE,
                compareSemver,
                sdkInt = defaultSdk,
                supportedAbis = defaultAbis,
            ) { null },
        )
    }

    @Test(expected = IOException::class)
    fun networkFailurePropagatesForRetry() {
        GitHubUpdateChecker.selectRelease(
            listOf(testing, stable),
            UpdateTrack.BETA,
            compareSemver,
            sdkInt = defaultSdk,
            supportedAbis = defaultAbis,
        ) {
            throw IOException("network unavailable")
        }
    }

    @Test
    fun alreadyInstalledVersionDoesNotDownloadHistoricalMetadata() {
        var downloads = 0
        val selected = GitHubUpdateChecker.selectRelease(
            listOf(stable, testing, olderTesting),
            UpdateTrack.BETA,
            compareSemver,
            sdkInt = defaultSdk,
            supportedAbis = defaultAbis,
        ) {
            downloads++
            VersionMetadata(3005, it.version)
        }!!
        assertFalse(GitHubUpdateChecker.isNewerThanCurrent(selected.metadata, 3005, testing.version, compareSemver))
        assertEquals(1, downloads)
    }

    @Test
    fun higherCodeUpdatesEvenWithUnchangedOrLowerVersionName() {
        assertTrue(GitHubUpdateChecker.isNewerThanCurrent(VersionMetadata(3006, testing.version), 3005, testing.version, compareSemver))
        assertTrue(GitHubUpdateChecker.isNewerThanCurrent(VersionMetadata(3006, olderTesting.version), 3005, testing.version, compareSemver))
    }

    @Test
    fun lowerCodeCannotUpdateEvenWithHigherVersionName() {
        assertFalse(GitHubUpdateChecker.isNewerThanCurrent(VersionMetadata(3004, testing.version), 3005, olderTesting.version, compareSemver))
    }

    @Test
    fun equalCodeUsesMetadataVersionName() {
        assertTrue(GitHubUpdateChecker.isNewerThanCurrent(VersionMetadata(2054, "1.14.0-reF1nd.1"), 2054, "1.14.0-reF1nd", compareSemver))
        assertFalse(GitHubUpdateChecker.isNewerThanCurrent(VersionMetadata(2054, "1.14.0-reF1nd"), 2054, "1.14.0-reF1nd.1", compareSemver))
    }

    @Test
    fun selectApkAssetMatchesApiLevelAndDeviceAbi() {
        val assets = listOf(
            GitHubAsset("SFA-1.14.7-reF1nd-play-arm64-v8a.apk", "https://example.invalid/play-arm64.apk"),
            GitHubAsset("SFA-1.14.7-reF1nd-x86_64.apk", "https://example.invalid/x86_64.apk"),
            GitHubAsset("SFA-1.14.7-reF1nd-armeabi-v7a.apk", "https://example.invalid/armeabi-v7a.apk"),
            GitHubAsset("SFA-1.14.7-reF1nd-arm64-v8a.apk", "https://example.invalid/arm64-v8a.apk"),
            GitHubAsset("SFA-1.14.7-reF1nd-x86.apk", "https://example.invalid/x86.apk"),
            GitHubAsset("SFA-1.14.7-reF1nd-universal.apk", "https://example.invalid/universal.apk"),
            GitHubAsset("SFA-1.14.7-reF1nd-legacy-android-5-armeabi-v7a.apk", "https://example.invalid/legacy-armeabi-v7a.apk"),
            GitHubAsset("SFA-1.14.7-reF1nd-legacy-android-5-arm64-v8a.apk", "https://example.invalid/legacy-arm64-v8a.apk"),
            GitHubAsset("SFA-1.14.7-reF1nd-legacy-android-5-universal.apk", "https://example.invalid/legacy-universal.apk"),
        )

        // Android 7+ (API 24) prefers highest-priority device ABI over earlier assets.
        assertEquals(
            "SFA-1.14.7-reF1nd-arm64-v8a.apk",
            GitHubUpdateChecker.selectApkAsset(assets, sdkInt = 24, supportedAbis = listOf("arm64-v8a", "armeabi-v7a"))?.name,
        )
        // Android 6 (API 23) requires legacy-android-5 since regular APK has minSdk 24.
        assertEquals(
            "SFA-1.14.7-reF1nd-legacy-android-5-arm64-v8a.apk",
            GitHubUpdateChecker.selectApkAsset(assets, sdkInt = 23, supportedAbis = listOf("arm64-v8a", "armeabi-v7a"))?.name,
        )
        // Exact suffix prevents x86 matching x86_64.
        assertEquals(
            "SFA-1.14.7-reF1nd-x86.apk",
            GitHubUpdateChecker.selectApkAsset(assets, sdkInt = 34, supportedAbis = listOf("x86"))?.name,
        )
        // Unlisted ABI falls back to universal APK.
        assertEquals(
            "SFA-1.14.7-reF1nd-universal.apk",
            GitHubUpdateChecker.selectApkAsset(assets, sdkInt = 34, supportedAbis = listOf("riscv64"))?.name,
        )
        // Does not return a mismatched ABI APK when no universal APK is available.
        val splitOnly = assets.filterNot { it.name.endsWith("-universal.apk") }
        assertNull(
            GitHubUpdateChecker.selectApkAsset(splitOnly, sdkInt = 34, supportedAbis = listOf("riscv64")),
        )

        // buildUpdateInfo returns null instead of falling back to release.htmlUrl when no compatible APK exists.
        val incompatibleCandidate = GitHubUpdateChecker.ReleaseCandidate(
            release = GitHubRelease(
                tagName = "v1.14.7-reF1nd",
                htmlUrl = "https://github.com/reF1nd/sing-box-releases/releases/tag/v1.14.7-reF1nd",
                assets = splitOnly,
            ),
            metadata = VersionMetadata(2060, "1.14.7-reF1nd"),
        )
        assertNull(
            GitHubUpdateChecker.buildUpdateInfo(
                incompatibleCandidate,
                sdkInt = 34,
                supportedAbis = listOf("riscv64"),
            ),
        )
        val compatibleInfo = GitHubUpdateChecker.buildUpdateInfo(
            incompatibleCandidate,
            sdkInt = 34,
            supportedAbis = listOf("arm64-v8a"),
        )
        assertEquals("https://example.invalid/arm64-v8a.apk", compatibleInfo?.downloadUrl)
    }
}

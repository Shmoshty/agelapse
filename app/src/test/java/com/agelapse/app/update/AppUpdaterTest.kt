package com.agelapse.app.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.io.path.createTempDirectory

class AppUpdaterTest {

    @Test
    fun compareVersionsHandlesSemVerAndPrefixes() {
        assertTrue(AppUpdater.isNewerVersion("v2.0.2", "2.0.1"))
        assertTrue(AppUpdater.isNewerVersion("2.0.10", "2.0.2"))
        assertTrue(AppUpdater.isNewerVersion("2.1", "2.0.9"))
        assertTrue(AppUpdater.isNewerVersion("3.0.0", "2.9.9"))
        assertTrue(AppUpdater.isNewerVersion("2.0.2", "2.0.2-rc1"))

        assertFalse(AppUpdater.isNewerVersion("v2.0.1", "2.0.1"))
        assertFalse(AppUpdater.isNewerVersion("2.0.0", "2.0.1"))
        assertFalse(AppUpdater.isNewerVersion("2.0.1-beta1", "2.0.1"))
    }

    @Test
    fun shouldAutoCheckRespectsToggleAnd24HourInterval() {
        val now = 1_750_000_000_000L
        assertFalse(AppUpdater.shouldAutoCheck(false, 0L, now))
        assertTrue(AppUpdater.shouldAutoCheck(true, 0L, now))
        assertFalse(AppUpdater.shouldAutoCheck(true, now - 12L * 60 * 60 * 1000, now))
        assertTrue(AppUpdater.shouldAutoCheck(true, now - AppUpdater.AUTO_CHECK_INTERVAL_MS, now))
    }

    @Test
    fun selectReleaseAssetMatchesDeviceAbiAndRejectsUntrustedHosts() {
        val arm64 = ReleaseAsset(
            name = "agelapse-arm64.apk",
            downloadUrl = "https://github.com/Shmoshty/agelapse/releases/download/v2.0.2/agelapse-arm64.apk",
            sizeBytes = 43_000_000L
        )
        val universal = ReleaseAsset(
            name = "agelapse-universal.apk",
            downloadUrl = "https://github.com/Shmoshty/agelapse/releases/download/v2.0.2/agelapse-universal.apk",
            sizeBytes = 124_000_000L
        )
        val untrusted = ReleaseAsset(
            name = "agelapse-arm64.apk",
            downloadUrl = "https://evil.example.com/agelapse-arm64.apk",
            sizeBytes = 1_000L
        )

        assertEquals(arm64, AppUpdater.selectReleaseAsset(listOf(universal, arm64), listOf("arm64-v8a", "armeabi-v7a")))
        assertEquals(universal, AppUpdater.selectReleaseAsset(listOf(arm64, universal), listOf("armeabi-v7a")))
        assertEquals(universal, AppUpdater.selectReleaseAsset(listOf(untrusted, universal), listOf("arm64-v8a")))
        assertNull(AppUpdater.selectReleaseAsset(listOf(untrusted), listOf("arm64-v8a")))
    }

    @Test
    fun parseLatestReleaseJsonExtractsDigestAndChecksumsAndIgnoresDrafts() {
        val validJson = """
            {
              "tag_name": "v2.0.2",
              "name": "Agelapse 2.0.2",
              "draft": false,
              "prerelease": false,
              "html_url": "https://github.com/Shmoshty/agelapse/releases/tag/v2.0.2",
              "body": "## What's new\n- Built-in automatic updater\n- Faster alignment",
              "assets": [
                {
                  "name": "agelapse-arm64.apk",
                  "size": 43148487,
                  "digest": "sha256:716fb808c8e4f6e99e36ff02005db503c14a22a1943fc739e037e0631f7451ee",
                  "browser_download_url": "https://github.com/Shmoshty/agelapse/releases/download/v2.0.2/agelapse-arm64.apk"
                },
                {
                  "name": "agelapse-universal.apk",
                  "size": 123930276,
                  "digest": "sha256:096c064d8b08b550660840298ca0cf53182307f4b64faee3e93069d5da0dfc1e",
                  "browser_download_url": "https://github.com/Shmoshty/agelapse/releases/download/v2.0.2/agelapse-universal.apk"
                },
                {
                  "name": "SHA256SUMS.txt",
                  "size": 180,
                  "browser_download_url": "https://github.com/Shmoshty/agelapse/releases/download/v2.0.2/SHA256SUMS.txt"
                }
              ]
            }
        """.trimIndent()

        val release = AppUpdater.parseLatestReleaseJson(validJson, listOf("arm64-v8a"))
        assertNotNull(release)
        release!!
        assertEquals("v2.0.2", release.tagName)
        assertEquals("2.0.2", release.versionName)
        assertEquals("agelapse-arm64.apk", release.asset.name)
        assertEquals("716fb808c8e4f6e99e36ff02005db503c14a22a1943fc739e037e0631f7451ee", release.asset.sha256)
        assertEquals(
            "https://github.com/Shmoshty/agelapse/releases/download/v2.0.2/SHA256SUMS.txt",
            release.checksumsUrl
        )
        assertEquals("What's new", AppUpdater.firstSummaryLine(release.releaseNotes))
        assertEquals("41 MB", AppUpdater.formatSizeMb(release.asset.sizeBytes))

        val draftJson = validJson.replace("\"draft\": false", "\"draft\": true")
        assertNull(AppUpdater.parseLatestReleaseJson(draftJson, listOf("arm64-v8a")))

        val prereleaseJson = validJson.replace("\"prerelease\": false", "\"prerelease\": true")
        assertNull(AppUpdater.parseLatestReleaseJson(prereleaseJson, listOf("arm64-v8a")))
    }

    @Test
    fun parseSha256FromChecksumsMatchesStandardFormat() {
        val text = """
            716fb808c8e4f6e99e36ff02005db503c14a22a1943fc739e037e0631f7451ee  agelapse-arm64.apk
            096c064d8b08b550660840298ca0cf53182307f4b64faee3e93069d5da0dfc1e *agelapse-universal.apk
        """.trimIndent()

        assertEquals(
            "716fb808c8e4f6e99e36ff02005db503c14a22a1943fc739e037e0631f7451ee",
            AppUpdater.parseSha256FromChecksums(text, "agelapse-arm64.apk")
        )
        assertEquals(
            "096c064d8b08b550660840298ca0cf53182307f4b64faee3e93069d5da0dfc1e",
            AppUpdater.parseSha256FromChecksums(text, "agelapse-universal.apk")
        )
        assertNull(AppUpdater.parseSha256FromChecksums(text, "other.apk"))
    }

    @Test
    fun computeFileSha256ProducesExpectedDigest() {
        val dir = createTempDirectory("agelapse-updater-test").toFile()
        try {
            val f = File(dir, "sample.bin").apply { writeText("agelapse", Charsets.UTF_8) }
            val digest = AppUpdater.computeFileSha256(f)
            assertEquals(64, digest.length)
            assertEquals("816d539b8aed5dc3fc34c173d734a76a145507044ab7161f4e5ee8aa5ac1234e", digest)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun isTrustedGitHubUrlEnforcesHttpsAndGitHubDomains() {
        assertTrue(AppUpdater.isTrustedGitHubUrl("https://api.github.com/repos/Shmoshty/agelapse/releases/latest"))
        assertTrue(AppUpdater.isTrustedGitHubUrl("https://github.com/Shmoshty/agelapse/releases/download/v2.0.1/agelapse-arm64.apk"))
        assertTrue(AppUpdater.isTrustedGitHubUrl("https://release-assets.githubusercontent.com/some/path"))
        assertFalse(AppUpdater.isTrustedGitHubUrl("http://github.com/Shmoshty/agelapse/releases/download/v2.0.1/agelapse-arm64.apk"))
        assertFalse(AppUpdater.isTrustedGitHubUrl("https://github.com.evil.org/file.apk"))
        assertFalse(AppUpdater.isTrustedGitHubUrl("https://example.com/agelapse-arm64.apk"))
    }
}

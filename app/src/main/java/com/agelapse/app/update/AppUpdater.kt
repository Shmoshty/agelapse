package com.agelapse.app.update

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.security.MessageDigest
import kotlin.coroutines.coroutineContext

data class ReleaseAsset(
    val name: String,
    val downloadUrl: String,
    val sizeBytes: Long,
    val sha256: String? = null
)

data class AppReleaseInfo(
    val tagName: String,
    val versionName: String,
    val releaseName: String,
    val releaseNotes: String,
    val htmlUrl: String,
    val asset: ReleaseAsset,
    val checksumsUrl: String? = null
)

sealed interface AppUpdateState {
    data object Idle : AppUpdateState
    data object Checking : AppUpdateState
    data class UpToDate(val currentVersion: String) : AppUpdateState
    data class Available(val release: AppReleaseInfo) : AppUpdateState
    data class Downloading(
        val release: AppReleaseInfo,
        val downloadedBytes: Long,
        val totalBytes: Long
    ) : AppUpdateState {
        val progress: Float
            get() = if (totalBytes > 0L) (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else 0f
    }
    data class Verifying(val release: AppReleaseInfo) : AppUpdateState
    data class NeedsInstallPermission(
        val release: AppReleaseInfo,
        val apkFile: File
    ) : AppUpdateState
    data class ReadyToInstall(
        val release: AppReleaseInfo,
        val apkFile: File
    ) : AppUpdateState
    data class Error(
        val message: String,
        val release: AppReleaseInfo? = null
    ) : AppUpdateState
}

sealed interface ReleaseCheckResult {
    data class UpdateAvailable(val release: AppReleaseInfo) : ReleaseCheckResult
    data object UpToDate : ReleaseCheckResult
    data class Failure(val message: String) : ReleaseCheckResult
}

object AppUpdater {

    const val GITHUB_OWNER = "Shmoshty"
    const val GITHUB_REPO = "agelapse"
    const val LATEST_RELEASE_API_URL = "https://api.github.com/repos/$GITHUB_OWNER/$GITHUB_REPO/releases/latest"
    const val AUTO_CHECK_INTERVAL_MS = 24L * 60L * 60L * 1000L

    private const val CONNECT_TIMEOUT_MS = 12_000
    private const val READ_TIMEOUT_MS = 20_000
    private const val MAX_REDIRECTS = 5
    private const val UPDATES_CACHE_DIR = "updates"

    fun shouldAutoCheck(
        autoCheckEnabled: Boolean,
        lastCheckedAtMillis: Long,
        nowMillis: Long = System.currentTimeMillis()
    ): Boolean {
        if (!autoCheckEnabled) return false
        if (lastCheckedAtMillis <= 0L) return true
        return (nowMillis - lastCheckedAtMillis) >= AUTO_CHECK_INTERVAL_MS
    }

    fun normalizeVersion(raw: String): String =
        raw.trim().removePrefix("v").removePrefix("V").trim()

    /**
     * Compares two semantic version strings (e.g. "v2.0.2" vs "2.0.1").
     * Returns > 0 if [remote] is newer than [current], 0 if equal, < 0 if older.
     */
    fun compareVersions(remote: String, current: String): Int {
        val r = parseVersion(remote)
        val c = parseVersion(current)
        val maxLen = maxOf(r.numbers.size, c.numbers.size)
        for (i in 0 until maxLen) {
            val rv = r.numbers.getOrElse(i) { 0 }
            val cv = c.numbers.getOrElse(i) { 0 }
            if (rv != cv) return rv.compareTo(cv)
        }
        // Release version (no prerelease suffix) sorts newer than prerelease with same numeric core
        return when {
            r.prerelease == null && c.prerelease != null -> 1
            r.prerelease != null && c.prerelease == null -> -1
            r.prerelease != null && c.prerelease != null -> r.prerelease.compareTo(c.prerelease)
            else -> 0
        }
    }

    fun isNewerVersion(remote: String, current: String): Boolean =
        compareVersions(remote, current) > 0

    internal fun isTrustedGitHubUrl(rawUrl: String): Boolean {
        val uri = runCatching { URI(rawUrl) }.getOrNull() ?: return false
        if (!uri.scheme.equals("https", ignoreCase = true)) return false
        val host = uri.host?.lowercase() ?: return false
        return host == "github.com" ||
            host == "api.github.com" ||
            host.endsWith(".github.com") ||
            host == "githubusercontent.com" ||
            host.endsWith(".githubusercontent.com")
    }

    fun parseSha256Digest(digest: String?): String? {
        if (digest.isNullOrBlank()) return null
        val cleaned = digest.trim().removePrefix("sha256:").removePrefix("SHA256:").trim().lowercase()
        return if (cleaned.length == 64 && cleaned.all { it in '0'..'9' || it in 'a'..'f' }) cleaned else null
    }

    fun parseSha256FromChecksums(checksumsText: String, fileName: String): String? {
        checksumsText.lineSequence().forEach { line ->
            val trimmed = line.trim()
            if (trimmed.isEmpty()) return@forEach
            val parts = trimmed.split(Regex("\\s+"), limit = 2)
            if (parts.size == 2) {
                val hash = parseSha256Digest(parts[0])
                val name = parts[1].trim().removePrefix("*").substringAfterLast('/')
                if (hash != null && name.equals(fileName, ignoreCase = true)) {
                    return hash
                }
            }
        }
        return null
    }

    fun selectReleaseAsset(
        assets: List<ReleaseAsset>,
        supportedAbis: List<String>
    ): ReleaseAsset? {
        val apks = assets.filter {
            it.name.endsWith(".apk", ignoreCase = true) && isTrustedGitHubUrl(it.downloadUrl)
        }
        if (apks.isEmpty()) return null

        val prefersArm64 = supportedAbis.any { it.equals("arm64-v8a", ignoreCase = true) }
        if (prefersArm64) {
            apks.firstOrNull { it.name.equals("agelapse-arm64.apk", ignoreCase = true) }?.let { return it }
            apks.firstOrNull { it.name.contains("arm64", ignoreCase = true) }?.let { return it }
        }
        apks.firstOrNull { it.name.equals("agelapse-universal.apk", ignoreCase = true) }?.let { return it }
        apks.firstOrNull { it.name.contains("universal", ignoreCase = true) }?.let { return it }
        return apks.firstOrNull()
    }

    fun parseLatestReleaseJson(
        jsonText: String,
        supportedAbis: List<String>
    ): AppReleaseInfo? {
        val obj = runCatching { JSONObject(jsonText) }.getOrNull() ?: return null
        if (obj.optBoolean("draft", false) || obj.optBoolean("prerelease", false)) return null

        val tagName = obj.optString("tag_name", "").trim()
        if (tagName.isEmpty()) return null
        val versionName = normalizeVersion(tagName)
        if (versionName.isEmpty()) return null

        val assetsArr = obj.optJSONArray("assets") ?: return null
        val assets = mutableListOf<ReleaseAsset>()
        var checksumsUrl: String? = null
        for (i in 0 until assetsArr.length()) {
            val item = assetsArr.optJSONObject(i) ?: continue
            val name = item.optString("name", "").trim()
            val url = item.optString("browser_download_url", "").trim()
            val size = item.optLong("size", 0L)
            val digest = parseSha256Digest(item.optString("digest", ""))
            if (name.equals("SHA256SUMS.txt", ignoreCase = true) && isTrustedGitHubUrl(url)) {
                checksumsUrl = url
            } else if (name.isNotEmpty() && url.isNotEmpty()) {
                assets.add(
                    ReleaseAsset(
                        name = name,
                        downloadUrl = url,
                        sizeBytes = size,
                        sha256 = digest
                    )
                )
            }
        }

        val chosen = selectReleaseAsset(assets, supportedAbis) ?: return null
        val releaseName = obj.optString("name", "").trim().ifEmpty { "Agelapse $versionName" }
        val body = obj.optString("body", "").trim()
        val htmlUrl = obj.optString("html_url", "").trim()

        return AppReleaseInfo(
            tagName = tagName,
            versionName = versionName,
            releaseName = releaseName,
            releaseNotes = body,
            htmlUrl = htmlUrl,
            asset = chosen,
            checksumsUrl = checksumsUrl
        )
    }

    fun firstSummaryLine(releaseNotes: String): String? {
        return releaseNotes
            .lineSequence()
            .map { it.trim().trimStart('#', '-', '*', '•', ' ') }
            .firstOrNull { it.isNotBlank() }
            ?.take(120)
    }

    fun formatSizeMb(bytes: Long): String {
        if (bytes <= 0L) return ""
        val mb = bytes.toDouble() / (1024.0 * 1024.0)
        return if (mb >= 10.0) {
            "${mb.toInt()} MB"
        } else {
            String.format(java.util.Locale.US, "%.1f MB", mb)
        }
    }

    fun updatesDir(context: Context): File =
        File(context.cacheDir, UPDATES_CACHE_DIR).apply { mkdirs() }

    fun cachedApkFile(context: Context, release: AppReleaseInfo): File {
        val safeVersion = release.versionName.replace(Regex("[^A-Za-z0-9._-]"), "_")
        return File(updatesDir(context), "agelapse-$safeVersion.apk")
    }

    fun cleanupStaleApks(context: Context, currentVersionName: String) {
        val dir = File(context.cacheDir, UPDATES_CACHE_DIR)
        if (!dir.exists()) return
        dir.listFiles()?.forEach { file ->
            if (file.name.endsWith(".part")) {
                file.delete()
            } else if (file.name.startsWith("agelapse-") && file.name.endsWith(".apk")) {
                val ver = file.name.removePrefix("agelapse-").removeSuffix(".apk")
                if (!isNewerVersion(ver, currentVersionName)) {
                    file.delete()
                }
            }
        }
    }

    suspend fun checkForUpdate(
        currentVersionName: String,
        supportedAbis: List<String> = Build.SUPPORTED_ABIS.toList()
    ): ReleaseCheckResult = withContext(Dispatchers.IO) {
        try {
            val jsonText = fetchText(LATEST_RELEASE_API_URL, currentVersionName, isGitHubApi = true)
            val release = parseLatestReleaseJson(jsonText, supportedAbis)
                ?: return@withContext ReleaseCheckResult.UpToDate
            if (isNewerVersion(release.versionName, currentVersionName)) {
                ReleaseCheckResult.UpdateAvailable(release)
            } else {
                ReleaseCheckResult.UpToDate
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ReleaseCheckResult.Failure(e.message ?: "Could not reach GitHub")
        }
    }

    suspend fun downloadAndVerifyApk(
        context: Context,
        release: AppReleaseInfo,
        currentVersionName: String,
        currentVersionCode: Long,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit,
        onVerifying: () -> Unit
    ): File = withContext(Dispatchers.IO) {
        val expectedSha256 = resolveExpectedSha256(release, currentVersionName)
        val targetFile = cachedApkFile(context, release)

        // Reuse already downloaded & verified APK if present
        if (targetFile.exists() && targetFile.length() > 0L) {
            onVerifying()
            if (verifyDownloadedApk(context, targetFile, expectedSha256, currentVersionCode)) {
                return@withContext targetFile
            }
            targetFile.delete()
        }

        val partFile = File(targetFile.parentFile, "${targetFile.name}.part")
        partFile.delete()

        val conn = openTrustedConnection(release.asset.downloadUrl, currentVersionName, isGitHubApi = false)
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IOException("Download failed (HTTP $code)")
            }
            val headerLength = conn.contentLengthLong
            val totalBytes = if (headerLength > 0L) headerLength else release.asset.sizeBytes
            val digest = MessageDigest.getInstance("SHA-256")
            var downloaded = 0L
            var lastReportedBytes = -1L

            BufferedInputStream(conn.inputStream).use { input ->
                FileOutputStream(partFile).use { output ->
                    val buffer = ByteArray(32 * 1024)
                    while (true) {
                        coroutineContext.ensureActive()
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        digest.update(buffer, 0, read)
                        downloaded += read
                        if (downloaded - lastReportedBytes >= 128 * 1024 || downloaded == totalBytes) {
                            lastReportedBytes = downloaded
                            onProgress(downloaded, totalBytes)
                        }
                    }
                    output.flush()
                }
            }
            onProgress(downloaded, totalBytes.coerceAtLeast(downloaded))
            onVerifying()

            if (downloaded <= 0L) {
                throw IOException("Downloaded file is empty")
            }

            if (expectedSha256 != null) {
                val actualHex = digest.digest().joinToString("") { "%02x".format(it) }
                if (!actualHex.equals(expectedSha256, ignoreCase = true)) {
                    throw IOException("Update verification failed (checksum mismatch)")
                }
            }

            if (!verifyApkPackage(context, partFile, currentVersionCode)) {
                throw IOException("Downloaded APK is invalid or incompatible")
            }

            // Clear old APKs and atomically move verified update into place
            updatesDir(context).listFiles()?.forEach { existing ->
                if (existing != partFile && existing.name.endsWith(".apk")) {
                    existing.delete()
                }
            }
            if (!partFile.renameTo(targetFile)) {
                partFile.copyTo(targetFile, overwrite = true)
                partFile.delete()
            }
            targetFile
        } catch (e: Throwable) {
            partFile.delete()
            throw e
        } finally {
            conn.disconnect()
        }
    }

    fun canRequestPackageInstalls(context: Context): Boolean =
        context.packageManager.canRequestPackageInstalls()

    fun createUnknownSourcesSettingsIntent(context: Context): Intent =
        Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:${context.packageName}")
        )

    fun createInstallApkIntent(context: Context, apkFile: File): Intent {
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            apkFile
        )
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    internal fun computeFileSha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buf = ByteArray(32 * 1024)
            while (true) {
                val read = input.read(buf)
                if (read < 0) break
                digest.update(buf, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun resolveExpectedSha256(release: AppReleaseInfo, currentVersionName: String): String? {
        release.asset.sha256?.let { return it }
        val url = release.checksumsUrl ?: return null
        val text = runCatching { fetchText(url, currentVersionName, isGitHubApi = false) }.getOrNull() ?: return null
        return parseSha256FromChecksums(text, release.asset.name)
    }

    private fun verifyDownloadedApk(
        context: Context,
        apkFile: File,
        expectedSha256: String?,
        currentVersionCode: Long
    ): Boolean {
        if (!apkFile.exists() || apkFile.length() <= 0L) return false
        if (expectedSha256 != null) {
            val actual = runCatching { computeFileSha256(apkFile) }.getOrNull() ?: return false
            if (!actual.equals(expectedSha256, ignoreCase = true)) return false
        }
        return verifyApkPackage(context, apkFile, currentVersionCode)
    }

    private fun verifyApkPackage(
        context: Context,
        apkFile: File,
        currentVersionCode: Long
    ): Boolean {
        val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.packageManager.getPackageArchiveInfo(
                apkFile.absolutePath,
                PackageManager.PackageInfoFlags.of(0)
            )
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageArchiveInfo(apkFile.absolutePath, 0)
        } ?: return false
        if (info.packageName != context.packageName) return false
        return info.longVersionCode >= currentVersionCode
    }

    private fun fetchText(rawUrl: String, currentVersionName: String, isGitHubApi: Boolean): String {
        val conn = openTrustedConnection(rawUrl, currentVersionName, isGitHubApi)
        try {
            val code = conn.responseCode
            if (code == 403 || code == 429) {
                throw IOException("GitHub rate limit reached. Try again later.")
            }
            if (code !in 200..299) {
                throw IOException("GitHub returned HTTP $code")
            }
            return conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    private fun openTrustedConnection(
        initialUrl: String,
        currentVersionName: String,
        isGitHubApi: Boolean
    ): HttpURLConnection {
        var currentUrl = initialUrl
        var redirects = 0
        while (true) {
            if (!isTrustedGitHubUrl(currentUrl)) {
                throw IOException("Refused untrusted update host")
            }
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                requestMethod = "GET"
                setRequestProperty("User-Agent", "Agelapse-Android/$currentVersionName")
                if (isGitHubApi && redirects == 0) {
                    setRequestProperty("Accept", "application/vnd.github+json")
                    setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
                }
            }
            val code = conn.responseCode
            if (code in setOf(301, 302, 303, 307, 308)) {
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (location.isNullOrBlank()) {
                    throw IOException("Redirect missing location header")
                }
                if (redirects >= MAX_REDIRECTS) {
                    throw IOException("Too many redirects")
                }
                currentUrl = URL(URL(currentUrl), location).toString()
                redirects++
                continue
            }
            return conn
        }
    }

    private data class ParsedVersion(
        val numbers: List<Int>,
        val prerelease: String?
    )

    private fun parseVersion(raw: String): ParsedVersion {
        val norm = normalizeVersion(raw)
        val plusTrimmed = norm.substringBefore('+')
        val dashIdx = plusTrimmed.indexOf('-')
        val core = if (dashIdx >= 0) plusTrimmed.substring(0, dashIdx) else plusTrimmed
        val pre = if (dashIdx >= 0) plusTrimmed.substring(dashIdx + 1).ifEmpty { null } else null
        val nums = core.split('.').map { part ->
            part.takeWhile { it.isDigit() }.toIntOrNull() ?: 0
        }
        return ParsedVersion(nums, pre)
    }
}

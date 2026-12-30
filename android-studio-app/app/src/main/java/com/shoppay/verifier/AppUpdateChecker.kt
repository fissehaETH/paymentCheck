package com.shoppay.verifier

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean

data class AppUpdateInfo(
    val updateAvailable: Boolean,
    val releaseId: String,
    val versionLabel: String,
    val downloadUrl: String,
    val expectedSha256: String = "",
    val checkSucceeded: Boolean = true
)

enum class ApkDownloadError {
    NETWORK,
    INVALID_APK,
    HASH_MISMATCH
}

sealed class ApkDownloadResult {
    data class Success(val file: File) : ApkDownloadResult()
    data class Error(val reason: ApkDownloadError) : ApkDownloadResult()
}

/**
 * Checks the official GitHub Release for newer ShopPay Verifier APKs,
 * downloads and verifies them directly inside the app, and prepares
 * a scoped FileProvider Intent for the Android package installer.
 */
object AppUpdateChecker {

    private const val PREFS_NAME = "shoppay_app_updates"
    private const val KEY_LAST_CHECK_AT = "last_check_at_ms"
    private const val KEY_UPDATE_AVAILABLE = "update_available"
    private const val KEY_RELEASE_ID = "release_id"
    private const val KEY_VERSION_LABEL = "version_label"
    private const val KEY_DOWNLOAD_URL = "download_url"
    private const val KEY_EXPECTED_SHA256 = "expected_sha256"
    private const val KEY_DISMISSED_RELEASE_ID = "dismissed_release_id"
    private const val KEY_NOTIFIED_RELEASE_ID = "notified_release_id"

    private const val CHANNEL_ID = "shoppay_app_updates"
    private const val NOTIFICATION_ID = 2499
    const val EXTRA_OPEN_UPDATE = "extra_open_update"

    private const val UPDATES_SUBDIR = "updates"
    private const val PART_APK_NAME = "shoppay-update.apk.part"
    private const val FINAL_APK_NAME = "shoppay-update.apk"
    private const val MIN_APK_BYTES = 100_000L
    private const val MAX_REDIRECTS = 5

    private const val CHECK_INTERVAL_MS = 6L * 60L * 60L * 1000L
    private const val ASSET_GRACE_MS = 10L * 60L * 1000L

    private const val GITHUB_RELEASES_API =
        "https://api.github.com/repos/fissehaETH/shofismsforward/releases/latest"
    const val FALLBACK_DOWNLOAD_URL =
        "https://github.com/fissehaETH/shofismsforward/releases/latest/download/shofiSms.Forward.apk"

    private val ALLOWED_HOSTS = setOf(
        "github.com",
        "objects.githubusercontent.com",
        "release-assets.githubusercontent.com"
    )
    private val SEMVER_REGEX = Regex("""(?:^|[^0-9])v?(\d+(?:\.\d+){1,3})(?:[^0-9]|$)""")
    private val SHA256_HEX_REGEX = Regex("^[0-9a-f]{64}$")

    private val downloadingFlag = AtomicBoolean(false)

    val isDownloading: Boolean
        get() = downloadingFlag.get()

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun getCachedUpdate(context: Context): AppUpdateInfo? {
        val sp = prefs(context)
        if (!sp.getBoolean(KEY_UPDATE_AVAILABLE, false)) return null
        val releaseId = sp.getString(KEY_RELEASE_ID, "")?.trim().orEmpty()
        val downloadUrl = sp.getString(KEY_DOWNLOAD_URL, "")?.trim().orEmpty()
        if (releaseId.isEmpty() || !isSafeGitHubUrl(downloadUrl)) return null
        return AppUpdateInfo(
            updateAvailable = true,
            releaseId = releaseId,
            versionLabel = sp.getString(KEY_VERSION_LABEL, "")?.trim().orEmpty(),
            downloadUrl = downloadUrl,
            expectedSha256 = sp.getString(KEY_EXPECTED_SHA256, "")?.trim().orEmpty(),
            checkSucceeded = true
        )
    }

    fun shouldShowBanner(context: Context, info: AppUpdateInfo?): Boolean {
        if (info == null || !info.updateAvailable) return false
        val dismissed = prefs(context).getString(KEY_DISMISSED_RELEASE_ID, "") ?: ""
        return dismissed != info.releaseId
    }

    fun dismissBanner(context: Context, releaseId: String) {
        if (releaseId.isBlank()) return
        prefs(context).edit().putString(KEY_DISMISSED_RELEASE_ID, releaseId).apply()
    }

    fun getInstalledVersionName(context: Context): String {
        return try {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            info.versionName?.trim().orEmpty().ifEmpty { "2.0.0" }
        } catch (_: Exception) {
            "2.0.0"
        }
    }

    private fun getInstalledLastUpdateTime(context: Context): Long {
        return try {
            context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
        } catch (_: Exception) {
            0L
        }
    }

    fun canRequestPackageInstalls(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.packageManager.canRequestPackageInstalls()
        } else {
            true
        }
    }

    fun buildInstallIntent(context: Context, apkFile: File): Intent {
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            apkFile
        )
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    suspend fun checkForUpdate(
        context: Context,
        force: Boolean = false
    ): AppUpdateInfo = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        val sp = prefs(appContext)
        val now = System.currentTimeMillis()
        val lastCheck = sp.getLong(KEY_LAST_CHECK_AT, 0L)

        if (!force && lastCheck > 0L && now - lastCheck < CHECK_INTERVAL_MS) {
            val cached = getCachedUpdate(appContext)
            if (cached != null) return@withContext cached
            return@withContext AppUpdateInfo(
                updateAvailable = false,
                releaseId = "",
                versionLabel = "",
                downloadUrl = FALLBACK_DOWNLOAD_URL,
                checkSucceeded = true
            )
        }

        var conn: HttpURLConnection? = null
        try {
            conn = (URL(GITHUB_RELEASES_API).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 8_000
                readTimeout = 10_000
                instanceFollowRedirects = true
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "ShopPayVerifier-Android")
            }

            val code = conn.responseCode
            if (code !in 200..299) {
                return@withContext getCachedUpdate(appContext)?.copy(checkSucceeded = false)
                    ?: AppUpdateInfo(
                        updateAvailable = false,
                        releaseId = "",
                        versionLabel = "",
                        downloadUrl = FALLBACK_DOWNLOAD_URL,
                        checkSucceeded = false
                    )
            }

            val raw = BufferedReader(InputStreamReader(conn.inputStream, StandardCharsets.UTF_8)).use {
                it.readText()
            }
            val json = JSONObject(raw)
            val evaluated = evaluateReleaseJson(
                json = json,
                installedVersion = getInstalledVersionName(appContext),
                installedLastUpdateMs = getInstalledLastUpdateTime(appContext)
            )

            sp.edit()
                .putLong(KEY_LAST_CHECK_AT, now)
                .putBoolean(KEY_UPDATE_AVAILABLE, evaluated.updateAvailable)
                .putString(KEY_RELEASE_ID, evaluated.releaseId)
                .putString(KEY_VERSION_LABEL, evaluated.versionLabel)
                .putString(KEY_DOWNLOAD_URL, evaluated.downloadUrl)
                .putString(KEY_EXPECTED_SHA256, evaluated.expectedSha256)
                .apply()

            if (evaluated.updateAvailable) {
                maybeNotifyUpdate(appContext, evaluated)
            }

            evaluated
        } catch (_: Exception) {
            getCachedUpdate(appContext)?.copy(checkSucceeded = false)
                ?: AppUpdateInfo(
                    updateAvailable = false,
                    releaseId = "",
                    versionLabel = "",
                    downloadUrl = FALLBACK_DOWNLOAD_URL,
                    checkSucceeded = false
                )
        } finally {
            conn?.disconnect()
        }
    }

    /**
     * Downloads the release APK over HTTPS into app cache storage, following only
     * allowlisted GitHub redirect hosts, verifying SHA-256 (when provided by GitHub)
     * and confirming the APK package name matches this app.
     */
    suspend fun downloadApk(
        context: Context,
        info: AppUpdateInfo,
        onProgress: (percent: Int) -> Unit,
        onVerifying: () -> Unit = {}
    ): ApkDownloadResult = withContext(Dispatchers.IO) {
        if (!downloadingFlag.compareAndSet(false, true)) {
            return@withContext ApkDownloadResult.Error(ApkDownloadError.NETWORK)
        }
        val appContext = context.applicationContext
        val updatesDir = File(appContext.cacheDir, UPDATES_SUBDIR)
        val partFile = File(updatesDir, PART_APK_NAME)
        val finalFile = File(updatesDir, FINAL_APK_NAME)
        var conn: HttpURLConnection? = null

        try {
            if (!updatesDir.exists() && !updatesDir.mkdirs()) {
                return@withContext ApkDownloadResult.Error(ApkDownloadError.NETWORK)
            }
            updatesDir.listFiles()?.forEach { existing ->
                runCatching { existing.delete() }
            }

            val startUrl = if (isSafeGitHubUrl(info.downloadUrl)) {
                info.downloadUrl
            } else {
                FALLBACK_DOWNLOAD_URL
            }

            conn = openValidatedConnection(startUrl)
                ?: return@withContext ApkDownloadResult.Error(ApkDownloadError.NETWORK)

            val contentLength = conn.contentLengthLong
            val digest = MessageDigest.getInstance("SHA-256")
            var totalBytes = 0L
            var lastReportedPercent = -2

            if (contentLength <= 0L) {
                onProgress(-1)
            } else {
                onProgress(0)
                lastReportedPercent = 0
            }

            conn.inputStream.use { input ->
                FileOutputStream(partFile).use { output ->
                    val buffer = ByteArray(16 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read == -1) break
                        output.write(buffer, 0, read)
                        digest.update(buffer, 0, read)
                        totalBytes += read
                        if (contentLength > 0L) {
                            val pct = ((totalBytes * 100L) / contentLength).toInt().coerceIn(0, 100)
                            if (pct == 100 || pct >= lastReportedPercent + 2) {
                                lastReportedPercent = pct
                                onProgress(pct)
                            }
                        }
                    }
                    output.flush()
                }
            }

            onVerifying()

            if (totalBytes < MIN_APK_BYTES || !partFile.exists()) {
                partFile.delete()
                return@withContext ApkDownloadResult.Error(ApkDownloadError.INVALID_APK)
            }

            val expectedHex = info.expectedSha256.trim().lowercase()
            if (SHA256_HEX_REGEX.matches(expectedHex)) {
                val computedBytes = digest.digest()
                val expectedBytes = hexToBytes(expectedHex)
                if (!MessageDigest.isEqual(computedBytes, expectedBytes)) {
                    partFile.delete()
                    return@withContext ApkDownloadResult.Error(ApkDownloadError.HASH_MISMATCH)
                }
            }

            val archivePackage = readArchivePackageName(appContext, partFile)
            if (archivePackage != appContext.packageName) {
                partFile.delete()
                return@withContext ApkDownloadResult.Error(ApkDownloadError.INVALID_APK)
            }

            if (finalFile.exists()) {
                finalFile.delete()
            }
            if (!partFile.renameTo(finalFile)) {
                partFile.copyTo(finalFile, overwrite = true)
                partFile.delete()
            }

            ApkDownloadResult.Success(finalFile)
        } catch (_: Exception) {
            runCatching { partFile.delete() }
            ApkDownloadResult.Error(ApkDownloadError.NETWORK)
        } finally {
            conn?.disconnect()
            downloadingFlag.set(false)
        }
    }

    private fun openValidatedConnection(startUrl: String): HttpURLConnection? {
        var currentUrl = startUrl
        for (hop in 0..MAX_REDIRECTS) {
            if (!isSafeGitHubUrl(currentUrl)) return null
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 15_000
                readTimeout = 60_000
                instanceFollowRedirects = false
                setRequestProperty("Accept", "application/octet-stream")
                setRequestProperty("User-Agent", "ShopPayVerifier-Android")
            }
            val code = conn.responseCode
            when (code) {
                in 200..299 -> return conn
                HttpURLConnection.HTTP_MOVED_PERM,
                HttpURLConnection.HTTP_MOVED_TEMP,
                HttpURLConnection.HTTP_SEE_OTHER,
                307,
                308 -> {
                    val location = conn.getHeaderField("Location")?.trim().orEmpty()
                    conn.disconnect()
                    if (location.isEmpty() || hop == MAX_REDIRECTS) return null
                    currentUrl = URL(URL(currentUrl), location).toString()
                }
                else -> {
                    conn.disconnect()
                    return null
                }
            }
        }
        return null
    }

    private fun readArchivePackageName(context: Context, apkFile: File): String? {
        return try {
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageArchiveInfo(
                    apkFile.absolutePath,
                    PackageManager.PackageInfoFlags.of(0)
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageArchiveInfo(apkFile.absolutePath, 0)
            }
            info?.packageName
        } catch (_: Exception) {
            null
        }
    }

    private fun hexToBytes(hex: String): ByteArray {
        val len = hex.length
        val out = ByteArray(len / 2)
        var i = 0
        while (i < len) {
            out[i / 2] = ((Character.digit(hex[i], 16) shl 4) + Character.digit(hex[i + 1], 16)).toByte()
            i += 2
        }
        return out
    }

    private fun evaluateReleaseJson(
        json: JSONObject,
        installedVersion: String,
        installedLastUpdateMs: Long
    ): AppUpdateInfo {
        val tagName = json.optString("tag_name", "").trim()
        val releaseName = json.optString("name", "").trim()
        val htmlUrl = json.optString("html_url", "").trim()

        var apkUrl = ""
        var apkUpdatedAtMs = 0L
        var apkAssetKey = ""
        var apkSha256 = ""
        val assets = json.optJSONArray("assets")
        if (assets != null) {
            for (i in 0 until assets.length()) {
                val asset = assets.optJSONObject(i) ?: continue
                val name = asset.optString("name", "").trim()
                val dlUrl = asset.optString("browser_download_url", "").trim()
                if (name.endsWith(".apk", ignoreCase = true) && isSafeGitHubUrl(dlUrl)) {
                    apkUrl = dlUrl
                    val rawDigest = asset.optString("digest", "").trim().lowercase()
                    if (rawDigest.startsWith("sha256:")) {
                        val candidate = rawDigest.removePrefix("sha256:").trim()
                        if (SHA256_HEX_REGEX.matches(candidate)) {
                            apkSha256 = candidate
                        }
                    }
                    val updatedAt = asset.optString("updated_at", "").trim()
                    if (updatedAt.isNotEmpty()) {
                        apkUpdatedAtMs = parseIsoMillis(updatedAt)
                        apkAssetKey = updatedAt
                    }
                    if (apkAssetKey.isEmpty()) {
                        apkAssetKey = rawDigest.ifEmpty { asset.optString("id", "") }
                    }
                    break
                }
            }
        }

        val resolvedDownloadUrl = when {
            apkUrl.isNotEmpty() -> apkUrl
            isSafeGitHubUrl(htmlUrl) -> htmlUrl
            else -> FALLBACK_DOWNLOAD_URL
        }

        // Primary check: semantic version in tag_name or release title (e.g. v2.1.0)
        val remoteVersion = extractSemver(tagName) ?: extractSemver(releaseName)
        if (remoteVersion != null) {
            val newer = compareSemver(remoteVersion, installedVersion) > 0
            return AppUpdateInfo(
                updateAvailable = newer,
                releaseId = "ver:$remoteVersion",
                versionLabel = remoteVersion,
                downloadUrl = resolvedDownloadUrl,
                expectedSha256 = apkSha256,
                checkSucceeded = true
            )
        }

        // Fallback check: in-place APK upload under a non-versioned tag (e.g. "shofismsforward")
        if (apkUpdatedAtMs > 0L && installedLastUpdateMs > 0L &&
            apkUpdatedAtMs > installedLastUpdateMs + ASSET_GRACE_MS
        ) {
            return AppUpdateInfo(
                updateAvailable = true,
                releaseId = "asset:${apkAssetKey.ifEmpty { apkUpdatedAtMs.toString() }}",
                versionLabel = "",
                downloadUrl = resolvedDownloadUrl,
                expectedSha256 = apkSha256,
                checkSucceeded = true
            )
        }

        return AppUpdateInfo(
            updateAvailable = false,
            releaseId = "",
            versionLabel = "",
            downloadUrl = resolvedDownloadUrl,
            expectedSha256 = apkSha256,
            checkSucceeded = true
        )
    }

    private fun extractSemver(text: String): String? {
        if (text.isBlank()) return null
        return SEMVER_REGEX.find(text)?.groupValues?.getOrNull(1)
    }

    private fun compareSemver(a: String, b: String): Int {
        val partsA = a.split(".").map { it.toIntOrNull() ?: 0 }
        val partsB = b.split(".").map { it.toIntOrNull() ?: 0 }
        val maxLen = maxOf(partsA.size, partsB.size)
        for (i in 0 until maxLen) {
            val va = partsA.getOrElse(i) { 0 }
            val vb = partsB.getOrElse(i) { 0 }
            if (va != vb) return va.compareTo(vb)
        }
        return 0
    }

    private fun parseIsoMillis(iso: String): Long {
        return try {
            Instant.parse(iso).toEpochMilli()
        } catch (_: Exception) {
            0L
        }
    }

    fun isSafeGitHubUrl(rawUrl: String): Boolean {
        if (rawUrl.isBlank()) return false
        return try {
            val uri = Uri.parse(rawUrl)
            val scheme = uri.scheme?.lowercase() ?: return false
            val host = uri.host?.lowercase() ?: return false
            scheme == "https" && ALLOWED_HOSTS.contains(host)
        } catch (_: Exception) {
            false
        }
    }

    private fun maybeNotifyUpdate(context: Context, info: AppUpdateInfo) {
        val sp = prefs(context)
        val lastNotified = sp.getString(KEY_NOTIFIED_RELEASE_ID, "") ?: ""
        if (lastNotified == info.releaseId) return

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) return
        }

        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            context.getString(R.string.update_notif_channel),
            NotificationManager.IMPORTANCE_DEFAULT
        )
        manager.createNotificationChannel(channel)

        val openIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(EXTRA_OPEN_UPDATE, true)
        }
        val pi = PendingIntent.getActivity(
            context,
            NOTIFICATION_ID,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val body = if (info.versionLabel.isNotEmpty()) {
            context.getString(R.string.update_banner_message_version, info.versionLabel)
        } else {
            context.getString(R.string.update_banner_message_generic)
        }

        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notif_shield)
            .setContentTitle(context.getString(R.string.update_banner_title))
            .setContentText(body)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()

        NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, notification)
        sp.edit().putString(KEY_NOTIFIED_RELEASE_ID, info.releaseId).apply()
    }
}

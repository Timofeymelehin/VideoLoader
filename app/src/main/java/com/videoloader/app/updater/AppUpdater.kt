package com.videoloader.app.updater

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.videoloader.app.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import kotlin.coroutines.coroutineContext

@Serializable
private data class GitHubAssetDto(
    val name: String = "",
    @SerialName("browser_download_url")
    val browserDownloadUrl: String = "",
    val size: Long = 0L
)

@Serializable
private data class GitHubReleaseDto(
    @SerialName("tag_name")
    val tagName: String = "",
    val name: String = "",
    val body: String = "",
    @SerialName("html_url")
    val htmlUrl: String = "",
    @SerialName("published_at")
    val publishedAt: String = "",
    val assets: List<GitHubAssetDto> = emptyList()
)

data class AppUpdateInfo(
    val versionTag: String,
    val releaseTitle: String,
    val releaseNotes: String,
    val htmlUrl: String,
    val publishedAt: String,
    val apkFileName: String,
    val apkDownloadUrl: String,
    val apkSizeBytes: Long,
    val sha256DownloadUrl: String? = null
)

sealed class UpdateCheckResult {
    data class UpdateAvailable(val info: AppUpdateInfo) : UpdateCheckResult()
    data class UpToDate(val currentVersion: String, val latestTag: String?) : UpdateCheckResult()
}

sealed class InstallLaunchResult {
    data object InstallerOpened : InstallLaunchResult()
    data object NeedsUnknownSourcesPermission : InstallLaunchResult()
}

object AppUpdater {

    private val json = Json { ignoreUnknownKeys = true }

    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 30_000

    private val trustedGitHubHosts = setOf(
        "github.com",
        "api.github.com",
        "githubusercontent.com"
    )

    internal fun isTrustedGitHubHttpsUrl(urlString: String): Boolean {
        return try {
            val uri = URI(urlString.trim())
            if (!uri.scheme.equals("https", ignoreCase = true)) return false
            val host = uri.host?.lowercase(Locale.US) ?: return false
            trustedGitHubHosts.any { allowed -> host == allowed || host.endsWith(".$allowed") }
        } catch (_: Exception) {
            false
        }
    }

    internal fun parseSha256Hex(rawContent: String): String? {
        val token = rawContent.trim().split(Regex("""\s+""")).firstOrNull()?.lowercase(Locale.US)
            ?: return null
        return if (token.length == 64 && token.all { it in '0'..'9' || it in 'a'..'f' }) {
            token
        } else {
            null
        }
    }

    internal fun computeFileSha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buf)
                if (read == -1) break
                digest.update(buf, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    suspend fun checkForUpdate(
        repo: String = BuildConfig.GITHUB_REPO,
        currentVersionName: String = BuildConfig.VERSION_NAME,
        currentVersionCode: Int = BuildConfig.VERSION_CODE
    ): UpdateCheckResult = withContext(Dispatchers.IO) {
        val release = fetchLatestRelease(repo)
            ?: return@withContext UpdateCheckResult.UpToDate(currentVersionName, null)

        val apkAsset = release.assets.firstOrNull {
            it.name.endsWith(".apk", ignoreCase = true) && isTrustedGitHubHttpsUrl(it.browserDownloadUrl)
        } ?: return@withContext UpdateCheckResult.UpToDate(currentVersionName, release.tagName)

        val sha256Asset = release.assets.firstOrNull {
            it.name.endsWith(".sha256", ignoreCase = true) && isTrustedGitHubHttpsUrl(it.browserDownloadUrl)
        }

        val remoteBuildNumber = VersionComparator.extractBuildNumber(release.tagName, release.body)
        val isNewer = VersionComparator.isRemoteNewer(
            remoteTag = release.tagName,
            localVersionName = currentVersionName,
            remoteBuildNumber = remoteBuildNumber,
            localVersionCode = currentVersionCode
        )

        if (isNewer) {
            UpdateCheckResult.UpdateAvailable(
                AppUpdateInfo(
                    versionTag = release.tagName,
                    releaseTitle = release.name.ifBlank { "Версия ${release.tagName}" },
                    releaseNotes = release.body.trim(),
                    htmlUrl = release.htmlUrl,
                    publishedAt = release.publishedAt,
                    apkFileName = apkAsset.name,
                    apkDownloadUrl = apkAsset.browserDownloadUrl,
                    apkSizeBytes = apkAsset.size,
                    sha256DownloadUrl = sha256Asset?.browserDownloadUrl
                )
            )
        } else {
            UpdateCheckResult.UpToDate(currentVersionName, release.tagName)
        }
    }

    suspend fun downloadUpdateApk(
        context: Context,
        updateInfo: AppUpdateInfo,
        onProgress: (Float) -> Unit
    ): File = withContext(Dispatchers.IO) {
        if (!isTrustedGitHubHttpsUrl(updateInfo.apkDownloadUrl)) {
            throw SecurityException("Недоверенный URL обновления")
        }

        val expectedSha256 = updateInfo.sha256DownloadUrl?.let { shaUrl ->
            if (!isTrustedGitHubHttpsUrl(shaUrl)) {
                throw SecurityException("Недоверенный URL контрольной суммы")
            }
            val (shaCode, shaBody) = executeGet(shaUrl)
            if (shaCode !in 200..299) {
                throw IOException("Не удалось загрузить SHA-256 контрольную сумму (HTTP $shaCode)")
            }
            parseSha256Hex(shaBody)
                ?: throw SecurityException("Повреждённый формат файла SHA-256")
        }

        val updatesDir = File(context.cacheDir, "updates").apply {
            deleteRecursively()
            mkdirs()
        }
        val safeName = updateInfo.apkFileName
            .replace(Regex("""[^A-Za-z0-9._-]"""), "_")
            .ifBlank { "VideoLoader-update.apk" }
        val targetFile = File(updatesDir, safeName)

        val connection = openTrustedConnectionFollowingRedirects(updateInfo.apkDownloadUrl)
        try {
            val code = connection.responseCode
            if (code !in 200..299) {
                throw IOException("Не удалось скачать APK (HTTP $code)")
            }

            val totalBytes = connection.contentLengthLong.takeIf { it > 0L } ?: updateInfo.apkSizeBytes
            var downloadedBytes = 0L
            var lastReportedPct = -1

            connection.inputStream.use { input ->
                targetFile.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        coroutineContext.ensureActive()
                        val read = input.read(buffer)
                        if (read == -1) break
                        output.write(buffer, 0, read)
                        downloadedBytes += read

                        if (totalBytes > 0L) {
                            val pct = ((downloadedBytes * 100f) / totalBytes).coerceIn(0f, 100f)
                            val pctInt = pct.toInt()
                            if (pctInt != lastReportedPct) {
                                lastReportedPct = pctInt
                                onProgress(pct)
                            }
                        } else if (lastReportedPct == -1) {
                            lastReportedPct = 0
                            onProgress(-1f)
                        }
                    }
                }
            }

            if (!targetFile.exists() || targetFile.length() == 0L) {
                throw IOException("Скачанный APK-файл пуст")
            }

            // 1. Verify cryptographic SHA-256 integrity if published with release
            if (expectedSha256 != null) {
                val actualSha256 = computeFileSha256(targetFile)
                if (!actualSha256.equals(expectedSha256, ignoreCase = true)) {
                    throw SecurityException("Проверка целостности SHA-256 не пройдена — файл отклонён")
                }
            }

            // 2. Verify APK package name & cryptographic signing certificate match installed app
            verifyApkPackageAndSignature(context, targetFile)

            onProgress(100f)
            targetFile
        } catch (e: Exception) {
            targetFile.delete()
            throw e
        } finally {
            connection.disconnect()
        }
    }

    @Suppress("DEPRECATION")
    private fun verifyApkPackageAndSignature(context: Context, apkFile: File) {
        val pm = context.packageManager
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            PackageManager.GET_SIGNATURES
        }

        val archiveInfo: PackageInfo = pm.getPackageArchiveInfo(apkFile.absolutePath, flags)
            ?: throw SecurityException("Файл не является корректным Android APK")

        if (archiveInfo.packageName != context.packageName) {
            throw SecurityException("Несовпадение packageName в скачанном APK")
        }

        val installedInfo = pm.getPackageInfo(context.packageName, flags)
        val installedHashes = extractSignatureSha256Set(installedInfo)
        val archiveHashes = extractSignatureSha256Set(archiveInfo)

        if (installedHashes.isNotEmpty() && archiveHashes.isNotEmpty() &&
            installedHashes.intersect(archiveHashes).isEmpty()
        ) {
            throw SecurityException("Подпись скачанного APK не совпадает с установленным приложением")
        }
    }

    @Suppress("DEPRECATION")
    private fun extractSignatureSha256Set(info: PackageInfo): Set<String> {
        val signatures = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.signingInfo?.let { si ->
                if (si.hasMultipleSigners()) si.apkContentsSigners else si.signingCertificateHistory
            }
        } else {
            info.signatures
        } ?: return emptySet()

        val md = MessageDigest.getInstance("SHA-256")
        return signatures.map { sig ->
            md.digest(sig.toByteArray()).joinToString("") { "%02x".format(it) }
        }.toSet()
    }

    fun launchApkInstaller(context: Context, apkFile: File): InstallLaunchResult {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !context.packageManager.canRequestPackageInstalls()
        ) {
            val settingsIntent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}")
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(settingsIntent)
            return InstallLaunchResult.NeedsUnknownSourcesPermission
        }

        val apkUri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            apkFile
        )

        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(apkUri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(installIntent)
        return InstallLaunchResult.InstallerOpened
    }

    private fun fetchLatestRelease(repo: String): GitHubReleaseDto? {
        val latestUrl = "https://api.github.com/repos/$repo/releases/latest"
        val (code, body) = executeGet(latestUrl)
        if (code == 200 && body.isNotBlank()) {
            return json.decodeFromString<GitHubReleaseDto>(body)
        }
        if (code == 404) {
            val listUrl = "https://api.github.com/repos/$repo/releases?per_page=1"
            val (listCode, listBody) = executeGet(listUrl)
            if (listCode == 200 && listBody.isNotBlank()) {
                return json.decodeFromString<List<GitHubReleaseDto>>(listBody).firstOrNull()
            }
            return null
        }
        throw IOException("GitHub API вернул HTTP $code")
    }

    private fun executeGet(urlString: String): Pair<Int, String> {
        val conn = openTrustedConnectionFollowingRedirects(urlString)
        return try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            code to text
        } finally {
            conn.disconnect()
        }
    }

    private fun openTrustedConnectionFollowingRedirects(startUrl: String, maxRedirects: Int = 5): HttpURLConnection {
        var currentUrl = startUrl
        repeat(maxRedirects) {
            if (!isTrustedGitHubHttpsUrl(currentUrl)) {
                throw SecurityException("Заблокировано перенаправление на недоверенный хост")
            }
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = 60_000
                instanceFollowRedirects = false
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "VideoLoader-Android/${BuildConfig.VERSION_NAME}")
            }
            val code = conn.responseCode
            if (code in 300..399) {
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (location.isNullOrBlank()) {
                    throw IOException("Пустой redirect Location при скачивании")
                }
                currentUrl = URL(URL(currentUrl), location).toString()
            } else {
                return conn
            }
        }
        throw IOException("Слишком много перенаправлений при скачивании")
    }
}

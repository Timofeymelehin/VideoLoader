package com.videoloader.app.updater

import android.content.Context
import android.content.Intent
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
import java.net.URL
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
    val apkSizeBytes: Long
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

    suspend fun checkForUpdate(
        repo: String = BuildConfig.GITHUB_REPO,
        currentVersionName: String = BuildConfig.VERSION_NAME,
        currentVersionCode: Int = BuildConfig.VERSION_CODE
    ): UpdateCheckResult = withContext(Dispatchers.IO) {
        val release = fetchLatestRelease(repo)
            ?: return@withContext UpdateCheckResult.UpToDate(currentVersionName, null)

        val apkAsset = release.assets.firstOrNull {
            it.name.endsWith(".apk", ignoreCase = true) && it.browserDownloadUrl.isNotBlank()
        } ?: return@withContext UpdateCheckResult.UpToDate(currentVersionName, release.tagName)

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
                    apkSizeBytes = apkAsset.size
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
        val updatesDir = File(context.cacheDir, "updates").apply {
            deleteRecursively()
            mkdirs()
        }
        val safeName = updateInfo.apkFileName
            .replace(Regex("""[^A-Za-z0-9._-]"""), "_")
            .ifBlank { "VideoLoader-update.apk" }
        val targetFile = File(updatesDir, safeName)

        val connection = openConnectionFollowingRedirects(updateInfo.apkDownloadUrl)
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

            onProgress(100f)
            targetFile
        } catch (e: Exception) {
            targetFile.delete()
            throw e
        } finally {
            connection.disconnect()
        }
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
            // Fallback: check releases list (in case only prereleases exist or no release yet)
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
        val conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            instanceFollowRedirects = true
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "VideoLoader-Android/${BuildConfig.VERSION_NAME}")
        }
        return try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            code to text
        } finally {
            conn.disconnect()
        }
    }

    private fun openConnectionFollowingRedirects(startUrl: String, maxRedirects: Int = 5): HttpURLConnection {
        var currentUrl = startUrl
        repeat(maxRedirects) {
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = 60_000
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", "VideoLoader-Android/${BuildConfig.VERSION_NAME}")
            }
            val code = conn.responseCode
            if (code in 300..399) {
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (location.isNullOrBlank()) {
                    throw IOException("Пустой redirect Location при скачивании APK")
                }
                currentUrl = URL(URL(currentUrl), location).toString()
            } else {
                return conn
            }
        }
        throw IOException("Слишком много перенаправлений при скачивании APK")
    }
}

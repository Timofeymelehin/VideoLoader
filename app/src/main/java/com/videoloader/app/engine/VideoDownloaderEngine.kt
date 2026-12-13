package com.videoloader.app.engine

import android.content.Context
import com.videoloader.app.data.MediaStorageManager
import com.videoloader.app.domain.PlatformDetector
import com.videoloader.app.model.DownloadQuality
import com.videoloader.app.model.DownloadedItem
import com.videoloader.app.model.VideoPlatform
import com.videoloader.app.model.VideoPreview
import com.yausername.aria2c.Aria2c
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.UUID

class VideoDownloaderEngine(private val appContext: Context) {

    private val initMutex = Mutex()
    private val updateMutex = Mutex()

    @Volatile
    private var initialized = false

    @Volatile
    private var aria2cReady = false

    @Volatile
    private var updatedThisSession = false

    suspend fun ensureInitialized() {
        if (initialized) return
        initMutex.withLock {
            if (initialized) return
            withContext(Dispatchers.IO) {
                YoutubeDL.getInstance().init(appContext)
                FFmpeg.getInstance().init(appContext)
                aria2cReady = runCatching {
                    Aria2c.getInstance().init(appContext)
                    true
                }.getOrDefault(false)
                initialized = true
            }
        }
    }

    /**
     * Auto-updates yt-dlp to the latest NIGHTLY build (once per 12h) to prevent HTTP 403
     * caused by outdated bundled extractors.
     */
    suspend fun autoUpdateIfStale() {
        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val lastUpdated = prefs.getLong(KEY_LAST_UPDATE_MS, 0L)
        val twelveHoursMs = 12L * 60L * 60L * 1000L
        if (System.currentTimeMillis() - lastUpdated < twelveHoursMs) return

        runCatching {
            updateEngineInternal(force = false)
            prefs.edit().putLong(KEY_LAST_UPDATE_MS, System.currentTimeMillis()).apply()
        }
    }

    /**
     * Fetches preview metadata. Uses direct HTTP oEmbed/OpenGraph first (~0.2-0.5s),
     * falling back to yt-dlp only when needed.
     */
    suspend fun fetchVideoInfo(rawUrl: String): VideoPreview = withContext(Dispatchers.IO) {
        val url = PlatformDetector.extractUrl(rawUrl)
            ?: throw IllegalArgumentException("Некорректная ссылка")
        val platform = PlatformDetector.detectPlatform(url)

        // 1. Instant HTTP preview (~0.2-0.5s) without launching Python/yt-dlp
        FastPreviewFetcher.tryFetch(url)?.let { return@withContext it }

        // 2. Fallback to yt-dlp metadata extraction
        ensureInitialized()
        val profiles = buildRequestProfiles(platform, turboEnabled = false)
        var lastError: Exception? = null

        for ((index, profile) in profiles.withIndex()) {
            try {
                val request = buildBaseRequest(url, platform, profile).apply {
                    addOption("--no-check-formats")
                }
                val info = YoutubeDL.getInstance().getInfo(request)
                val title = info.title?.takeIf { it.isNotBlank() } ?: "Видео (${platform.displayName})"
                val uploader = info.uploader?.takeIf { it.isNotBlank() } ?: platform.displayName
                val duration = info.duration.toLong().coerceAtLeast(0L)

                return@withContext VideoPreview(
                    url = url,
                    title = title,
                    uploader = uploader,
                    durationSeconds = duration,
                    thumbnailUrl = info.thumbnail,
                    platform = platform,
                    extractor = info.extractor ?: platform.displayName
                )
            } catch (e: Exception) {
                lastError = e
                if (isHttp403OrExtractorError(e) && !updatedThisSession && index == 0) {
                    runCatching { updateEngineInternal(force = true) }
                }
                if (!isRetryableError(e)) break
            }
        }

        throw lastError ?: IOException("Не удалось получить информацию о видео")
    }

    suspend fun downloadVideo(
        rawUrl: String,
        quality: DownloadQuality,
        knownPreview: VideoPreview?,
        turboEnabled: Boolean,
        processId: String,
        onProgress: (progressPercent: Float, etaSeconds: Long, statusLine: String) -> Unit
    ): DownloadedItem = withContext(Dispatchers.IO) {
        val url = PlatformDetector.extractUrl(rawUrl)
            ?: throw IllegalArgumentException("Некорректная ссылка")
        val platform = PlatformDetector.detectPlatform(url)

        // Start fast preview lookup in parallel so we NEVER block download startup
        coroutineScope {
            val fastPreviewDeferred = if (knownPreview?.url == url) {
                null
            } else {
                async { FastPreviewFetcher.tryFetch(url) }
            }

            onProgress(-1f, 0L, "Запуск загрузки (${platform.displayName})...")
            ensureInitialized()

            val stagingDir = File(appContext.cacheDir, "dl_$processId").apply {
                deleteRecursively()
                mkdirs()
            }

            val profiles = buildRequestProfiles(platform, turboEnabled = turboEnabled && aria2cReady)
            var lastError: Exception? = null
            var succeeded = false
            var printedTitle: String? = null

            try {
                for ((index, profile) in profiles.withIndex()) {
                    stagingDir.listFiles()?.forEach { it.deleteRecursively() }

                    if (index > 0) {
                        onProgress(-1f, 0L, "Обход ограничения (способ ${index + 1}/${profiles.size})...")
                    }

                    try {
                        val request = buildDownloadRequest(
                            url = url,
                            platform = platform,
                            profile = profile,
                            quality = quality,
                            stagingDir = stagingDir
                        )

                        YoutubeDL.getInstance().execute(request, processId) { progress, etaInSeconds, line ->
                            if (line.startsWith(TITLE_PREFIX)) {
                                val parsed = line.removePrefix(TITLE_PREFIX).trim()
                                if (parsed.isNotEmpty() && parsed != "NA") {
                                    printedTitle = parsed
                                }
                            } else {
                                onProgress(progress, etaInSeconds, line)
                            }
                        }
                        succeeded = true
                        break
                    } catch (e: InterruptedException) {
                        throw e
                    } catch (e: Exception) {
                        lastError = e
                        if (isCancelledError(e)) throw e

                        if (isHttp403OrExtractorError(e) && !updatedThisSession) {
                            onProgress(-1f, 0L, "Обновляю движок yt-dlp для обхода 403...")
                            runCatching { updateEngineInternal(force = true) }
                        }

                        if (!isRetryableError(e)) break
                    }
                }

                if (!succeeded) {
                    throw lastError ?: IOException("Ошибка загрузки видео")
                }

                val downloadedFile = stagingDir.listFiles()
                    ?.filter { file ->
                        file.isFile &&
                            file.length() > 0L &&
                            !file.name.endsWith(".part") &&
                            !file.name.endsWith(".ytdl") &&
                            !file.name.endsWith(".aria2") &&
                            !file.name.endsWith(".temp")
                    }
                    ?.maxByOrNull { it.length() }
                    ?: throw IOException("Не удалось найти итоговый файл после загрузки")

                onProgress(100f, 0L, "Сохранение в память телефона...")

                val preview = knownPreview?.takeIf { it.url == url }
                    ?: runCatching { fastPreviewDeferred?.await() }.getOrNull()

                val resolvedTitle = printedTitle
                    ?: preview?.title
                    ?: "Видео_${platform.shortName}_${System.currentTimeMillis()}"

                val saved = MediaStorageManager.saveToPhoneStorage(
                    context = appContext,
                    sourceFile = downloadedFile,
                    desiredTitle = resolvedTitle,
                    isAudioOnly = quality.isAudioOnly
                )

                DownloadedItem(
                    id = UUID.randomUUID().toString(),
                    title = resolvedTitle,
                    platformName = platform.displayName,
                    qualityLabel = quality.label,
                    isAudioOnly = quality.isAudioOnly,
                    fileName = saved.fileName,
                    contentUri = saved.contentUri.toString(),
                    displayLocation = saved.displayLocation,
                    fileSizeBytes = saved.fileSizeBytes,
                    savedAtMillis = System.currentTimeMillis(),
                    sourceUrl = url,
                    thumbnailUrl = preview?.thumbnailUrl
                )
            } finally {
                fastPreviewDeferred?.cancel()
                stagingDir.deleteRecursively()
            }
        }
    }

    fun cancelDownload(processId: String): Boolean {
        return runCatching {
            YoutubeDL.getInstance().destroyProcessById(processId)
        }.getOrDefault(false)
    }

    suspend fun updateEngine(): String = withContext(Dispatchers.IO) {
        ensureInitialized()
        val status = updateEngineInternal(force = true)
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putLong(KEY_LAST_UPDATE_MS, System.currentTimeMillis())
            .apply()

        when (status) {
            YoutubeDL.UpdateStatus.DONE -> "Движок yt-dlp (Nightly) успешно обновлён"
            YoutubeDL.UpdateStatus.ALREADY_UP_TO_DATE -> "У вас уже самая свежая версия yt-dlp"
            null -> "Не удалось проверить обновления"
        }
    }

    private suspend fun updateEngineInternal(force: Boolean): YoutubeDL.UpdateStatus? {
        return updateMutex.withLock {
            if (updatedThisSession && !force) return@withLock YoutubeDL.UpdateStatus.ALREADY_UP_TO_DATE
            val nightlyResult = runCatching {
                YoutubeDL.getInstance().updateYoutubeDL(
                    appContext,
                    YoutubeDL.UpdateChannel.NIGHTLY
                )
            }
            val status = nightlyResult.getOrElse {
                YoutubeDL.getInstance().updateYoutubeDL(
                    appContext,
                    YoutubeDL.UpdateChannel.STABLE
                )
            }
            updatedThisSession = true
            status
        }
    }

    private data class RequestProfile(
        val name: String,
        val youtubePlayerClients: String? = null,
        val forceIpv4: Boolean = true,
        val useAria2c: Boolean = false,
        val concurrentFragments: Int = 1,
        val disableCache: Boolean = false,
        val useFallbackFormat: Boolean = false,
        val extraReferer: String? = null
    )

    private fun buildRequestProfiles(platform: VideoPlatform, turboEnabled: Boolean): List<RequestProfile> {
        val fastFragments = if (turboEnabled) 6 else 3
        return when (platform) {
            VideoPlatform.YOUTUBE -> listOf(
                // Attempt 1: single fast client + Aria2c + cached player JS
                RequestProfile(
                    name = "youtube_fast_vr",
                    youtubePlayerClients = "android_vr",
                    forceIpv4 = true,
                    useAria2c = turboEnabled,
                    concurrentFragments = fastFragments,
                    disableCache = false
                ),
                // Attempt 2: fallback client without Aria2c + fresh cache
                RequestProfile(
                    name = "youtube_tv_mweb",
                    youtubePlayerClients = "tv,mweb",
                    forceIpv4 = true,
                    useAria2c = false,
                    concurrentFragments = 2,
                    disableCache = true
                ),
                // Attempt 3: sdkless/embedded safe mode
                RequestProfile(
                    name = "youtube_android_sdkless",
                    youtubePlayerClients = "android_sdkless,web_embedded",
                    forceIpv4 = true,
                    useAria2c = false,
                    concurrentFragments = 1,
                    disableCache = true,
                    useFallbackFormat = true
                )
            )

            VideoPlatform.VK -> listOf(
                RequestProfile(
                    name = "vk_fast",
                    forceIpv4 = true,
                    useAria2c = turboEnabled,
                    concurrentFragments = fastFragments,
                    disableCache = false,
                    extraReferer = "https://vk.com/"
                ),
                RequestProfile(
                    name = "vk_safe",
                    forceIpv4 = false,
                    useAria2c = false,
                    concurrentFragments = 1,
                    disableCache = true,
                    useFallbackFormat = true,
                    extraReferer = "https://vkvideo.ru/"
                )
            )

            VideoPlatform.OK -> listOf(
                RequestProfile(
                    name = "ok_fast",
                    forceIpv4 = true,
                    useAria2c = turboEnabled,
                    concurrentFragments = fastFragments,
                    disableCache = false,
                    extraReferer = "https://ok.ru/"
                ),
                RequestProfile(
                    name = "ok_safe",
                    forceIpv4 = false,
                    useAria2c = false,
                    concurrentFragments = 1,
                    disableCache = true,
                    useFallbackFormat = true,
                    extraReferer = "https://m.ok.ru/"
                )
            )

            VideoPlatform.RUTUBE -> listOf(
                RequestProfile(
                    name = "rutube_fast",
                    forceIpv4 = true,
                    useAria2c = turboEnabled,
                    concurrentFragments = fastFragments,
                    disableCache = false,
                    extraReferer = "https://rutube.ru/"
                ),
                RequestProfile(
                    name = "rutube_safe",
                    forceIpv4 = false,
                    useAria2c = false,
                    concurrentFragments = 1,
                    disableCache = true,
                    useFallbackFormat = true,
                    extraReferer = "https://rutube.ru/"
                )
            )

            VideoPlatform.OTHER -> listOf(
                RequestProfile(
                    name = "generic_fast",
                    forceIpv4 = true,
                    useAria2c = turboEnabled,
                    concurrentFragments = fastFragments,
                    disableCache = false
                ),
                RequestProfile(
                    name = "generic_safe",
                    forceIpv4 = false,
                    useAria2c = false,
                    concurrentFragments = 1,
                    disableCache = true,
                    useFallbackFormat = true
                )
            )
        }
    }

    private fun buildBaseRequest(
        url: String,
        platform: VideoPlatform,
        profile: RequestProfile
    ): YoutubeDLRequest {
        return YoutubeDLRequest(url).apply {
            addOption("--no-playlist")
            addOption("--geo-bypass")
            addOption("--no-check-certificates")
            addOption("--socket-timeout", "20")
            addOption("--user-agent", CHROME_USER_AGENT)

            if (profile.disableCache) {
                addOption("--no-cache-dir")
            }

            if (profile.forceIpv4) {
                addOption("--force-ipv4")
            }

            if (profile.extraReferer != null) {
                addOption("--referer", profile.extraReferer)
            }

            if (platform == VideoPlatform.YOUTUBE && !profile.youtubePlayerClients.isNullOrBlank()) {
                addOption("--extractor-args", "youtube:player_client=${profile.youtubePlayerClients}")
            }

            val cookiesFile = CookieStorageManager.getCookiesFile(appContext)
            if (cookiesFile.exists() && cookiesFile.length() > 64L) {
                addOption("--cookies", cookiesFile.absolutePath)
            }
        }
    }

    private fun buildDownloadRequest(
        url: String,
        platform: VideoPlatform,
        profile: RequestProfile,
        quality: DownloadQuality,
        stagingDir: File
    ): YoutubeDLRequest {
        return buildBaseRequest(url, platform, profile).apply {
            addOption("-o", File(stagingDir, "media.%(ext)s").absolutePath)
            addOption("--no-simulate")
            addOption("--print", "before_dl:$TITLE_PREFIX%(title)s")
            addOption("--no-mtime")
            addOption("--retries", "4")
            addOption("--fragment-retries", "4")
            addOption("--concurrent-fragments", profile.concurrentFragments.toString())

            if (profile.useAria2c) {
                // Accelerate direct HTTP/HTTPS downloads with 8 parallel connections;
                // HLS/DASH streams automatically stay on native yt-dlp with --concurrent-fragments 6.
                addOption("--downloader", "http,https:libaria2c.so")
                addOption(
                    "--downloader-args",
                    "aria2c:-x 8 -s 8 -k 1M --file-allocation=none --summary-interval=1"
                )
            }

            val selector = if (profile.useFallbackFormat) {
                if (quality.isAudioOnly) "bestaudio/best" else "best[ext=mp4]/best"
            } else {
                quality.formatSelector
            }
            addOption("-f", selector)

            if (quality.isAudioOnly) {
                addOption("-x")
                addOption("--audio-format", "mp3")
                addOption("--audio-quality", "0")
            } else {
                addOption("--merge-output-format", "mp4")
                addOption("--postprocessor-args", "Merger:-c copy -movflags +faststart")
            }
        }
    }

    private fun isHttp403OrExtractorError(e: Exception): Boolean {
        val msg = e.message.orEmpty()
        return msg.contains("403", ignoreCase = true) ||
            msg.contains("Forbidden", ignoreCase = true) ||
            msg.contains("Sign in to confirm", ignoreCase = true) ||
            msg.contains("nsig", ignoreCase = true) ||
            msg.contains("SABR", ignoreCase = true) ||
            msg.contains("Requested format is not available", ignoreCase = true)
    }

    private fun isRetryableError(e: Exception): Boolean {
        if (isCancelledError(e)) return false
        val msg = e.message.orEmpty()
        if (msg.contains("Unsupported URL", ignoreCase = true)) return false
        if (msg.contains("Video unavailable", ignoreCase = true)) return false
        if (msg.contains("Unable to resolve host", ignoreCase = true)) return false
        return true
    }

    private fun isCancelledError(e: Exception): Boolean {
        val msg = e.message.orEmpty()
        return msg.contains("destroyed", ignoreCase = true) ||
            msg.contains("interrupted", ignoreCase = true) ||
            msg.contains("SIGTERM", ignoreCase = true) ||
            msg.contains("SIGKILL", ignoreCase = true)
    }

    companion object {
        private const val PREFS_NAME = "videoloader_engine_prefs"
        private const val KEY_LAST_UPDATE_MS = "last_ytdlp_update_ms"
        private const val TITLE_PREFIX = "__VL_TITLE__:"
        private const val CHROME_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
    }
}

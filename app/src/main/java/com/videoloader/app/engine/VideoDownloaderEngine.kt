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
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException
import java.net.URI
import java.util.Locale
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
            ?.takeIf { PlatformDetector.isValidHttpUrl(it) }
            ?: throw IllegalArgumentException("Некорректная или небезопасная ссылка")
        val platform = PlatformDetector.detectPlatform(url)

        // 1. Instant HTTP preview (~0.2-0.5s) without launching Python/yt-dlp
        FastPreviewFetcher.tryFetch(url)?.let { return@withContext it }

        // 2. Fallback to fast yt-dlp metadata check (system stack, then --force-ipv4)
        // with a hard 14s total timeout so "Проверить" never hangs.
        val baseProfile = buildRequestProfiles(url, platform, turboEnabled = false).first()
        val fastProfiles = listOf(
            baseProfile.copy(socketTimeoutSeconds = 6, retries = 0, forceIpv4 = false),
            baseProfile.copy(socketTimeoutSeconds = 7, retries = 1, forceIpv4 = true)
        )

        var lastError: Exception? = null
        val fallbackPreview = withTimeoutOrNull(15_000L) {
            ensureInitialized()
            CookieStorageManager.withEphemeralCookiesFile(appContext) { cookiesFile ->
                for (profile in fastProfiles) {
                    try {
                        val request = buildBaseRequest(url, platform, profile, cookiesFile).apply {
                            addOption("--no-check-formats")
                        }
                        val info = YoutubeDL.getInstance().getInfo(request)
                        val title = info.title?.takeIf { it.isNotBlank() } ?: "Видео (${platform.displayName})"
                        val uploader = info.uploader?.takeIf { it.isNotBlank() } ?: platform.displayName
                        val duration = info.duration.toLong().coerceAtLeast(0L)

                        return@withEphemeralCookiesFile VideoPreview(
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
                        if (!isRetryableError(e)) break
                    }
                }
                null
            }
        }

        if (fallbackPreview != null) {
            return@withContext fallbackPreview
        }

        throw lastError ?: IOException(
            "Таймаут подключения к ${platform.displayName} (15с)"
        )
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
            ?.takeIf { PlatformDetector.isValidHttpUrl(it) }
            ?: throw IllegalArgumentException("Некорректная или небезопасная ссылка")
        val platform = PlatformDetector.detectPlatform(url)

        // Start fast preview lookup in parallel so we NEVER block download startup
        coroutineScope {
            val fastPreviewDeferred = if (knownPreview?.url == url) {
                null
            } else {
                async { FastPreviewFetcher.tryFetch(url) }
            }

            if (!initialized) {
                onProgress(-1f, 0L, "Распаковка движка (первый запуск, 10–20 сек)...")
            } else {
                onProgress(-1f, 0L, "Подключение к ${platform.displayName}...")
            }
            ensureInitialized()
            onProgress(-1f, 0L, "Поиск видеопотоков (${platform.displayName})...")

            val stagingDir = File(appContext.cacheDir, "dl_$processId").apply {
                deleteRecursively()
                mkdirs()
            }

            val profiles = buildRequestProfiles(
                url = url,
                platform = platform,
                turboEnabled = turboEnabled && aria2cReady
            )
            var lastError: Exception? = null
            var succeeded = false
            var printedTitle: String? = null
            var actualQualityLabel: String? = null
            var triedEngineUpdate = false

            // For HD presets on YouTube, avoid silently settling for 360p (itag 18) on the first client
            val minDesiredHeight = when (quality) {
                DownloadQuality.P2160, DownloadQuality.P1440, DownloadQuality.P1080, DownloadQuality.BEST -> 720
                DownloadQuality.P720 -> 480
                else -> 0
            }

            try {
                CookieStorageManager.withEphemeralCookiesFile(appContext) { cookiesFile ->
                    suspend fun runProfiles(profileList: List<RequestProfile>) {
                        for ((index, profile) in profileList.withIndex()) {
                            stagingDir.listFiles()?.forEach { it.deleteRecursively() }

                            if (index > 0 || triedEngineUpdate) {
                                onProgress(-1f, 0L, "Повторная попытка (${profile.label})...")
                            }

                            try {
                                val request = buildDownloadRequest(
                                    url = url,
                                    platform = platform,
                                    profile = profile,
                                    quality = quality,
                                    stagingDir = stagingDir,
                                    cookiesFile = cookiesFile
                                )

                                var currentAttemptHeight = 0
                                YoutubeDL.getInstance().execute(request, processId) { progress, etaInSeconds, line ->
                                    runCatching {
                                        val safeLine = line ?: ""
                                        if (safeLine.startsWith(META_PREFIX)) {
                                            val parts = safeLine.removePrefix(META_PREFIX).split("|", limit = 3)
                                            val heightStr = parts.getOrNull(0)?.trim().orEmpty()
                                            val vcodecStr = parts.getOrNull(1)?.trim().orEmpty()
                                            val titleStr = parts.getOrNull(2)?.trim().orEmpty()
                                            if (titleStr.isNotEmpty() && titleStr != "NA") {
                                                printedTitle = titleStr
                                            }
                                            if (!quality.isAudioOnly) {
                                                val h = heightStr.toIntOrNull()
                                                if (h != null && h > 0) {
                                                    currentAttemptHeight = h
                                                    val codecLabel = when {
                                                        vcodecStr.startsWith("av01") -> "AV1"
                                                        vcodecStr.startsWith("vp9") || vcodecStr.startsWith("vp09") -> "VP9"
                                                        vcodecStr.startsWith("avc") || vcodecStr.startsWith("h264") -> "H.264"
                                                        vcodecStr.startsWith("hev") || vcodecStr.startsWith("hvc") -> "HEVC"
                                                        else -> ""
                                                    }
                                                    actualQualityLabel = if (codecLabel.isNotEmpty()) {
                                                        "${h}p $codecLabel"
                                                    } else {
                                                        "${h}p"
                                                    }
                                                }
                                            }
                                        } else {
                                            onProgress(progress, etaInSeconds, safeLine)
                                        }
                                    }
                                }
                                succeeded = true
                                // If YouTube returned a tiny 360p stream for an HD/4K request and we still have
                                // another client to try, continue ONLY if height is known and below minimum.
                                if (platform == VideoPlatform.YOUTUBE &&
                                    !quality.isAudioOnly &&
                                    minDesiredHeight > 0 &&
                                    currentAttemptHeight in 1 until minDesiredHeight &&
                                    index < profileList.lastIndex
                                ) {
                                    onProgress(-1f, 0L, "Получено только ${currentAttemptHeight}p — ищу HD/4K...")
                                    continue
                                }
                                return
                            } catch (e: InterruptedException) {
                                throw e
                            } catch (e: Exception) {
                                lastError = e
                                if (isCancelledError(e)) throw e
                                if (!isRetryableError(e)) return
                            }
                        }
                    }

                    // First pass: try all fast & fallback profiles immediately (no slow update stalling)
                    runProfiles(profiles)

                    // Only if all profiles failed with 403/extractor issue, update yt-dlp once and retry best safe profile
                    val err = lastError
                    if (!succeeded && !updatedThisSession && err != null &&
                        isHttp403OrExtractorError(err)
                    ) {
                        triedEngineUpdate = true
                        onProgress(-1f, 0L, "Обновляю движок yt-dlp...")
                        val updated = runCatching { updateEngineInternal(force = true) }.getOrNull()
                        if (updated == YoutubeDL.UpdateStatus.DONE) {
                            runProfiles(listOf(profiles.first().copy(disableCache = true), profiles.last()))
                        }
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
                    qualityLabel = actualQualityLabel ?: quality.label,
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
        val label: String,
        val youtubePlayerClients: String? = null,
        val useRemoteEjs: Boolean = false,
        val overrideUserAgent: Boolean = false,
        val forceIpv4: Boolean = false,
        val useAria2c: Boolean = false,
        val concurrentFragments: Int = 4,
        val socketTimeoutSeconds: Int = 10,
        val retries: Int = 2,
        val disableCache: Boolean = false,
        val forceMp4Container: Boolean = true,
        val useFallbackFormat: Boolean = false,
        val extraReferer: String? = null
    )

    private fun resolveDynamicReferer(url: String, defaultReferer: String): String {
        val host = runCatching { URI(url).host?.lowercase(Locale.US) }.getOrNull()
        return if (!host.isNullOrBlank()) "https://$host/" else defaultReferer
    }

    private fun buildRequestProfiles(
        url: String,
        platform: VideoPlatform,
        turboEnabled: Boolean
    ): List<RequestProfile> {
        val hlsFragments = if (turboEnabled) 8 else 4
        return when (platform) {
            VideoPlatform.YOUTUBE -> listOf(
                // Attempt 1: Fast native yt-dlp default clients (no blocking GitHub EJS fetch!)
                RequestProfile(
                    label = "YouTube HD/4K",
                    youtubePlayerClients = null,
                    useRemoteEjs = false,
                    overrideUserAgent = false,
                    forceIpv4 = false,
                    useAria2c = false,
                    concurrentFragments = hlsFragments,
                    socketTimeoutSeconds = 10,
                    retries = 1,
                    disableCache = false,
                    forceMp4Container = true
                ),
                // Attempt 2: tv / web_embedded with remote EJS challenge solver (for 4K VP9/AV1)
                RequestProfile(
                    label = "YouTube TV/EJS",
                    youtubePlayerClients = "tv,web_embedded",
                    useRemoteEjs = true,
                    overrideUserAgent = false,
                    forceIpv4 = false,
                    useAria2c = false,
                    concurrentFragments = 4,
                    socketTimeoutSeconds = 12,
                    retries = 2,
                    disableCache = true,
                    forceMp4Container = false
                ),
                // Attempt 3: web / mweb with IPv4
                RequestProfile(
                    label = "YouTube Web/MWeb",
                    youtubePlayerClients = "web,mweb",
                    useRemoteEjs = false,
                    overrideUserAgent = false,
                    forceIpv4 = true,
                    useAria2c = false,
                    concurrentFragments = 4,
                    socketTimeoutSeconds = 12,
                    retries = 2,
                    disableCache = true,
                    forceMp4Container = false
                ),
                // Attempt 4: last-resort android_vr / ios
                RequestProfile(
                    label = "YouTube резервный",
                    youtubePlayerClients = "android_vr,ios",
                    useRemoteEjs = false,
                    overrideUserAgent = false,
                    forceIpv4 = true,
                    useAria2c = false,
                    concurrentFragments = 2,
                    socketTimeoutSeconds = 15,
                    retries = 2,
                    disableCache = true,
                    forceMp4Container = false,
                    useFallbackFormat = true
                )
            )

            VideoPlatform.VK -> {
                val ref = resolveDynamicReferer(url, "https://vk.com/")
                listOf(
                    RequestProfile(
                        label = "VK быстрый",
                        overrideUserAgent = true,
                        forceIpv4 = false,
                        useAria2c = turboEnabled,
                        concurrentFragments = hlsFragments,
                        socketTimeoutSeconds = 12,
                        retries = 2,
                        extraReferer = ref
                    ),
                    RequestProfile(
                        label = "VK резервный",
                        overrideUserAgent = true,
                        forceIpv4 = true,
                        useAria2c = false,
                        concurrentFragments = 4,
                        socketTimeoutSeconds = 18,
                        retries = 3,
                        disableCache = true,
                        forceMp4Container = false,
                        useFallbackFormat = true,
                        extraReferer = "https://vkvideo.ru/"
                    )
                )
            }

            VideoPlatform.OK -> listOf(
                RequestProfile(
                    label = "OK быстрый",
                    overrideUserAgent = true,
                    forceIpv4 = false,
                    useAria2c = turboEnabled,
                    concurrentFragments = hlsFragments,
                    socketTimeoutSeconds = 12,
                    retries = 2,
                    extraReferer = "https://ok.ru/"
                ),
                RequestProfile(
                    label = "OK резервный",
                    overrideUserAgent = true,
                    forceIpv4 = true,
                    useAria2c = false,
                    concurrentFragments = 4,
                    socketTimeoutSeconds = 18,
                    retries = 3,
                    disableCache = true,
                    forceMp4Container = false,
                    useFallbackFormat = true,
                    extraReferer = "https://m.ok.ru/"
                )
            )

            VideoPlatform.RUTUBE -> listOf(
                // RuTube serves HLS (.m3u8) — native yt-dlp with 8 parallel fragments is fastest & most reliable
                RequestProfile(
                    label = "RuTube быстрый",
                    overrideUserAgent = true,
                    forceIpv4 = false,
                    useAria2c = false,
                    concurrentFragments = hlsFragments,
                    socketTimeoutSeconds = 12,
                    retries = 2,
                    extraReferer = "https://rutube.ru/"
                ),
                RequestProfile(
                    label = "RuTube резервный",
                    overrideUserAgent = true,
                    forceIpv4 = true,
                    useAria2c = false,
                    concurrentFragments = 3,
                    socketTimeoutSeconds = 20,
                    retries = 3,
                    disableCache = true,
                    forceMp4Container = false,
                    useFallbackFormat = true,
                    extraReferer = "https://rutube.ru/"
                )
            )

            VideoPlatform.OTHER -> listOf(
                RequestProfile(
                    label = "быстрый",
                    overrideUserAgent = true,
                    forceIpv4 = false,
                    useAria2c = turboEnabled,
                    concurrentFragments = hlsFragments,
                    socketTimeoutSeconds = 12,
                    retries = 2
                ),
                RequestProfile(
                    label = "резервный",
                    overrideUserAgent = true,
                    forceIpv4 = true,
                    useAria2c = false,
                    concurrentFragments = 3,
                    socketTimeoutSeconds = 18,
                    retries = 3,
                    disableCache = true,
                    forceMp4Container = false,
                    useFallbackFormat = true
                )
            )
        }
    }

    private fun buildBaseRequest(
        url: String,
        platform: VideoPlatform,
        profile: RequestProfile,
        cookiesFile: File?
    ): YoutubeDLRequest {
        return YoutubeDLRequest(url).apply {
            addOption("--ignore-config")
            addOption("--no-playlist")
            addOption("--geo-bypass")
            addOption("--socket-timeout", profile.socketTimeoutSeconds.toString())

            if (profile.overrideUserAgent) {
                addOption("--user-agent", CHROME_USER_AGENT)
            }

            if (profile.disableCache) {
                addOption("--no-cache-dir")
            }

            if (profile.forceIpv4) {
                addOption("--force-ipv4")
            }

            if (profile.extraReferer != null) {
                addOption("--referer", profile.extraReferer)
            }

            if (platform == VideoPlatform.YOUTUBE) {
                if (profile.useRemoteEjs) {
                    addOption("--remote-components", "ejs:github")
                }
                if (!profile.youtubePlayerClients.isNullOrBlank()) {
                    addOption("--extractor-args", "youtube:player_client=${profile.youtubePlayerClients}")
                }
            }

            if (cookiesFile != null && cookiesFile.exists() && cookiesFile.length() > 32L) {
                addOption("--cookies", cookiesFile.absolutePath)
            }
        }
    }

    private fun buildDownloadRequest(
        url: String,
        platform: VideoPlatform,
        profile: RequestProfile,
        quality: DownloadQuality,
        stagingDir: File,
        cookiesFile: File?
    ): YoutubeDLRequest {
        return buildBaseRequest(url, platform, profile, cookiesFile).apply {
            addOption("-o", File(stagingDir, "media.%(ext)s").absolutePath)
            addOption("--newline")
            addOption("--progress")
            addOption("--no-check-formats")
            addOption("--no-simulate")
            addOption("--print", "before_dl:$META_PREFIX%(height)s|%(vcodec)s|%(title)s")
            addOption("--no-mtime")
            addOption("--retries", profile.retries.toString())
            addOption("--fragment-retries", profile.retries.toString())
            addOption("--concurrent-fragments", profile.concurrentFragments.toString())
            addOption("--buffer-size", "32K")
            addOption("--http-chunk-size", "10M")

            if (profile.useAria2c) {
                addOption("--downloader", "http,https:libaria2c.so")
                addOption(
                    "--downloader-args",
                    "aria2c:-x 8 -s 8 -k 1M --connect-timeout=8 --timeout=10 --max-tries=2 --retry-wait=1 --file-allocation=none --summary-interval=1"
                )
            }

            // Never fall back to `best[ext=mp4]` first because on YouTube it matches 360p (itag 18)!
            val selector = if (profile.useFallbackFormat) {
                if (quality.isAudioOnly) "bestaudio/best" else "bestvideo+bestaudio/best"
            } else {
                quality.formatSelector
            }
            addOption("-f", selector)

            if (!quality.isAudioOnly && !quality.preferMp4Container) {
                // Prioritize highest resolution, framerate, sharp VP9/AV1 codec, and highest bitrate
                addOption("-S", "res,fps,vcodec:vp9,av01,h264,br")
            }

            if (quality.isAudioOnly) {
                addOption("-x")
                addOption("--audio-format", "mp3")
                addOption("--audio-quality", "0")
            } else if (profile.forceMp4Container && quality.preferMp4Container) {
                addOption("--merge-output-format", "mp4")
            }
            // For 4K/2K/Max (VP9/AV1) and fallback profiles, let yt-dlp automatically pick
            // a compatible container (mp4, webm, or mkv) so FFmpeg never fails on VP9/AV1+Opus.
        }
    }

    private fun isHttp403OrExtractorError(e: Exception): Boolean {
        val msg = e.message.orEmpty()
        return msg.contains("403", ignoreCase = true) ||
            msg.contains("Forbidden", ignoreCase = true) ||
            msg.contains("Sign in to confirm", ignoreCase = true) ||
            msg.contains("nsig", ignoreCase = true) ||
            msg.contains("SABR", ignoreCase = true) ||
            msg.contains("Requested format is not available", ignoreCase = true) ||
            msg.contains("Signature extraction failed", ignoreCase = true)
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
        private const val META_PREFIX = "__VL_META__:"
        private const val CHROME_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
    }
}

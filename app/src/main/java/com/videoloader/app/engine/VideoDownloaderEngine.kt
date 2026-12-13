package com.videoloader.app.engine

import android.content.Context
import com.videoloader.app.data.MediaStorageManager
import com.videoloader.app.domain.PlatformDetector
import com.videoloader.app.model.DownloadQuality
import com.videoloader.app.model.DownloadedItem
import com.videoloader.app.model.VideoPreview
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.UUID

class VideoDownloaderEngine(private val appContext: Context) {

    private val initMutex = Mutex()
    @Volatile
    private var initialized = false

    suspend fun ensureInitialized() {
        if (initialized) return
        initMutex.withLock {
            if (initialized) return
            withContext(Dispatchers.IO) {
                YoutubeDL.getInstance().init(appContext)
                FFmpeg.getInstance().init(appContext)
                initialized = true
            }
        }
    }

    suspend fun fetchVideoInfo(rawUrl: String): VideoPreview = withContext(Dispatchers.IO) {
        ensureInitialized()
        val url = PlatformDetector.extractUrl(rawUrl)
            ?: throw IllegalArgumentException("Некорректная ссылка")

        val request = YoutubeDLRequest(url).apply {
            addOption("--no-playlist")
            addOption("--socket-timeout", "20")
            addOption("--no-check-certificates")
        }

        val info = YoutubeDL.getInstance().getInfo(request)
        val platform = PlatformDetector.detectPlatform(url)
        val title = info.title?.takeIf { it.isNotBlank() } ?: "Видео (${platform.displayName})"
        val uploader = info.uploader?.takeIf { it.isNotBlank() }
            ?: platform.displayName
        val duration = info.duration.toLong().coerceAtLeast(0L)

        VideoPreview(
            url = url,
            title = title,
            uploader = uploader,
            durationSeconds = duration,
            thumbnailUrl = info.thumbnail,
            platform = platform,
            extractor = info.extractor ?: platform.displayName
        )
    }

    suspend fun downloadVideo(
        rawUrl: String,
        quality: DownloadQuality,
        knownPreview: VideoPreview?,
        processId: String,
        onProgress: (progressPercent: Float, etaSeconds: Long, statusLine: String) -> Unit
    ): DownloadedItem = withContext(Dispatchers.IO) {
        ensureInitialized()
        val url = PlatformDetector.extractUrl(rawUrl)
            ?: throw IllegalArgumentException("Некорректная ссылка")
        val platform = PlatformDetector.detectPlatform(url)

        val preview = knownPreview?.takeIf { it.url == url } ?: runCatching {
            onProgress(-1f, 0L, "Получение информации о видео...")
            fetchVideoInfo(url)
        }.getOrNull()

        val stagingDir = File(appContext.cacheDir, "dl_$processId").apply {
            deleteRecursively()
            mkdirs()
        }

        try {
            val request = YoutubeDLRequest(url).apply {
                addOption("-o", File(stagingDir, "media.%(ext)s").absolutePath)
                addOption("-f", quality.formatSelector)
                addOption("--no-playlist")
                addOption("--no-mtime")
                addOption("--retries", "3")
                addOption("--fragment-retries", "3")
                addOption("--concurrent-fragments", "4")
                addOption("--socket-timeout", "30")
                addOption("--no-check-certificates")

                if (quality.isAudioOnly) {
                    addOption("-x")
                    addOption("--audio-format", "mp3")
                    addOption("--audio-quality", "0")
                } else {
                    addOption("--merge-output-format", "mp4")
                }
            }

            YoutubeDL.getInstance().execute(request, processId) { progress, etaInSeconds, line ->
                onProgress(progress, etaInSeconds, line)
            }

            val downloadedFile = stagingDir.listFiles()
                ?.filter { file ->
                    file.isFile &&
                        file.length() > 0L &&
                        !file.name.endsWith(".part") &&
                        !file.name.endsWith(".ytdl") &&
                        !file.name.endsWith(".temp")
                }
                ?.maxByOrNull { it.length() }
                ?: throw IOException("Не удалось найти итоговый файл после загрузки")

            onProgress(100f, 0L, "Сохранение в память телефона...")

            val resolvedTitle = preview?.title ?: "Видео_${platform.shortName}_${System.currentTimeMillis()}"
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
            stagingDir.deleteRecursively()
        }
    }

    fun cancelDownload(processId: String): Boolean {
        return runCatching {
            YoutubeDL.getInstance().destroyProcessById(processId)
        }.getOrDefault(false)
    }

    suspend fun updateEngine(): String = withContext(Dispatchers.IO) {
        ensureInitialized()
        val status = YoutubeDL.getInstance().updateYoutubeDL(
            appContext,
            YoutubeDL.UpdateChannel.STABLE
        )
        when (status) {
            YoutubeDL.UpdateStatus.DONE -> "Движок yt-dlp успешно обновлён"
            YoutubeDL.UpdateStatus.ALREADY_UP_TO_DATE -> "У вас уже последняя версия yt-dlp"
            null -> "Не удалось проверить обновления"
        }
    }
}

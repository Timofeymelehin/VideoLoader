package com.videoloader.app.model

import kotlinx.serialization.Serializable

enum class VideoPlatform(
    val displayName: String,
    val shortName: String,
    val colorHex: Long
) {
    YOUTUBE("YouTube", "YT", 0xFFFF0000),
    VK("VK Видео", "VK", 0xFF0077FF),
    OK("Одноклассники", "OK", 0xFFEE8208),
    RUTUBE("RuTube", "RT", 0xFF00A8E8),
    OTHER("Другой сайт", "WEB", 0xFF6366F1);

    companion object {
        val primaryPlatforms: List<VideoPlatform> = listOf(YOUTUBE, VK, OK, RUTUBE)
    }
}

enum class DownloadQuality(
    val label: String,
    val subtitle: String,
    val isAudioOnly: Boolean,
    val preferMp4Container: Boolean,
    val formatSelector: String
) {
    BEST(
        label = "Макс.",
        subtitle = "Настоящий макс. (до 4K/8K)",
        isAudioOnly = false,
        preferMp4Container = false,
        formatSelector = "bestvideo+bestaudio[acodec^=mp4a]/bestvideo+bestaudio/best"
    ),
    P2160(
        label = "4K",
        subtitle = "Ultra HD 2160p (VP9/AV1)",
        isAudioOnly = false,
        preferMp4Container = false,
        formatSelector = "bestvideo[height<=2160]+bestaudio[acodec^=mp4a]/bestvideo[height<=2160]+bestaudio/best[height<=2160]/best"
    ),
    P1440(
        label = "2K",
        subtitle = "Quad HD 1440p (VP9/AV1)",
        isAudioOnly = false,
        preferMp4Container = false,
        formatSelector = "bestvideo[height<=1440]+bestaudio[acodec^=mp4a]/bestvideo[height<=1440]+bestaudio/best[height<=1440]/best"
    ),
    P1080(
        label = "1080p",
        subtitle = "Full HD (MP4)",
        isAudioOnly = false,
        preferMp4Container = true,
        formatSelector = "bestvideo[height<=1080][vcodec^=avc1]+bestaudio[acodec^=mp4a]/bestvideo[height<=1080][ext=mp4]+bestaudio[ext=m4a]/best[height<=1080][ext=mp4]/bestvideo[height<=1080]+bestaudio/best[height<=1080]/best"
    ),
    P720(
        label = "720p",
        subtitle = "HD (MP4)",
        isAudioOnly = false,
        preferMp4Container = true,
        formatSelector = "bestvideo[height<=720][vcodec^=avc1]+bestaudio[acodec^=mp4a]/best[height<=720][ext=mp4]/bestvideo[height<=720][ext=mp4]+bestaudio[ext=m4a]/bestvideo[height<=720]+bestaudio/best[height<=720]/best"
    ),
    P480(
        label = "480p",
        subtitle = "Среднее (MP4)",
        isAudioOnly = false,
        preferMp4Container = true,
        formatSelector = "best[height<=480][ext=mp4]/bestvideo[height<=480][vcodec^=avc1]+bestaudio[acodec^=mp4a]/bestvideo[height<=480]+bestaudio/best[height<=480]/best"
    ),
    P360(
        label = "360p",
        subtitle = "Эконом (MP4)",
        isAudioOnly = false,
        preferMp4Container = true,
        formatSelector = "best[height<=360][ext=mp4]/bestvideo[height<=360][vcodec^=avc1]+bestaudio[acodec^=mp4a]/bestvideo[height<=360]+bestaudio/best[height<=360]/best"
    ),
    AUDIO_MP3(
        label = "MP3",
        subtitle = "Только аудио",
        isAudioOnly = true,
        preferMp4Container = false,
        formatSelector = "bestaudio[ext=m4a]/bestaudio/best"
    )
}

data class VideoPreview(
    val url: String,
    val title: String,
    val uploader: String,
    val durationSeconds: Long,
    val thumbnailUrl: String?,
    val platform: VideoPlatform,
    val extractor: String
)

@Serializable
data class DownloadedItem(
    val id: String,
    val title: String,
    val platformName: String,
    val qualityLabel: String,
    val isAudioOnly: Boolean,
    val fileName: String,
    val contentUri: String,
    val displayLocation: String,
    val fileSizeBytes: Long,
    val savedAtMillis: Long,
    val sourceUrl: String,
    val thumbnailUrl: String? = null
)

package com.videoloader.app.engine

import com.videoloader.app.domain.PlatformDetector

data class ParsedProgress(
    val progressPercent: Float,
    val etaSeconds: Long,
    val statusText: String
)

/**
 * Parses live progress, transfer speed, and ETA from both yt-dlp native output
 * and aria2c multi-connection output lines.
 */
object ProgressParser {

    private val ariaPercentRegex = Regex("""\((\d{1,3})%\)""")
    private val ariaSpeedRegex = Regex("""DL:([0-9.]+[KMG]?i?B)""")
    private val ariaEtaRegex = Regex("""ETA:([0-9hms]+)""")
    private val ytdlpSpeedRegex = Regex("""at\s+([0-9.]+[KMG]?i?B/s)""")

    fun parse(rawProgress: Float, rawEtaSeconds: Long, rawLine: String): ParsedProgress {
        val trimmed = rawLine.trim()

        // Custom status messages emitted by our engine
        if (trimmed.startsWith("Получение") ||
            trimmed.startsWith("Сохранение") ||
            trimmed.startsWith("Обход") ||
            trimmed.startsWith("Обновляю") ||
            trimmed.startsWith("Запуск") ||
            trimmed.startsWith("Повторная")
        ) {
            return ParsedProgress(rawProgress, rawEtaSeconds, trimmed)
        }

        if (trimmed.contains("[Merger]", ignoreCase = true) ||
            trimmed.contains("[ExtractAudio]", ignoreCase = true) ||
            trimmed.contains("ffmpeg", ignoreCase = true)
        ) {
            return ParsedProgress(99f, 0L, "Быстрая склейка файла (FFmpeg)...")
        }

        // Parse aria2c live status line: [#abc 12MiB/40MiB(30%) CN:8 DL:5.4MiB ETA:5s]
        if (trimmed.contains("DL:") || (trimmed.startsWith("[#") && trimmed.contains("%)"))) {
            val pct = ariaPercentRegex.find(trimmed)?.groupValues?.getOrNull(1)?.toFloatOrNull()
                ?: rawProgress
            val speed = ariaSpeedRegex.find(trimmed)?.groupValues?.getOrNull(1)?.let { "$it/s" }
            val etaStr = ariaEtaRegex.find(trimmed)?.groupValues?.getOrNull(1)

            val parts = mutableListOf<String>()
            if (pct >= 0f) parts += "Турбо-загрузка: ${pct.toInt()}%" else parts += "Турбо-загрузка..."
            if (speed != null) parts += speed
            if (etaStr != null) parts += "осталось ~$etaStr"

            return ParsedProgress(
                progressPercent = pct,
                etaSeconds = rawEtaSeconds,
                statusText = parts.joinToString(" • ")
            )
        }

        // Standard yt-dlp download progress
        if (rawProgress in 0f..100f) {
            val speed = ytdlpSpeedRegex.find(trimmed)?.groupValues?.getOrNull(1)
            val parts = mutableListOf("Скачивание: ${rawProgress.toInt()}%")
            if (speed != null) parts += speed
            if (rawEtaSeconds > 0L) parts += "осталось ~${PlatformDetector.formatDuration(rawEtaSeconds)}"
            return ParsedProgress(
                progressPercent = rawProgress,
                etaSeconds = rawEtaSeconds,
                statusText = parts.joinToString(" • ")
            )
        }

        return ParsedProgress(rawProgress, rawEtaSeconds, "Подготовка потоков...")
    }
}

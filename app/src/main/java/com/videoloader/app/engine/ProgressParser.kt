package com.videoloader.app.engine

import com.videoloader.app.domain.PlatformDetector

data class ParsedProgress(
    val progressPercent: Float,
    val etaSeconds: Long,
    val statusText: String
)

/**
 * Parses live progress, transfer speed, and ETA from both yt-dlp native output
 * (including HLS fragment counters) and aria2c multi-connection output lines.
 */
object ProgressParser {

    private val ariaPercentRegex = Regex("""\((\d{1,3})%\)""")
    private val ariaSpeedRegex = Regex("""DL:([0-9.]+[KMG]?i?B)""")
    private val ariaEtaRegex = Regex("""ETA:([0-9hms]+)""")
    private val ytdlpPercentRegex = Regex("""\[download\]\s+(\d{1,3}(?:\.\d+)?)%""")
    private val ytdlpSpeedRegex = Regex("""at\s+([0-9.]+[KMG]?i?B/s)""")
    private val ytdlpEtaRegex = Regex("""ETA\s+(\d{1,2}:\d{2}(?::\d{2})?)""")
    private val ytdlpFragRegex = Regex("""\(frag\s+(\d+)/(\d+)\)""")

    fun parse(rawProgress: Float, rawEtaSeconds: Long, rawLine: String): ParsedProgress {
        val trimmed = rawLine.trim()

        // Custom status messages emitted by our engine
        if (trimmed.startsWith("Получение") ||
            trimmed.startsWith("Сохранение") ||
            trimmed.startsWith("Обход") ||
            trimmed.startsWith("Обновляю") ||
            trimmed.startsWith("Запуск") ||
            trimmed.startsWith("Повторная") ||
            trimmed.startsWith("Распаковка") ||
            trimmed.startsWith("Подключение") ||
            trimmed.startsWith("Поиск") ||
            trimmed.startsWith("Получено")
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
                progressPercent = pct.coerceAtMost(100f),
                etaSeconds = rawEtaSeconds,
                statusText = parts.joinToString(" • ")
            )
        }

        // Extract percentage from line itself as well (fallback when rawProgress is -1f)
        val linePct = ytdlpPercentRegex.find(trimmed)?.groupValues?.getOrNull(1)?.toFloatOrNull()
        val fragPct = ytdlpFragRegex.find(trimmed)?.let { match ->
            val current = match.groupValues[1].toFloatOrNull() ?: return@let null
            val total = match.groupValues[2].toFloatOrNull() ?: return@let null
            if (total > 0f) (current / total) * 100f else null
        }

        val resolvedPct = when {
            rawProgress in 0f..100f -> rawProgress
            linePct != null && linePct in 0f..100f -> linePct
            fragPct != null && fragPct in 0f..100f -> fragPct
            else -> -1f
        }

        if (resolvedPct in 0f..100f) {
            val speed = ytdlpSpeedRegex.find(trimmed)?.groupValues?.getOrNull(1)
            val etaStr = if (rawEtaSeconds > 0L) {
                PlatformDetector.formatDuration(rawEtaSeconds)
            } else {
                ytdlpEtaRegex.find(trimmed)?.groupValues?.getOrNull(1)
            }
            val parts = mutableListOf("Скачивание: ${resolvedPct.toInt()}%")
            if (speed != null) parts += speed
            if (!etaStr.isNullOrBlank()) parts += "осталось ~$etaStr"
            return ParsedProgress(
                progressPercent = resolvedPct,
                etaSeconds = rawEtaSeconds,
                statusText = parts.joinToString(" • ")
            )
        }

        return ParsedProgress(rawProgress, rawEtaSeconds, "Подготовка потоков...")
    }
}

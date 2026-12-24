package com.videoloader.app.domain

import com.videoloader.app.model.VideoPlatform
import java.net.URI
import java.util.Locale

object PlatformDetector {

    private val urlRegex = Regex(
        pattern = """https?://[^\s<>"'\u00AB\u00BB]+""",
        option = RegexOption.IGNORE_CASE
    )

    private val trailingPunctuation = charArrayOf('.', ',', '!', '?', ')', ']', '}', ';', ':')
    private val ipv4Regex = Regex("""^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$""")

    /**
     * Extracts the first HTTP(S) URL from arbitrary text (such as text received via Android Share),
     * upgrading known platforms to HTTPS.
     */
    fun extractUrl(rawInput: String): String? {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) return null
        val match = urlRegex.find(trimmed)?.value ?: return null
        val cleaned = match.trimEnd(*trailingPunctuation)
        return normalizeToHttpsIfSafe(cleaned)
    }

    /**
     * Validates that the URL is a safe public HTTPS URL:
     * - Blocks argument injection (leading '-', control chars, whitespace)
     * - Enforces HTTPS (no cleartext HTTP)
     * - Blocks loopback, private RFC1918, link-local, and local network hosts (SSRF protection)
     */
    fun isValidHttpUrl(url: String): Boolean {
        val trimmed = url.trim()
        if (trimmed.isEmpty() || trimmed.startsWith("-")) return false
        if (trimmed.any { it.isISOControl() || it.isWhitespace() }) return false

        return try {
            val uri = URI(trimmed)
            val scheme = uri.scheme?.lowercase(Locale.US)
            if (scheme != "https") return false
            val host = uri.host?.lowercase(Locale.US)?.trimEnd('.') ?: return false
            if (host.isBlank() || !host.contains('.')) return false
            !isPrivateOrLocalHost(host)
        } catch (_: Exception) {
            false
        }
    }

    internal fun isPrivateOrLocalHost(rawHost: String): Boolean {
        val host = rawHost.lowercase(Locale.US).trim().removePrefix("[").removeSuffix("]")
        if (host.isEmpty()) return true
        if (host == "localhost" ||
            host == "::1" ||
            host == "0.0.0.0" ||
            host.endsWith(".localhost") ||
            host.endsWith(".local") ||
            host.endsWith(".internal") ||
            host.endsWith(".lan")
        ) {
            return true
        }

        // IPv6 private/link-local ranges (fc00::/7, fe80::/10)
        if (host.contains(':')) {
            if (host.startsWith("fc") || host.startsWith("fd") || host.startsWith("fe8") ||
                host.startsWith("fe9") || host.startsWith("fea") || host.startsWith("feb")
            ) {
                return true
            }
        }

        // IPv4 private / loopback / link-local / CGNAT ranges
        val ipMatch = ipv4Regex.matchEntire(host)
        if (ipMatch != null) {
            val a = ipMatch.groupValues[1].toIntOrNull() ?: return true
            val b = ipMatch.groupValues[2].toIntOrNull() ?: return true
            val c = ipMatch.groupValues[3].toIntOrNull() ?: return true
            val d = ipMatch.groupValues[4].toIntOrNull() ?: return true
            if (a > 255 || b > 255 || c > 255 || d > 255) return true
            if (a == 0 || a == 10 || a == 127) return true
            if (a == 169 && b == 254) return true
            if (a == 172 && b in 16..31) return true
            if (a == 192 && b == 168) return true
            if (a == 100 && b in 64..127) return true
        }

        return false
    }

    private fun normalizeToHttpsIfSafe(url: String): String {
        return if (url.startsWith("http://", ignoreCase = true)) {
            "https://" + url.substring(7)
        } else {
            url
        }
    }

    /**
     * Identifies whether the URL belongs to YouTube, VK, Odnoklassniki, RuTube, or another site.
     */
    fun detectPlatform(rawInput: String): VideoPlatform {
        val url = extractUrl(rawInput) ?: rawInput.trim()
        val host = try {
            URI(url).host?.lowercase(Locale.US)?.removePrefix("www.") ?: ""
        } catch (_: Exception) {
            ""
        }

        return when {
            host == "youtu.be" ||
                host == "youtube.com" ||
                host.endsWith(".youtube.com") ||
                host == "youtube-nocookie.com" ||
                host.endsWith(".youtube-nocookie.com") -> VideoPlatform.YOUTUBE

            host == "vk.com" ||
                host.endsWith(".vk.com") ||
                host == "vk.ru" ||
                host.endsWith(".vk.ru") ||
                host == "vkvideo.ru" ||
                host.endsWith(".vkvideo.ru") ||
                host == "vkontakte.ru" ||
                host.endsWith(".vkontakte.ru") -> VideoPlatform.VK

            host == "ok.ru" ||
                host.endsWith(".ok.ru") ||
                host == "odnoklassniki.ru" ||
                host.endsWith(".odnoklassniki.ru") -> VideoPlatform.OK

            host == "rutube.ru" ||
                host.endsWith(".rutube.ru") -> VideoPlatform.RUTUBE

            else -> VideoPlatform.OTHER
        }
    }

    /**
     * Produces a safe, readable file name (preserving Cyrillic and Latin characters).
     */
    fun sanitizeFileName(rawTitle: String, maxLength: Int = 80): String {
        val cleaned = rawTitle
            .replace(Regex("""[\\/:*?"<>|\r\n\t]"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
            .trim('.')

        val fallback = if (cleaned.isEmpty()) "video_${System.currentTimeMillis()}" else cleaned
        return if (fallback.length > maxLength) {
            fallback.take(maxLength).trim().trimEnd('.')
        } else {
            fallback
        }
    }

    fun formatDuration(totalSeconds: Long): String {
        if (totalSeconds <= 0L) return ""
        val hours = totalSeconds / 3600
        val minutes = (totalSeconds % 3600) / 60
        val seconds = totalSeconds % 60
        return if (hours > 0) {
            String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(Locale.US, "%d:%02d", minutes, seconds)
        }
    }

    fun formatFileSize(bytes: Long): String {
        if (bytes <= 0L) return "0 Б"
        val kb = bytes / 1024.0
        val mb = kb / 1024.0
        val gb = mb / 1024.0
        return when {
            gb >= 1.0 -> String.format(Locale.US, "%.2f ГБ", gb)
            mb >= 1.0 -> String.format(Locale.US, "%.1f МБ", mb)
            kb >= 1.0 -> String.format(Locale.US, "%.0f КБ", kb)
            else -> "$bytes Б"
        }
    }
}

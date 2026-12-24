package com.videoloader.app.engine

import com.videoloader.app.domain.PlatformDetector
import com.videoloader.app.model.VideoPlatform
import com.videoloader.app.model.VideoPreview
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

@Serializable
private data class OEmbedResponse(
    val title: String? = null,
    @SerialName("author_name")
    val authorName: String? = null,
    @SerialName("thumbnail_url")
    val thumbnailUrl: String? = null
)

@Serializable
private data class RutubeAuthorDto(
    val name: String? = null
)

@Serializable
private data class RutubeVideoDto(
    val title: String? = null,
    val duration: Long = 0L,
    @SerialName("thumbnail_url")
    val thumbnailUrl: String? = null,
    val author: RutubeAuthorDto? = null
)

/**
 * Fetches lightweight video preview metadata (title, thumbnail, author, duration)
 * directly over HTTP in ~0.2-0.5s instead of spawning a slow Python yt-dlp subprocess.
 */
object FastPreviewFetcher {

    private val json = Json { ignoreUnknownKeys = true }
    private val rutubeIdRegex = Regex("""rutube\.ru/(?:video|shorts|play/embed)/(?:private/)?([a-f0-9]{16,})""", RegexOption.IGNORE_CASE)

    private const val TIMEOUT_MS = 3_500
    private const val MAX_HTML_BYTES = 96 * 1024
    private const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    suspend fun tryFetch(url: String): VideoPreview? = withContext(Dispatchers.IO) {
        if (!PlatformDetector.isValidHttpUrl(url)) return@withContext null
        val platform = PlatformDetector.detectPlatform(url)
        runCatching {
            when (platform) {
                VideoPlatform.YOUTUBE -> fetchYouTubeOEmbed(url)
                VideoPlatform.RUTUBE -> fetchRutubeFast(url)
                VideoPlatform.VK, VideoPlatform.OK, VideoPlatform.OTHER -> fetchOpenGraphPreview(url, platform)
            }
        }.getOrNull()
    }

    private fun fetchYouTubeOEmbed(url: String): VideoPreview? {
        val encoded = URLEncoder.encode(url, "UTF-8")
        val body = httpGetText("https://www.youtube.com/oembed?url=$encoded&format=json") ?: return null
        val dto = json.decodeFromString<OEmbedResponse>(body)
        val title = dto.title?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return VideoPreview(
            url = url,
            title = title,
            uploader = dto.authorName?.takeIf { it.isNotBlank() } ?: VideoPlatform.YOUTUBE.displayName,
            durationSeconds = 0L,
            thumbnailUrl = dto.thumbnailUrl,
            platform = VideoPlatform.YOUTUBE,
            extractor = "youtube-oembed"
        )
    }

    private fun fetchRutubeFast(url: String): VideoPreview? {
        val id = rutubeIdRegex.find(url)?.groupValues?.getOrNull(1)
        if (!id.isNullOrBlank()) {
            val apiBody = httpGetText("https://rutube.ru/api/video/$id/?format=json")
            if (apiBody != null) {
                val dto = runCatching { json.decodeFromString<RutubeVideoDto>(apiBody) }.getOrNull()
                val title = dto?.title?.trim()?.takeIf { it.isNotEmpty() }
                if (title != null) {
                    return VideoPreview(
                        url = url,
                        title = title,
                        uploader = dto.author?.name?.takeIf { it.isNotBlank() } ?: VideoPlatform.RUTUBE.displayName,
                        durationSeconds = dto.duration.coerceAtLeast(0L),
                        thumbnailUrl = dto.thumbnailUrl,
                        platform = VideoPlatform.RUTUBE,
                        extractor = "rutube-api"
                    )
                }
            }
        }

        val encoded = URLEncoder.encode(url, "UTF-8")
        val oembedBody = httpGetText("https://rutube.ru/api/oembed/?url=$encoded&format=json") ?: return null
        val dto = json.decodeFromString<OEmbedResponse>(oembedBody)
        val title = dto.title?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return VideoPreview(
            url = url,
            title = title,
            uploader = dto.authorName?.takeIf { it.isNotBlank() } ?: VideoPlatform.RUTUBE.displayName,
            durationSeconds = 0L,
            thumbnailUrl = dto.thumbnailUrl,
            platform = VideoPlatform.RUTUBE,
            extractor = "rutube-oembed"
        )
    }

    private fun fetchOpenGraphPreview(url: String, platform: VideoPlatform): VideoPreview? {
        val html = httpGetHeadHtml(url) ?: return null
        return parseOpenGraphHtml(url, platform, html)
    }

    internal fun parseOpenGraphHtml(url: String, platform: VideoPlatform, html: String): VideoPreview? {
        val rawTitle = extractMetaContent(html, "og:title")
            ?: extractMetaContent(html, "twitter:title")
            ?: extractHtmlTitle(html)
            ?: return null

        val title = decodeHtmlEntities(rawTitle)
            .replace(Regex("""\s*\|\s*(ВКонтакте|VK|Одноклассники|OK\.RU).*$""", RegexOption.IGNORE_CASE), "")
            .trim()
            .takeIf { it.isNotEmpty() } ?: return null

        val image = extractMetaContent(html, "og:image")?.let(::decodeHtmlEntities)
        val duration = extractMetaContent(html, "og:video:duration")?.toLongOrNull()
            ?: extractMetaContent(html, "video:duration")?.toLongOrNull()
            ?: 0L

        return VideoPreview(
            url = url,
            title = title,
            uploader = platform.displayName,
            durationSeconds = duration.coerceAtLeast(0L),
            thumbnailUrl = image,
            platform = platform,
            extractor = "opengraph-fast"
        )
    }

    private fun extractMetaContent(html: String, propertyName: String): String? {
        val escaped = Regex.escape(propertyName)
        val pattern1 = Regex(
            """<meta[^>]+(?:property|name)\s*=\s*["']$escaped["'][^>]+content\s*=\s*["']([^"']+)["']""",
            RegexOption.IGNORE_CASE
        )
        pattern1.find(html)?.groupValues?.getOrNull(1)?.let { return it }

        val pattern2 = Regex(
            """<meta[^>]+content\s*=\s*["']([^"']+)["'][^>]+(?:property|name)\s*=\s*["']$escaped["']""",
            RegexOption.IGNORE_CASE
        )
        return pattern2.find(html)?.groupValues?.getOrNull(1)
    }

    private fun extractHtmlTitle(html: String): String? {
        val regex = Regex("""<title[^>]*>([^<]+)</title>""", RegexOption.IGNORE_CASE)
        return regex.find(html)?.groupValues?.getOrNull(1)
    }

    internal fun decodeHtmlEntities(input: String): String {
        var result = input
            .replace("&quot;", "\"")
            .replace("&#34;", "\"")
            .replace("&apos;", "'")
            .replace("&#39;", "'")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&nbsp;", " ")
            .replace("&amp;", "&")

        result = Regex("""&#(\d+);""").replace(result) { match ->
            match.groupValues[1].toIntOrNull()?.toChar()?.toString() ?: match.value
        }
        return result
    }

    private fun httpGetText(urlString: String): String? {
        val conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = TIMEOUT_MS
            readTimeout = TIMEOUT_MS
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", USER_AGENT)
            setRequestProperty("Accept", "application/json")
        }
        return try {
            if (conn.responseCode !in 200..299) return null
            conn.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    private fun httpGetHeadHtml(urlString: String): String? {
        val conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = TIMEOUT_MS
            readTimeout = TIMEOUT_MS
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", USER_AGENT)
            setRequestProperty("Accept", "text/html,application/xhtml+xml")
            setRequestProperty("Accept-Language", "ru-RU,ru;q=0.9,en;q=0.5")
        }
        return try {
            if (conn.responseCode !in 200..299) return null
            val charset = extractCharset(conn.contentType)
            val reader = BufferedReader(InputStreamReader(conn.inputStream, charset))
            val sb = StringBuilder(8192)
            val buf = CharArray(4096)
            var total = 0
            while (total < MAX_HTML_BYTES) {
                val read = reader.read(buf)
                if (read == -1) break
                sb.append(buf, 0, read)
                total += read
                if (sb.indexOf("</head>", ignoreCase = true) >= 0) break
            }
            sb.toString()
        } finally {
            conn.disconnect()
        }
    }

    private fun extractCharset(contentType: String?): String {
        if (contentType.isNullOrBlank()) return "UTF-8"
        val match = Regex("""charset=([A-Za-z0-9_-]+)""", RegexOption.IGNORE_CASE).find(contentType)
        return match?.groupValues?.getOrNull(1) ?: "UTF-8"
    }
}

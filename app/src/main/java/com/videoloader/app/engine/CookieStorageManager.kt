package com.videoloader.app.engine

import android.content.Context
import android.webkit.CookieManager
import java.io.File

/**
 * Exports Android WebView cookies for YouTube, VK, OK.ru, and RuTube into
 * Netscape cookies.txt format understood by yt-dlp (`--cookies`).
 */
object CookieStorageManager {

    private const val COOKIES_FILE_NAME = "ytdlp_cookies.txt"

    private val trackedDomains = listOf(
        "https://www.youtube.com" to ".youtube.com",
        "https://m.youtube.com" to ".youtube.com",
        "https://accounts.google.com" to ".google.com",
        "https://vk.com" to ".vk.com",
        "https://vkvideo.ru" to ".vkvideo.ru",
        "https://ok.ru" to ".ok.ru",
        "https://rutube.ru" to ".rutube.ru"
    )

    fun getCookiesFile(context: Context): File = File(context.filesDir, COOKIES_FILE_NAME)

    fun hasSavedCookies(context: Context): Boolean {
        val file = getCookiesFile(context)
        return file.exists() && file.length() > 64L
    }

    fun syncFromWebView(context: Context): Int {
        val cookieManager = CookieManager.getInstance()
        cookieManager.flush()

        val lines = mutableListOf("# Netscape HTTP Cookie File")
        val seen = HashSet<String>()
        var count = 0
        val expiry = (System.currentTimeMillis() / 1000L) + 60L * 60L * 24L * 365L

        for ((url, domain) in trackedDomains) {
            val rawCookie = cookieManager.getCookie(url) ?: continue
            rawCookie.split(";").forEach { pair ->
                val idx = pair.indexOf('=')
                if (idx <= 0) return@forEach
                val name = pair.substring(0, idx).trim()
                val value = pair.substring(idx + 1).trim()
                if (name.isEmpty()) return@forEach
                val key = "$domain|$name"
                if (seen.add(key)) {
                    lines += "$domain\tTRUE\t/\tTRUE\t$expiry\t$name\t$value"
                    count++
                }
            }
        }

        val target = getCookiesFile(context)
        if (count > 0) {
            target.writeText(lines.joinToString("\n") + "\n")
        } else if (target.exists()) {
            target.delete()
        }
        return count
    }

    fun clearCookies(context: Context) {
        runCatching {
            CookieManager.getInstance().removeAllCookies(null)
            CookieManager.getInstance().flush()
        }
        getCookiesFile(context).delete()
    }
}

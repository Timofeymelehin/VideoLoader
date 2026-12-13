package com.videoloader.app.domain

import com.videoloader.app.model.VideoPlatform
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlatformDetectorTest {

    @Test
    fun detectsYouTubeUrls() {
        assertEquals(VideoPlatform.YOUTUBE, PlatformDetector.detectPlatform("https://www.youtube.com/watch?v=dQw4w9WgXcQ"))
        assertEquals(VideoPlatform.YOUTUBE, PlatformDetector.detectPlatform("https://youtu.be/dQw4w9WgXcQ"))
        assertEquals(VideoPlatform.YOUTUBE, PlatformDetector.detectPlatform("https://m.youtube.com/shorts/abc123"))
    }

    @Test
    fun detectsVkUrls() {
        assertEquals(VideoPlatform.VK, PlatformDetector.detectPlatform("https://vk.com/video-123456_789012"))
        assertEquals(VideoPlatform.VK, PlatformDetector.detectPlatform("https://vkvideo.ru/video-123456_789012"))
        assertEquals(VideoPlatform.VK, PlatformDetector.detectPlatform("https://m.vk.com/clip-123_456"))
    }

    @Test
    fun detectsOdnoklassnikiUrls() {
        assertEquals(VideoPlatform.OK, PlatformDetector.detectPlatform("https://ok.ru/video/1234567890"))
        assertEquals(VideoPlatform.OK, PlatformDetector.detectPlatform("https://m.ok.ru/video/1234567890"))
        assertEquals(VideoPlatform.OK, PlatformDetector.detectPlatform("https://odnoklassniki.ru/video/1234567890"))
    }

    @Test
    fun detectsRutubeUrls() {
        assertEquals(VideoPlatform.RUTUBE, PlatformDetector.detectPlatform("https://rutube.ru/video/abcdef1234567890/"))
        assertEquals(VideoPlatform.RUTUBE, PlatformDetector.detectPlatform("https://rutube.ru/shorts/abcdef1234567890/"))
    }

    @Test
    fun extractsUrlFromSharedText() {
        val shared = "Посмотри классное видео: https://vkvideo.ru/video-100_200?list=xyz!"
        assertEquals("https://vkvideo.ru/video-100_200?list=xyz", PlatformDetector.extractUrl(shared))
        assertNull(PlatformDetector.extractUrl("просто текст без ссылки"))
    }

    @Test
    fun validatesHttpUrls() {
        assertTrue(PlatformDetector.isValidHttpUrl("https://rutube.ru/video/123/"))
        assertFalse(PlatformDetector.isValidHttpUrl("not a url"))
        assertFalse(PlatformDetector.isValidHttpUrl("ftp://example.com/file.mp4"))
    }

    @Test
    fun sanitizesCyrillicAndForbiddenChars() {
        val raw = "Обзор: Новинка / 2026? *Тест* <1080p> | Видео"
        val sanitized = PlatformDetector.sanitizeFileName(raw)
        assertEquals("Обзор Новинка 2026 Тест 1080p Видео", sanitized)
    }

    @Test
    fun formatsDurationAndSize() {
        assertEquals("3:05", PlatformDetector.formatDuration(185))
        assertEquals("1:01:05", PlatformDetector.formatDuration(3665))
        assertEquals("1.5 МБ", PlatformDetector.formatFileSize(1_572_864))
    }
}

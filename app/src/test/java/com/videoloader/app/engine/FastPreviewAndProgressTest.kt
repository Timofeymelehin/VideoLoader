package com.videoloader.app.engine

import com.videoloader.app.model.VideoPlatform
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FastPreviewAndProgressTest {

    @Test
    fun parsesOpenGraphHtmlForVk() {
        val html = """
            <html><head>
            <meta property="og:title" content="Тестовое &quot;видео&quot; | ВКонтакте" />
            <meta property="og:image" content="https://example.com/thumb.jpg?a=1&amp;b=2" />
            <meta property="og:video:duration" content="125" />
            </head></html>
        """.trimIndent()

        val preview = FastPreviewFetcher.parseOpenGraphHtml(
            url = "https://vk.com/video-1_2",
            platform = VideoPlatform.VK,
            html = html
        )
        assertNotNull(preview)
        assertEquals("Тестовое \"видео\"", preview!!.title)
        assertEquals("https://example.com/thumb.jpg?a=1&b=2", preview.thumbnailUrl)
        assertEquals(125L, preview.durationSeconds)
    }

    @Test
    fun parsesAria2cProgressAndSpeed() {
        val parsed = ProgressParser.parse(
            rawProgress = -1f,
            rawEtaSeconds = 0L,
            rawLine = "[#1a2b3c 14MiB/40MiB(35%) CN:8 DL:6.2MiB ETA:4s]"
        )
        assertEquals(35f, parsed.progressPercent, 0.01f)
        assertTrue(parsed.statusText.contains("35%"))
        assertTrue(parsed.statusText.contains("6.2MiB/s"))
        assertTrue(parsed.statusText.contains("4s"))
    }

    @Test
    fun parsesYtDlpSpeedAndProgress() {
        val parsed = ProgressParser.parse(
            rawProgress = 48.2f,
            rawEtaSeconds = 7L,
            rawLine = "[download]  48.2% of ~ 52.10MiB at    3.85MiB/s ETA 00:07"
        )
        assertEquals(48.2f, parsed.progressPercent, 0.01f)
        assertTrue(parsed.statusText.contains("48%"))
        assertTrue(parsed.statusText.contains("3.85MiB/s"))
    }
}

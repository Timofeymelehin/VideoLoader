package com.videoloader.app.security

import com.videoloader.app.domain.PlatformDetector
import com.videoloader.app.updater.AppUpdater
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SecurityHardeningTest {

    @Test
    fun blocksSsrfPrivateAndLoopbackHosts() {
        assertFalse(PlatformDetector.isValidHttpUrl("https://localhost/video"))
        assertFalse(PlatformDetector.isValidHttpUrl("https://127.0.0.1/video"))
        assertFalse(PlatformDetector.isValidHttpUrl("https://192.168.1.1/admin"))
        assertFalse(PlatformDetector.isValidHttpUrl("https://10.0.0.5/internal"))
        assertFalse(PlatformDetector.isValidHttpUrl("https://172.16.0.1/router"))
        assertFalse(PlatformDetector.isValidHttpUrl("https://169.254.169.254/latest/meta-data/"))
        assertFalse(PlatformDetector.isValidHttpUrl("https://[::1]/secret"))
        assertFalse(PlatformDetector.isValidHttpUrl("https://nas.local/video.mp4"))
    }

    @Test
    fun blocksArgumentInjectionAndCleartextHttp() {
        assertFalse(PlatformDetector.isValidHttpUrl("--exec touch /tmp/pwn"))
        assertFalse(PlatformDetector.isValidHttpUrl("-o /sdcard/pwn"))
        assertFalse(PlatformDetector.isValidHttpUrl("http://youtube.com/watch?v=123"))
        assertFalse(PlatformDetector.isValidHttpUrl("file:///etc/passwd"))
        assertFalse(PlatformDetector.isValidHttpUrl("javascript:alert(1)"))
        assertFalse(PlatformDetector.isValidHttpUrl("https://youtube.com/watch?v=1\n--exec"))
    }

    @Test
    fun upgradesSharedHttpLinksToHttps() {
        val extracted = PlatformDetector.extractUrl("Смотри: http://vk.com/video-123_456")
        assertEquals("https://vk.com/video-123_456", extracted)
        assertTrue(PlatformDetector.isValidHttpUrl(extracted!!))
    }

    @Test
    fun updaterAllowsOnlyTrustedGitHubHttpsUrls() {
        assertTrue(AppUpdater.isTrustedGitHubHttpsUrl("https://api.github.com/repos/a/b/releases/latest"))
        assertTrue(AppUpdater.isTrustedGitHubHttpsUrl("https://github.com/a/b/releases/download/v1.4.0/app.apk"))
        assertTrue(AppUpdater.isTrustedGitHubHttpsUrl("https://objects.githubusercontent.com/github-production-release-asset/123"))

        assertFalse(AppUpdater.isTrustedGitHubHttpsUrl("http://github.com/a/b/app.apk"))
        assertFalse(AppUpdater.isTrustedGitHubHttpsUrl("https://evil-github.com/app.apk"))
        assertFalse(AppUpdater.isTrustedGitHubHttpsUrl("https://attacker.example/github.com/app.apk"))
        assertFalse(AppUpdater.isTrustedGitHubHttpsUrl("file:///sdcard/app.apk"))
    }

    @Test
    fun parsesValidSha256ChecksumsOnly() {
        val valid = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855  VideoLoader-v1.4.0.apk\n"
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            AppUpdater.parseSha256Hex(valid)
        )
        assertNull(AppUpdater.parseSha256Hex("not-a-hash"))
        assertNull(AppUpdater.parseSha256Hex("e3b0c44298fc"))
    }
}

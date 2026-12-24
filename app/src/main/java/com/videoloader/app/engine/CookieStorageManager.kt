package com.videoloader.app.engine

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.webkit.CookieManager
import java.io.File
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Securely stores optional WebView cookies encrypted at rest using hardware-backed
 * Android Keystore (AES-256-GCM). Plaintext cookies are never left on disk:
 * an ephemeral temp file is created only during yt-dlp execution and securely wiped afterwards.
 */
object CookieStorageManager {

    private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
    private const val KEY_ALIAS = "videoloader_cookies_aes256_gcm"
    private const val ENCRYPTED_FILE_NAME = "cookies.enc"
    private const val LEGACY_PLAINTEXT_FILE = "ytdlp_cookies.txt"
    private const val GCM_IV_LENGTH = 12
    private const val GCM_TAG_BITS = 128

    private val trackedDomains = listOf(
        "https://www.youtube.com" to ".youtube.com",
        "https://m.youtube.com" to ".youtube.com",
        "https://accounts.google.com" to ".google.com",
        "https://vk.com" to ".vk.com",
        "https://vkvideo.ru" to ".vkvideo.ru",
        "https://ok.ru" to ".ok.ru",
        "https://rutube.ru" to ".rutube.ru"
    )

    private fun encryptedFile(context: Context): File = File(context.filesDir, ENCRYPTED_FILE_NAME)

    fun purgeLegacyPlaintext(context: Context) {
        val legacy = File(context.filesDir, LEGACY_PLAINTEXT_FILE)
        if (legacy.exists()) {
            secureWipeAndDelete(legacy)
        }
        // Also wipe any leftover ephemeral cookie files from an unexpected process crash
        context.cacheDir.listFiles()
            ?.filter { it.isFile && it.name.startsWith("ephemeral_cookies_") }
            ?.forEach { secureWipeAndDelete(it) }
    }

    fun hasSavedCookies(context: Context): Boolean {
        val file = encryptedFile(context)
        return file.exists() && file.length() > GCM_IV_LENGTH
    }

    fun syncFromWebView(context: Context): Int {
        purgeLegacyPlaintext(context)

        val cookieManager = CookieManager.getInstance()
        cookieManager.flush()

        val lines = mutableListOf("# Netscape HTTP Cookie File")
        val seen = HashSet<String>()
        var count = 0
        val expiry = (System.currentTimeMillis() / 1000L) + 60L * 60L * 24L * 30L

        for ((url, domain) in trackedDomains) {
            val rawCookie = cookieManager.getCookie(url) ?: continue
            rawCookie.split(";").forEach { pair ->
                val idx = pair.indexOf('=')
                if (idx <= 0) return@forEach
                val name = pair.substring(0, idx).trim()
                val value = pair.substring(idx + 1).trim()
                if (name.isEmpty() || name.contains('\t') || name.contains('\n') || value.contains('\n')) {
                    return@forEach
                }
                val key = "$domain|$name"
                if (seen.add(key)) {
                    lines += "$domain\tTRUE\t/\tTRUE\t$expiry\t$name\t$value"
                    count++
                }
            }
        }

        val target = encryptedFile(context)
        if (count > 0) {
            val plaintextBytes = (lines.joinToString("\n") + "\n").toByteArray(StandardCharsets.UTF_8)
            val encrypted = encryptBytes(plaintextBytes)
            plaintextBytes.fill(0)
            target.writeBytes(encrypted)
        } else if (target.exists()) {
            secureWipeAndDelete(target)
        }
        return count
    }

    /**
     * Decrypts cookies into a private, owner-only temporary file for the exact duration of [block],
     * then securely zeroes and deletes the file even if [block] throws.
     */
    suspend fun <T> withEphemeralCookiesFile(
        context: Context,
        block: suspend (cookiesFile: File?) -> T
    ): T {
        val encFile = encryptedFile(context)
        if (!encFile.exists() || encFile.length() <= GCM_IV_LENGTH) {
            return block(null)
        }

        val decryptedBytes = runCatching { decryptBytes(encFile.readBytes()) }.getOrNull()
            ?: return block(null)

        val tempFile = File(context.cacheDir, "ephemeral_cookies_${UUID.randomUUID()}.txt")
        return try {
            tempFile.writeBytes(decryptedBytes)
            tempFile.setReadable(false, false)
            tempFile.setWritable(false, false)
            tempFile.setReadable(true, true)
            tempFile.setWritable(true, true)
            block(tempFile)
        } finally {
            decryptedBytes.fill(0)
            secureWipeAndDelete(tempFile)
        }
    }

    fun clearCookies(context: Context) {
        runCatching {
            CookieManager.getInstance().removeAllCookies(null)
            CookieManager.getInstance().flush()
        }
        secureWipeAndDelete(encryptedFile(context))
        purgeLegacyPlaintext(context)
    }

    private fun getOrCreateSecretKey(): SecretKey {
        val keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        val existing = keyStore.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing

        val keyGenerator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setRandomizedEncryptionRequired(true)
            .build()

        keyGenerator.init(spec)
        return keyGenerator.generateKey()
    }

    private fun encryptBytes(plaintext: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateSecretKey())
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(plaintext)
        return ByteArray(iv.size + ciphertext.size).apply {
            System.arraycopy(iv, 0, this, 0, iv.size)
            System.arraycopy(ciphertext, 0, this, iv.size, ciphertext.size)
        }
    }

    private fun decryptBytes(payload: ByteArray): ByteArray {
        require(payload.size > GCM_IV_LENGTH) { "Invalid encrypted payload" }
        val iv = payload.copyOfRange(0, GCM_IV_LENGTH)
        val ciphertext = payload.copyOfRange(GCM_IV_LENGTH, payload.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateSecretKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
        return cipher.doFinal(ciphertext)
    }

    private fun secureWipeAndDelete(file: File) {
        if (!file.exists()) return
        runCatching {
            val len = file.length().coerceAtMost(1024L * 1024L).toInt()
            if (len > 0) {
                file.outputStream().use { out ->
                    out.write(ByteArray(len))
                    out.flush()
                }
            }
        }
        file.delete()
    }
}

package com.videoloader.app.data

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import com.videoloader.app.domain.PlatformDetector
import java.io.File
import java.io.IOException

data class SavedMediaFile(
    val contentUri: Uri,
    val fileName: String,
    val displayLocation: String,
    val fileSizeBytes: Long
)

object MediaStorageManager {

    private const val APP_FOLDER = "VideoLoader"

    fun saveToPhoneStorage(
        context: Context,
        sourceFile: File,
        desiredTitle: String,
        isAudioOnly: Boolean
    ): SavedMediaFile {
        if (!sourceFile.exists() || sourceFile.length() == 0L) {
            throw IOException("Скачанный файл пуст или не найден")
        }

        val extension = sourceFile.extension.lowercase().ifBlank {
            if (isAudioOnly) "mp3" else "mp4"
        }
        val safeBase = PlatformDetector.sanitizeFileName(desiredTitle)
        val fileName = "$safeBase.$extension"
        val mimeType = resolveMimeType(extension, isAudioOnly)
        val fileSize = sourceFile.length()

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            // Try public MediaStore first (Movies/Music). Inside Samsung Knox / Secure Folder,
            // fall back cleanly to Downloads and then app-specific external storage if blocked.
            runCatching {
                saveViaMediaStore(context, sourceFile, fileName, mimeType, isAudioOnly, fileSize, useDownloads = false)
            }.recoverCatching {
                saveViaMediaStore(context, sourceFile, fileName, mimeType, isAudioOnly, fileSize, useDownloads = true)
            }.getOrElse {
                saveViaAppExternalDir(context, sourceFile, safeBase, extension, isAudioOnly, fileSize)
            }
        } else {
            runCatching {
                saveViaLegacyExternalDir(context, sourceFile, safeBase, extension, mimeType, isAudioOnly, fileSize)
            }.getOrElse {
                saveViaAppExternalDir(context, sourceFile, safeBase, extension, isAudioOnly, fileSize)
            }
        }
    }

    private fun saveViaMediaStore(
        context: Context,
        sourceFile: File,
        fileName: String,
        mimeType: String,
        isAudioOnly: Boolean,
        fileSize: Long,
        useDownloads: Boolean
    ): SavedMediaFile {
        val resolver = context.contentResolver
        val relativeDir = when {
            useDownloads -> "${Environment.DIRECTORY_DOWNLOADS}/$APP_FOLDER"
            isAudioOnly -> "${Environment.DIRECTORY_MUSIC}/$APP_FOLDER"
            else -> "${Environment.DIRECTORY_MOVIES}/$APP_FOLDER"
        }

        val collectionUri = when {
            useDownloads && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ->
                MediaStore.Downloads.EXTERNAL_CONTENT_URI
            isAudioOnly -> MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
            else -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        }

        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativeDir)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }

        val targetUri = resolver.insert(collectionUri, values)
            ?: throw IOException("Не удалось создать файл в памяти телефона")

        try {
            resolver.openOutputStream(targetUri)?.use { output ->
                sourceFile.inputStream().use { input ->
                    input.copyTo(output, bufferSize = 256 * 1024)
                }
            } ?: throw IOException("Не удалось открыть поток записи в MediaStore")

            val completeValues = ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }
            resolver.update(targetUri, completeValues, null, null)

            return SavedMediaFile(
                contentUri = targetUri,
                fileName = fileName,
                displayLocation = relativeDir,
                fileSizeBytes = fileSize
            )
        } catch (e: Exception) {
            resolver.delete(targetUri, null, null)
            throw e
        }
    }

    @Suppress("DEPRECATION")
    private fun saveViaLegacyExternalDir(
        context: Context,
        sourceFile: File,
        safeBase: String,
        extension: String,
        mimeType: String,
        isAudioOnly: Boolean,
        fileSize: Long
    ): SavedMediaFile {
        val baseDirType = if (isAudioOnly) Environment.DIRECTORY_MUSIC else Environment.DIRECTORY_MOVIES
        val parentDir = File(
            Environment.getExternalStoragePublicDirectory(baseDirType),
            APP_FOLDER
        )
        if (!parentDir.exists() && !parentDir.mkdirs()) {
            throw IOException("Нет доступа к папке ${parentDir.absolutePath}")
        }

        var targetFile = File(parentDir, "$safeBase.$extension")
        var counter = 1
        while (targetFile.exists()) {
            targetFile = File(parentDir, "${safeBase}_$counter.$extension")
            counter++
        }

        sourceFile.copyTo(targetFile, overwrite = true)
        MediaScannerConnection.scanFile(
            context,
            arrayOf(targetFile.absolutePath),
            arrayOf(mimeType),
            null
        )

        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            targetFile
        )

        return SavedMediaFile(
            contentUri = uri,
            fileName = targetFile.name,
            displayLocation = "$baseDirType/$APP_FOLDER",
            fileSizeBytes = fileSize
        )
    }

    private fun saveViaAppExternalDir(
        context: Context,
        sourceFile: File,
        safeBase: String,
        extension: String,
        isAudioOnly: Boolean,
        fileSize: Long
    ): SavedMediaFile {
        val baseDirType = if (isAudioOnly) Environment.DIRECTORY_MUSIC else Environment.DIRECTORY_MOVIES
        val root = context.getExternalFilesDir(baseDirType) ?: context.filesDir
        val parentDir = File(root, APP_FOLDER)
        if (!parentDir.exists() && !parentDir.mkdirs()) {
            throw IOException("Не удалось создать папку для сохранения внутри защищённого контейнера")
        }

        var targetFile = File(parentDir, "$safeBase.$extension")
        var counter = 1
        while (targetFile.exists()) {
            targetFile = File(parentDir, "${safeBase}_$counter.$extension")
            counter++
        }

        sourceFile.copyTo(targetFile, overwrite = true)

        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            targetFile
        )

        return SavedMediaFile(
            contentUri = uri,
            fileName = targetFile.name,
            displayLocation = "Внутри приложения ($APP_FOLDER)",
            fileSizeBytes = fileSize
        )
    }

    private fun resolveMimeType(extension: String, isAudioOnly: Boolean): String {
        return when (extension) {
            "mp4" -> "video/mp4"
            "mkv" -> "video/x-matroska"
            "webm" -> if (isAudioOnly) "audio/webm" else "video/webm"
            "mp3" -> "audio/mpeg"
            "m4a" -> "audio/mp4"
            "ogg" -> "audio/ogg"
            else -> if (isAudioOnly) "audio/*" else "video/mp4"
        }
    }
}

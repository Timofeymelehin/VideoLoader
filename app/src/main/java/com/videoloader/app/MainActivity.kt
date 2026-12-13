package com.videoloader.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.videoloader.app.model.DownloadedItem
import com.videoloader.app.ui.MainViewModel
import com.videoloader.app.ui.screens.VideoLoaderScreen
import com.videoloader.app.ui.theme.VideoLoaderTheme

class MainActivity : ComponentActivity() {

    private val viewModel: MainViewModel by viewModels()

    private val permissionsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        // Permissions handled gracefully; MediaStore on Android 10+ works without storage permission
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        requestRuntimePermissionsIfNeeded()
        handleIncomingIntent(intent)

        setContent {
            VideoLoaderTheme {
                val uiState by viewModel.uiState.collectAsStateWithLifecycle()
                val history by viewModel.history.collectAsStateWithLifecycle()

                VideoLoaderScreen(
                    uiState = uiState,
                    history = history,
                    onUrlChanged = viewModel::onUrlChanged,
                    onClearUrl = viewModel::clearUrl,
                    onQualitySelected = viewModel::onQualitySelected,
                    onFetchPreview = viewModel::fetchPreview,
                    onStartDownload = viewModel::startDownload,
                    onCancelDownload = viewModel::cancelDownload,
                    onUpdateEngine = viewModel::updateYtDlpEngine,
                    onCookiesSaved = viewModel::onCookiesSaved,
                    onCookiesCleared = viewModel::onCookiesCleared,
                    onToggleTurboDownload = viewModel::setTurboDownloadEnabled,
                    onToggleAutoCheckUpdates = viewModel::setAutoCheckUpdates,
                    onCheckAppUpdate = { viewModel.checkForAppUpdate(silent = false) },
                    onDownloadAndInstallUpdate = viewModel::downloadAndInstallAppUpdate,
                    onCancelAppUpdate = viewModel::cancelAppUpdateDownload,
                    onOpenGitHubRepo = ::openGitHubRepo,
                    onOpenItem = ::openMediaItem,
                    onShareItem = ::shareMediaItem,
                    onRemoveHistoryItem = viewModel::removeHistoryItem,
                    onConsumeSnackbar = viewModel::consumeSnackbar
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        viewModel.onHostResumed()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_SEND && intent.type == "text/plain") {
            val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT)
            if (!sharedText.isNullOrBlank()) {
                viewModel.onSharedTextReceived(sharedText)
            }
        }
    }

    private fun requestRuntimePermissionsIfNeeded() {
        val needed = mutableListOf<String>()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                needed += Manifest.permission.POST_NOTIFICATIONS
            }
        }

        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                needed += Manifest.permission.WRITE_EXTERNAL_STORAGE
            }
        }

        if (needed.isNotEmpty()) {
            permissionsLauncher.launch(needed.toTypedArray())
        }
    }

    private fun openMediaItem(item: DownloadedItem) {
        val uri = Uri.parse(item.contentUri)
        val mime = if (item.isAudioOnly) "audio/*" else "video/*"
        val viewIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching {
            startActivity(Intent.createChooser(viewIntent, "Открыть с помощью"))
        }.onFailure {
            Toast.makeText(this, "Не удалось открыть файл (возможно, он был удалён)", Toast.LENGTH_SHORT).show()
        }
    }

    private fun openGitHubRepo() {
        val url = "https://github.com/${BuildConfig.GITHUB_REPO}"
        runCatching {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        }
    }

    private fun shareMediaItem(item: DownloadedItem) {
        val uri = Uri.parse(item.contentUri)
        val mime = if (item.isAudioOnly) "audio/*" else "video/*"
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = mime
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching {
            startActivity(Intent.createChooser(shareIntent, "Отправить файл"))
        }.onFailure {
            Toast.makeText(this, "Не удалось поделиться файлом", Toast.LENGTH_SHORT).show()
        }
    }
}

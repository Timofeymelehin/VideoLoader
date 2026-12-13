package com.videoloader.app.ui

import android.app.Application
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.videoloader.app.VideoLoaderApp
import com.videoloader.app.domain.PlatformDetector
import com.videoloader.app.engine.CookieStorageManager
import com.videoloader.app.model.DownloadQuality
import com.videoloader.app.model.DownloadedItem
import com.videoloader.app.model.VideoPlatform
import com.videoloader.app.model.VideoPreview
import com.videoloader.app.service.DownloadForegroundService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.UUID

data class DownloadProgressState(
    val processId: String,
    val title: String,
    val progressPercent: Float = -1f,
    val etaSeconds: Long = 0L,
    val statusLine: String = "Подготовка к загрузке..."
)

data class MainUiState(
    val urlInput: String = "",
    val detectedPlatform: VideoPlatform? = null,
    val selectedQuality: DownloadQuality = DownloadQuality.P720,
    val isLoadingInfo: Boolean = false,
    val videoPreview: VideoPreview? = null,
    val activeDownload: DownloadProgressState? = null,
    val lastCompletedItem: DownloadedItem? = null,
    val isUpdatingEngine: Boolean = false,
    val hasSavedCookies: Boolean = false,
    val is403Error: Boolean = false,
    val errorMessage: String? = null,
    val snackbarMessage: String? = null
)

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val app = application as VideoLoaderApp
    private val engine = app.downloaderEngine
    private val historyStore = app.historyStore

    private val _uiState = MutableStateFlow(
        MainUiState(hasSavedCookies = CookieStorageManager.hasSavedCookies(app))
    )
    val uiState: StateFlow<MainUiState> = _uiState.asStateFlow()

    val history: StateFlow<List<DownloadedItem>> = historyStore.items.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = emptyList()
    )

    private var activeDownloadJob: Job? = null
    private var lastNotificationUpdateMs: Long = 0L

    fun onUrlChanged(newValue: String) {
        val extracted = PlatformDetector.extractUrl(newValue)
        val platform = extracted?.let { PlatformDetector.detectPlatform(it) }
        _uiState.update { state ->
            val keepPreview = state.videoPreview != null && extracted == state.videoPreview.url
            state.copy(
                urlInput = newValue,
                detectedPlatform = platform,
                videoPreview = if (keepPreview) state.videoPreview else null,
                errorMessage = null,
                is403Error = false
            )
        }
    }

    fun onSharedTextReceived(sharedText: String) {
        val extracted = PlatformDetector.extractUrl(sharedText) ?: sharedText.trim()
        if (extracted.isBlank()) return
        onUrlChanged(extracted)
        if (PlatformDetector.isValidHttpUrl(extracted)) {
            fetchPreview()
        }
    }

    fun clearUrl() {
        _uiState.update {
            it.copy(
                urlInput = "",
                detectedPlatform = null,
                videoPreview = null,
                errorMessage = null,
                is403Error = false
            )
        }
    }

    fun onQualitySelected(quality: DownloadQuality) {
        _uiState.update { it.copy(selectedQuality = quality) }
    }

    fun onCookiesSaved(savedCount: Int) {
        _uiState.update {
            it.copy(
                hasSavedCookies = CookieStorageManager.hasSavedCookies(app),
                errorMessage = null,
                is403Error = false,
                snackbarMessage = if (savedCount > 0) {
                    "Сохранено cookies: $savedCount. Попробуйте скачать снова"
                } else {
                    "Cookies не найдены — убедитесь, что вы вошли в аккаунт"
                }
            )
        }
    }

    fun onCookiesCleared() {
        _uiState.update {
            it.copy(
                hasSavedCookies = false,
                snackbarMessage = "Cookies очищены"
            )
        }
    }

    fun fetchPreview() {
        val raw = _uiState.value.urlInput
        val extracted = PlatformDetector.extractUrl(raw)
        if (extracted == null || !PlatformDetector.isValidHttpUrl(extracted)) {
            _uiState.update {
                it.copy(
                    errorMessage = "Вставьте корректную ссылку (YouTube, VK, OK.ru или RuTube)",
                    is403Error = false
                )
            }
            return
        }

        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    urlInput = extracted,
                    detectedPlatform = PlatformDetector.detectPlatform(extracted),
                    isLoadingInfo = true,
                    errorMessage = null,
                    is403Error = false
                )
            }

            try {
                val preview = engine.fetchVideoInfo(extracted)
                _uiState.update {
                    it.copy(
                        isLoadingInfo = false,
                        videoPreview = preview,
                        detectedPlatform = preview.platform
                    )
                }
            } catch (e: Exception) {
                val is403 = isAccessOr403Error(e)
                _uiState.update {
                    it.copy(
                        isLoadingInfo = false,
                        is403Error = is403,
                        errorMessage = formatUserFriendlyError(e)
                    )
                }
            }
        }
    }

    fun startDownload() {
        if (_uiState.value.activeDownload != null) return

        val raw = _uiState.value.urlInput
        val extracted = PlatformDetector.extractUrl(raw)
        if (extracted == null || !PlatformDetector.isValidHttpUrl(extracted)) {
            _uiState.update {
                it.copy(
                    errorMessage = "Вставьте ссылку на видео перед скачиванием",
                    is403Error = false
                )
            }
            return
        }

        val quality = _uiState.value.selectedQuality
        val knownPreview = _uiState.value.videoPreview
        val platform = PlatformDetector.detectPlatform(extracted)
        val initialTitle = knownPreview?.title ?: "Видео (${platform.displayName})"
        val processId = "dl_${UUID.randomUUID().toString().take(8)}"

        activeDownloadJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    urlInput = extracted,
                    detectedPlatform = platform,
                    errorMessage = null,
                    is403Error = false,
                    lastCompletedItem = null,
                    activeDownload = DownloadProgressState(
                        processId = processId,
                        title = initialTitle,
                        progressPercent = -1f,
                        statusLine = "Подключение к ${platform.displayName}..."
                    )
                )
            }

            DownloadForegroundService.start(app, initialTitle)
            lastNotificationUpdateMs = 0L

            try {
                val item = engine.downloadVideo(
                    rawUrl = extracted,
                    quality = quality,
                    knownPreview = knownPreview,
                    processId = processId
                ) { progress, eta, line ->
                    val statusText = buildStatusText(progress, eta, line)
                    _uiState.update { state ->
                        val current = state.activeDownload ?: return@update state
                        state.copy(
                            activeDownload = current.copy(
                                progressPercent = progress,
                                etaSeconds = eta,
                                statusLine = statusText
                            )
                        )
                    }

                    val now = SystemClock.elapsedRealtime()
                    if (now - lastNotificationUpdateMs >= 500L || progress >= 100f) {
                        lastNotificationUpdateMs = now
                        val intProgress = if (progress >= 0f) progress.toInt().coerceIn(0, 100) else -1
                        DownloadForegroundService.updateProgress(
                            context = app,
                            title = initialTitle,
                            progress = intProgress,
                            statusText = statusText
                        )
                    }
                }

                historyStore.add(item)
                _uiState.update {
                    it.copy(
                        activeDownload = null,
                        lastCompletedItem = item,
                        snackbarMessage = "Сохранено в ${item.displayLocation}"
                    )
                }
            } catch (_: CancellationException) {
                _uiState.update {
                    it.copy(
                        activeDownload = null,
                        snackbarMessage = "Загрузка отменена"
                    )
                }
            } catch (e: Exception) {
                val wasCancelled = _uiState.value.activeDownload == null
                val is403 = !wasCancelled && isAccessOr403Error(e)
                _uiState.update {
                    it.copy(
                        activeDownload = null,
                        is403Error = is403,
                        errorMessage = if (wasCancelled) null else formatUserFriendlyError(e),
                        snackbarMessage = if (wasCancelled) "Загрузка отменена" else null
                    )
                }
            } finally {
                DownloadForegroundService.stop(app)
            }
        }
    }

    fun cancelDownload() {
        val current = _uiState.value.activeDownload ?: return
        _uiState.update { it.copy(activeDownload = null) }
        engine.cancelDownload(current.processId)
        activeDownloadJob?.cancel()
        activeDownloadJob = null
        DownloadForegroundService.stop(app)
    }

    fun updateYtDlpEngine() {
        if (_uiState.value.isUpdatingEngine) return
        viewModelScope.launch {
            _uiState.update { it.copy(isUpdatingEngine = true, errorMessage = null, is403Error = false) }
            try {
                val message = engine.updateEngine()
                _uiState.update {
                    it.copy(isUpdatingEngine = false, snackbarMessage = message)
                }
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        isUpdatingEngine = false,
                        errorMessage = "Не удалось обновить yt-dlp: ${e.localizedMessage ?: "ошибка сети"}"
                    )
                }
            }
        }
    }

    fun removeHistoryItem(id: String) {
        historyStore.remove(id)
    }

    fun consumeSnackbar() {
        _uiState.update { it.copy(snackbarMessage = null) }
    }

    private fun buildStatusText(progress: Float, etaSeconds: Long, rawLine: String): String {
        val trimmed = rawLine.trim()
        return when {
            trimmed.startsWith("Получение") ||
                trimmed.startsWith("Сохранение") ||
                trimmed.startsWith("Обход") ||
                trimmed.startsWith("Обновляю") -> trimmed
            trimmed.contains("[Merger]", ignoreCase = true) ||
                trimmed.contains("[ExtractAudio]", ignoreCase = true) ||
                trimmed.contains("ffmpeg", ignoreCase = true) -> "Обработка и склейка файла (FFmpeg)..."
            progress in 0f..100f -> {
                val etaPart = if (etaSeconds > 0L) " • осталось ~${PlatformDetector.formatDuration(etaSeconds)}" else ""
                "Скачивание: ${progress.toInt()}%$etaPart"
            }
            else -> "Загрузка потоков..."
        }
    }

    private fun isAccessOr403Error(e: Exception): Boolean {
        val msg = e.message.orEmpty()
        return msg.contains("403", ignoreCase = true) ||
            msg.contains("Forbidden", ignoreCase = true) ||
            msg.contains("Sign in", ignoreCase = true) ||
            msg.contains("bot", ignoreCase = true) ||
            msg.contains("Private video", ignoreCase = true)
    }

    private fun formatUserFriendlyError(e: Exception): String {
        val msg = e.message.orEmpty()
        return when {
            msg.contains("403", ignoreCase = true) || msg.contains("Forbidden", ignoreCase = true) ->
                "Сайт вернул ошибку 403 (доступ ограничен). Нажмите «Обновить yt-dlp» или войдите на сайт через «Cookies» ниже (для YouTube также проверьте VPN/сеть)."
            msg.contains("Unable to resolve host", ignoreCase = true) ||
                msg.contains("Failed to resolve", ignoreCase = true) ||
                msg.contains("Network is unreachable", ignoreCase = true) ->
                "Нет подключения к интернету или сайт заблокирован в текущей сети."
            msg.contains("Private video", ignoreCase = true) ||
                msg.contains("This video is private", ignoreCase = true) ||
                msg.contains("Sign in", ignoreCase = true) ->
                "Видео требует авторизации или подтверждения (не бот). Войдите на сайт через «Cookies» ниже."
            msg.contains("Unsupported URL", ignoreCase = true) ->
                "Эта ссылка не поддерживается. Проверьте, что ссылка ведёт прямо на видео."
            msg.contains("Video unavailable", ignoreCase = true) ->
                "Видео недоступно или удалено."
            msg.isNotBlank() ->
                "Ошибка загрузки: ${msg.lines().lastOrNull { it.isNotBlank() }?.take(200) ?: msg.take(200)}"
            else ->
                "Произошла неизвестная ошибка. Попробуйте обновить yt-dlp (кнопка сверху)."
        }
    }
}

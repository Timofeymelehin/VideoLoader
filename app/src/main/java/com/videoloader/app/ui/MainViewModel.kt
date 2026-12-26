package com.videoloader.app.ui

import android.app.Application
import android.content.Context
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.videoloader.app.VideoLoaderApp
import com.videoloader.app.domain.PlatformDetector
import com.videoloader.app.engine.CookieStorageManager
import com.videoloader.app.engine.ProgressParser
import com.videoloader.app.model.DownloadQuality
import com.videoloader.app.model.DownloadedItem
import com.videoloader.app.model.VideoPlatform
import com.videoloader.app.model.VideoPreview
import com.videoloader.app.service.DownloadForegroundService
import com.videoloader.app.updater.AppUpdateInfo
import com.videoloader.app.updater.AppUpdater
import com.videoloader.app.updater.InstallLaunchResult
import com.videoloader.app.updater.UpdateCheckResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import java.util.UUID

data class DownloadProgressState(
    val processId: String,
    val title: String,
    val progressPercent: Float = -1f,
    val etaSeconds: Long = 0L,
    val statusLine: String = "Подготовка к загрузке..."
)

data class AppUpdateUiState(
    val autoCheckUpdates: Boolean = true,
    val isCheckingUpdate: Boolean = false,
    val availableUpdate: AppUpdateInfo? = null,
    val downloadedApkPath: String? = null,
    val isDownloadingUpdate: Boolean = false,
    val updateDownloadProgress: Float = -1f,
    val updateStatusText: String? = null,
    val updateError: String? = null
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
    val turboDownloadEnabled: Boolean = true,
    val hasSavedCookies: Boolean = false,
    val is403Error: Boolean = false,
    val errorMessage: String? = null,
    val errorTechnicalDetails: String? = null,
    val snackbarMessage: String? = null,
    val updateState: AppUpdateUiState = AppUpdateUiState()
)

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val app = application as VideoLoaderApp
    private val engine = app.downloaderEngine
    private val historyStore = app.historyStore
    private val settingsPrefs = app.getSharedPreferences(SETTINGS_PREFS, Context.MODE_PRIVATE)

    private val _uiState = MutableStateFlow(
        MainUiState(
            turboDownloadEnabled = settingsPrefs.getBoolean(KEY_TURBO_DOWNLOAD, true),
            hasSavedCookies = CookieStorageManager.hasSavedCookies(app),
            updateState = AppUpdateUiState(
                autoCheckUpdates = settingsPrefs.getBoolean(KEY_AUTO_CHECK_UPDATES, true)
            )
        )
    )
    val uiState: StateFlow<MainUiState> = _uiState.asStateFlow()

    val history: StateFlow<List<DownloadedItem>> = historyStore.items.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = emptyList()
    )

    private var activeDownloadJob: Job? = null
    private var activePreviewJob: Job? = null
    private var activeAppUpdateJob: Job? = null
    private var lastNotificationUpdateMs: Long = 0L
    private var pendingInstallAfterPermission: File? = null

    init {
        if (_uiState.value.updateState.autoCheckUpdates) {
            checkForAppUpdate(silent = true)
        }
    }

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
                errorTechnicalDetails = null,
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
                errorTechnicalDetails = null,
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
                errorTechnicalDetails = null,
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
        CookieStorageManager.clearCookies(app)
        _uiState.update {
            it.copy(
                hasSavedCookies = false,
                snackbarMessage = "Cookies очищены"
            )
        }
    }

    fun setTurboDownloadEnabled(enabled: Boolean) {
        settingsPrefs.edit().putBoolean(KEY_TURBO_DOWNLOAD, enabled).apply()
        _uiState.update { it.copy(turboDownloadEnabled = enabled) }
    }

    fun setAutoCheckUpdates(enabled: Boolean) {
        settingsPrefs.edit().putBoolean(KEY_AUTO_CHECK_UPDATES, enabled).apply()
        _uiState.update {
            it.copy(updateState = it.updateState.copy(autoCheckUpdates = enabled))
        }
    }

    fun checkForAppUpdate(silent: Boolean = false) {
        if (_uiState.value.updateState.isCheckingUpdate) return

        viewModelScope.launch {
            _uiState.update { state ->
                state.copy(
                    updateState = state.updateState.copy(
                        isCheckingUpdate = true,
                        updateError = if (silent) state.updateState.updateError else null,
                        updateStatusText = if (silent) state.updateState.updateStatusText else null
                    )
                )
            }

            try {
                when (val result = AppUpdater.checkForUpdate()) {
                    is UpdateCheckResult.UpdateAvailable -> {
                        val sameTag = _uiState.value.updateState.availableUpdate?.versionTag == result.info.versionTag
                        _uiState.update { state ->
                            state.copy(
                                updateState = state.updateState.copy(
                                    isCheckingUpdate = false,
                                    availableUpdate = result.info,
                                    downloadedApkPath = if (sameTag) state.updateState.downloadedApkPath else null,
                                    updateStatusText = null,
                                    updateError = null
                                ),
                                snackbarMessage = if (!silent) {
                                    "Найдено обновление ${result.info.versionTag}"
                                } else {
                                    state.snackbarMessage
                                }
                            )
                        }
                    }

                    is UpdateCheckResult.UpToDate -> {
                        _uiState.update { state ->
                            state.copy(
                                updateState = state.updateState.copy(
                                    isCheckingUpdate = false,
                                    availableUpdate = null,
                                    downloadedApkPath = null,
                                    updateError = null,
                                    updateStatusText = if (!silent) {
                                        val latestInfo = result.latestTag?.let { " (последний релиз: $it)" }.orEmpty()
                                        "Установлена актуальная версия v${result.currentVersion}$latestInfo"
                                    } else {
                                        state.updateState.updateStatusText
                                    }
                                )
                            )
                        }
                    }
                }
            } catch (e: Exception) {
                _uiState.update { state ->
                    state.copy(
                        updateState = state.updateState.copy(
                            isCheckingUpdate = false,
                            updateError = if (!silent) {
                                "Не удалось проверить обновления: ${e.localizedMessage ?: "ошибка сети"}"
                            } else {
                                state.updateState.updateError
                            }
                        )
                    )
                }
            }
        }
    }

    fun downloadAndInstallAppUpdate() {
        val currentUpdate = _uiState.value.updateState
        if (currentUpdate.isDownloadingUpdate) return
        val release = currentUpdate.availableUpdate ?: return

        // If already downloaded, launch installer immediately
        val existingPath = currentUpdate.downloadedApkPath
        if (existingPath != null) {
            val file = File(existingPath)
            if (file.exists() && file.length() > 0L) {
                triggerApkInstall(file)
                return
            }
        }

        activeAppUpdateJob = viewModelScope.launch {
            _uiState.update { state ->
                state.copy(
                    updateState = state.updateState.copy(
                        isDownloadingUpdate = true,
                        updateDownloadProgress = -1f,
                        updateError = null,
                        updateStatusText = null
                    )
                )
            }

            try {
                val apkFile = AppUpdater.downloadUpdateApk(app, release) { progress ->
                    _uiState.update { state ->
                        state.copy(
                            updateState = state.updateState.copy(updateDownloadProgress = progress)
                        )
                    }
                }

                _uiState.update { state ->
                    state.copy(
                        updateState = state.updateState.copy(
                            isDownloadingUpdate = false,
                            updateDownloadProgress = 100f,
                            downloadedApkPath = apkFile.absolutePath
                        )
                    )
                }

                triggerApkInstall(apkFile)
            } catch (_: CancellationException) {
                _uiState.update { state ->
                    state.copy(
                        updateState = state.updateState.copy(
                            isDownloadingUpdate = false,
                            updateDownloadProgress = -1f
                        ),
                        snackbarMessage = "Загрузка обновления отменена"
                    )
                }
            } catch (e: Exception) {
                _uiState.update { state ->
                    state.copy(
                        updateState = state.updateState.copy(
                            isDownloadingUpdate = false,
                            updateDownloadProgress = -1f,
                            updateError = "Ошибка скачивания APK: ${e.localizedMessage ?: "ошибка сети"}"
                        )
                    )
                }
            }
        }
    }

    fun cancelAppUpdateDownload() {
        activeAppUpdateJob?.cancel()
        activeAppUpdateJob = null
        _uiState.update { state ->
            state.copy(
                updateState = state.updateState.copy(
                    isDownloadingUpdate = false,
                    updateDownloadProgress = -1f
                )
            )
        }
    }

    fun onHostResumed() {
        val pending = pendingInstallAfterPermission ?: return
        if (pending.exists() && pending.length() > 0L) {
            if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.O ||
                app.packageManager.canRequestPackageInstalls()
            ) {
                pendingInstallAfterPermission = null
                triggerApkInstall(pending)
            }
        } else {
            pendingInstallAfterPermission = null
        }
    }

    private fun triggerApkInstall(apkFile: File) {
        try {
            when (AppUpdater.launchApkInstaller(app, apkFile)) {
                InstallLaunchResult.InstallerOpened -> {
                    pendingInstallAfterPermission = null
                }

                InstallLaunchResult.NeedsUnknownSourcesPermission -> {
                    pendingInstallAfterPermission = apkFile
                    _uiState.update {
                        it.copy(
                            snackbarMessage = "Разрешите установку обновлений для VideoLoader — установка продолжится автоматически"
                        )
                    }
                }
            }
        } catch (e: Exception) {
            _uiState.update { state ->
                state.copy(
                    updateState = state.updateState.copy(
                        updateError = "Не удалось открыть установщик: ${e.localizedMessage ?: "ошибка"}"
                    )
                )
            }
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

        activePreviewJob?.cancel()
        activePreviewJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    urlInput = extracted,
                    detectedPlatform = PlatformDetector.detectPlatform(extracted),
                    isLoadingInfo = true,
                    errorMessage = null,
                    errorTechnicalDetails = null,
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
            } catch (_: CancellationException) {
                _uiState.update { it.copy(isLoadingInfo = false) }
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                val ex = if (t is Exception) t else RuntimeException(t.message ?: t.javaClass.simpleName, t)
                val is403 = isAccessOr403Error(ex)
                _uiState.update {
                    it.copy(
                        isLoadingInfo = false,
                        is403Error = is403,
                        errorMessage = formatUserFriendlyError(ex),
                        errorTechnicalDetails = extractTechnicalDetails(ex)
                    )
                }
            }
        }
    }

    fun startDownload() {
        if (_uiState.value.activeDownload != null) return

        // Cancel any lingering preview check so it never blocks downloading
        activePreviewJob?.cancel()
        activePreviewJob = null
        _uiState.update { it.copy(isLoadingInfo = false) }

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
                    errorTechnicalDetails = null,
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
                    turboEnabled = _uiState.value.turboDownloadEnabled,
                    processId = processId
                ) { progress, eta, line ->
                    val parsed = ProgressParser.parse(progress, eta, line)
                    _uiState.update { state ->
                        val current = state.activeDownload ?: return@update state
                        state.copy(
                            activeDownload = current.copy(
                                progressPercent = if (parsed.progressPercent >= 0f) {
                                    parsed.progressPercent
                                } else {
                                    current.progressPercent
                                },
                                etaSeconds = parsed.etaSeconds,
                                statusLine = parsed.statusText
                            )
                        )
                    }

                    val now = SystemClock.elapsedRealtime()
                    if (now - lastNotificationUpdateMs >= 500L || parsed.progressPercent >= 100f) {
                        lastNotificationUpdateMs = now
                        val intProgress = if (parsed.progressPercent >= 0f) {
                            parsed.progressPercent.toInt().coerceIn(0, 100)
                        } else {
                            -1
                        }
                        DownloadForegroundService.updateProgress(
                            context = app,
                            title = initialTitle,
                            progress = intProgress,
                            statusText = parsed.statusText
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
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                val wasCancelled = _uiState.value.activeDownload == null
                val ex = if (t is Exception) t else RuntimeException(t.message ?: t.javaClass.simpleName, t)
                val is403 = !wasCancelled && isAccessOr403Error(ex)
                _uiState.update {
                    it.copy(
                        activeDownload = null,
                        is403Error = is403,
                        errorMessage = if (wasCancelled) null else formatUserFriendlyError(ex),
                        errorTechnicalDetails = if (wasCancelled) null else extractTechnicalDetails(ex),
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

    private fun isAccessOr403Error(e: Exception): Boolean {
        val msg = e.message.orEmpty()
        return msg.contains("403", ignoreCase = true) ||
            msg.contains("Forbidden", ignoreCase = true) ||
            msg.contains("Sign in", ignoreCase = true) ||
            msg.contains("bot", ignoreCase = true) ||
            msg.contains("Private video", ignoreCase = true)
    }

    private fun extractTechnicalDetails(e: Exception): String {
        val raw = e.message?.trim().orEmpty()
        if (raw.isBlank()) return e.javaClass.simpleName
        val relevantLines = raw.lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .takeLast(3)
            .joinToString("\n")
        return "${e.javaClass.simpleName}: ${relevantLines.take(260)}"
    }

    private fun formatUserFriendlyError(e: Exception): String {
        val msg = e.message.orEmpty()
        return when {
            msg.contains("403", ignoreCase = true) || msg.contains("Forbidden", ignoreCase = true) ->
                "Сайт вернул ошибку 403 (доступ ограничен). Нажмите «Обновить yt-dlp» или войдите на сайт через «Cookies» ниже (для YouTube также проверьте VPN/сеть)."
            msg.contains("Unable to resolve host", ignoreCase = true) ||
                msg.contains("Failed to resolve", ignoreCase = true) ||
                msg.contains("Network is unreachable", ignoreCase = true) ||
                msg.contains("timed out", ignoreCase = true) ||
                msg.contains("Таймаут подключения", ignoreCase = true) ->
                "Нет подключения или истёк таймаут. Если приложение в Samsung Knox / Защищённой папке — включите VPN прямо внутри Защищённой папки."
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
                "Произошла неизвестная ошибка. Попробуйте обновить yt-dlp (в настройках или сверху)."
        }
    }

    companion object {
        private const val SETTINGS_PREFS = "videoloader_settings"
        private const val KEY_AUTO_CHECK_UPDATES = "auto_check_updates"
        private const val KEY_TURBO_DOWNLOAD = "turbo_download_enabled"
    }
}

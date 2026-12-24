package com.videoloader.app

import android.app.Application
import com.videoloader.app.data.DownloadHistoryStore
import com.videoloader.app.engine.CookieStorageManager
import com.videoloader.app.engine.VideoDownloaderEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class VideoLoaderApp : Application() {

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    lateinit var downloaderEngine: VideoDownloaderEngine
        private set

    lateinit var historyStore: DownloadHistoryStore
        private set

    override fun onCreate() {
        super.onCreate()
        CookieStorageManager.purgeLegacyPlaintext(this)
        downloaderEngine = VideoDownloaderEngine(this)
        historyStore = DownloadHistoryStore(this)

        // Warm up embedded Python + yt-dlp + FFmpeg and auto-update yt-dlp to Nightly if stale
        appScope.launch {
            runCatching {
                downloaderEngine.ensureInitialized()
                downloaderEngine.autoUpdateIfStale()
            }
        }
    }
}

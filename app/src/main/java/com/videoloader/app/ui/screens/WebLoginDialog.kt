package com.videoloader.app.ui.screens

import android.annotation.SuppressLint
import android.net.Uri
import android.os.Build
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import com.videoloader.app.engine.CookieStorageManager
import com.videoloader.app.model.VideoPlatform
import java.util.Locale

private val allowedWebLoginHosts = setOf(
    "youtube.com",
    "google.com",
    "gstatic.com",
    "googleusercontent.com",
    "vk.com",
    "vk.ru",
    "vkvideo.ru",
    "mail.ru",
    "ok.ru",
    "odnoklassniki.ru",
    "rutube.ru"
)

internal fun isAllowedLoginUri(uri: Uri?): Boolean {
    if (uri == null) return false
    if (!uri.scheme.equals("https", ignoreCase = true)) return false
    val host = uri.host?.lowercase(Locale.US)?.removePrefix("www.") ?: return false
    return allowedWebLoginHosts.any { allowed ->
        host == allowed || host.endsWith(".$allowed")
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun WebLoginDialog(
    initialPlatform: VideoPlatform?,
    hasSavedCookies: Boolean,
    onDismiss: () -> Unit,
    onCookiesSaved: (Int) -> Unit,
    onCookiesCleared: () -> Unit
) {
    val context = LocalContext.current
    var selectedPlatform by remember {
        mutableStateOf(
            if (initialPlatform != null && initialPlatform != VideoPlatform.OTHER) {
                initialPlatform
            } else {
                VideoPlatform.YOUTUBE
            }
        )
    }

    val targetUrl = remember(selectedPlatform) {
        when (selectedPlatform) {
            VideoPlatform.YOUTUBE -> "https://m.youtube.com"
            VideoPlatform.VK -> "https://vk.com"
            VideoPlatform.OK -> "https://m.ok.ru"
            VideoPlatform.RUTUBE -> "https://rutube.ru"
            VideoPlatform.OTHER -> "https://m.youtube.com"
        }
    }

    var webViewRef by remember { mutableStateOf<WebView?>(null) }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        // Prevent screenshots/screen recording while user enters credentials
        val dialogWindow = (LocalView.current.parent as? DialogWindowProvider)?.window
        DisposableEffect(dialogWindow) {
            dialogWindow?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            onDispose {
                dialogWindow?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            }
        }

        Scaffold(
            modifier = Modifier.fillMaxSize(),
            topBar = {
                TopAppBar(
                    title = {
                        Text(
                            text = "Защищённый вход (Cookies)",
                            fontWeight = FontWeight.SemiBold
                        )
                    },
                    navigationIcon = {
                        IconButton(onClick = onDismiss) {
                            Icon(Icons.Default.Close, contentDescription = "Закрыть")
                        }
                    }
                )
            },
            bottomBar = {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(12.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (hasSavedCookies) {
                        OutlinedButton(
                            onClick = {
                                CookieStorageManager.clearCookies(context)
                                onCookiesCleared()
                                onDismiss()
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Сбросить")
                        }
                    }
                    Button(
                        onClick = {
                            val savedCount = CookieStorageManager.syncFromWebView(context)
                            onCookiesSaved(savedCount)
                            onDismiss()
                        },
                        modifier = Modifier.weight(1.4f)
                    ) {
                        Text("Сохранить зашифрованно")
                    }
                }
            }
        ) { innerPadding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    VideoPlatform.primaryPlatforms.forEach { platform ->
                        FilterChip(
                            selected = selectedPlatform == platform,
                            onClick = {
                                selectedPlatform = platform
                                webViewRef?.loadUrl(
                                    when (platform) {
                                        VideoPlatform.YOUTUBE -> "https://m.youtube.com"
                                        VideoPlatform.VK -> "https://vk.com"
                                        VideoPlatform.OK -> "https://m.ok.ru"
                                        VideoPlatform.RUTUBE -> "https://rutube.ru"
                                        VideoPlatform.OTHER -> "https://m.youtube.com"
                                    }
                                )
                            },
                            label = { Text(platform.shortName) }
                        )
                    }
                }

                Text(
                    text = "Регистрация в приложении не требуется. Вход нужен только для приватных видео или обхода 403. Cookies шифруются ключом AES-256 в Android Keystore и никуда не передаются.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp)
                )

                Spacer(Modifier.width(4.dp))

                AndroidView(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    factory = { ctx ->
                        WebView(ctx).apply {
                            CookieManager.getInstance().setAcceptCookie(true)
                            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            settings.allowFileAccess = false
                            settings.allowContentAccess = false
                            settings.javaScriptCanOpenWindowsAutomatically = false
                            settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                                settings.safeBrowsingEnabled = true
                            }
                            settings.userAgentString =
                                "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

                            webViewClient = object : WebViewClient() {
                                override fun shouldOverrideUrlLoading(
                                    view: WebView?,
                                    request: WebResourceRequest?
                                ): Boolean {
                                    // Block non-HTTPS schemes and untrusted/phishing domains
                                    return !isAllowedLoginUri(request?.url)
                                }
                            }
                            webChromeClient = WebChromeClient()
                            loadUrl(targetUrl)
                            webViewRef = this
                        }
                    },
                    onRelease = { webView ->
                        webView.stopLoading()
                        webView.destroy()
                    }
                )
            }
        }
    }
}

package com.cloudmail.app

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import java.io.ByteArrayInputStream

/** Isolated email renderer: no script, bridges, file access, navigation, forms or mixed content. */
@Composable actual fun HtmlMessage(html: String, loadImages: Boolean, modifier: Modifier) {
    var expanded by remember(html) { mutableStateOf(false) }
    var pendingLink by remember(html) { mutableStateOf<String?>(null) }
    val context = LocalContext.current
    Column(modifier) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), horizontalArrangement = Arrangement.End) {
            TextButton(onClick = { expanded = true }) { Text("Read full screen") }
        }
        MailWebView(html, loadImages, Modifier.fillMaxWidth().weight(1f)) { pendingLink = it }
    }
    if (expanded) {
        Dialog(onDismissRequest = { expanded = false }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            Surface(Modifier.fillMaxSize()) {
                Column(Modifier.safeDrawingPadding()) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), horizontalArrangement = Arrangement.End) {
                        TextButton(onClick = { expanded = false }) { Text("Close full screen") }
                    }
                    MailWebView(html, loadImages, Modifier.fillMaxWidth().weight(1f)) { pendingLink = it }
                }
            }
        }
    }
    pendingLink?.let { url ->
        AlertDialog(
            onDismissRequest = { pendingLink = null },
            title = { Text("Open external link?") },
            text = { SelectionContainer { Text(url, style = MaterialTheme.typography.bodySmall) } },
            confirmButton = {
                TextButton(onClick = {
                    pendingLink = null
                    runCatching {
                        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        context.startActivity(intent)
                    }
                }) { Text("Open in browser") }
            },
            dismissButton = { TextButton(onClick = { pendingLink = null }) { Text("Cancel") } }
        )
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun MailWebView(
    html: String,
    loadImages: Boolean,
    modifier: Modifier,
    onExternalLink: (String) -> Unit
) {
    var failed by remember(html) { mutableStateOf(false) }
    if (failed) {
        Text("The HTML renderer stopped. Switch to Plain text to continue reading.", modifier.padding(16.dp))
        return
    }
    val colors = MaterialTheme.colorScheme
    fun Color.cssColor() = "#" + (toArgb() and 0x00ffffff).toString(16).padStart(6, '0')
    val foreground = colors.onSurface.cssColor()
    val background = colors.surface.cssColor()
    val link = colors.primary.cssColor()
    val isDark = colors.surface.luminance() < 0.5f
    val colorSchemeMeta = if (isDark) "dark" else "light"
    val images = if (loadImages) "data: https:" else "data:"
    val csp = "default-src 'none'; script-src 'none'; img-src $images; style-src 'unsafe-inline'; font-src 'none'; connect-src 'none'; frame-src 'none'; object-src 'none'; form-action 'none'; base-uri 'none'; media-src 'none'"
    // CSP precedes attacker-controlled markup. JavaScript is additionally disabled at engine level.
    val content = remember(html, images, foreground, background, link, colorSchemeMeta) {
        "<!doctype html><html><head><meta name=\"viewport\" content=\"width=device-width,initial-scale=1\"><meta name=\"color-scheme\" content=\"$colorSchemeMeta\"><meta http-equiv=\"Content-Security-Policy\" content=\"$csp\"><style>html,body{height:auto!important;max-height:none!important;overflow-y:visible!important}pre,code{white-space:pre-wrap;overflow-wrap:anywhere}body{font-family:system-ui,sans-serif;line-height:1.5;overflow-wrap:anywhere;margin:12px 14px 28px 14px;color:$foreground;background-color:$background}a{color:$link}img{max-width:100%;height:auto}table{max-width:100%}</style></head><body>$html</body></html>"
    }
    val currentOnExternalLink by rememberUpdatedState(onExternalLink)
    AndroidView(modifier = modifier, factory = { context ->
        WebView(context).apply {
            setBackgroundColor(android.graphics.Color.TRANSPARENT)
            settings.apply {
                javaScriptEnabled = false; domStorageEnabled = false; databaseEnabled = false
                allowFileAccess = false; allowContentAccess = false; setSupportMultipleWindows(false)
                javaScriptCanOpenWindowsAutomatically = false; mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
                useWideViewPort = true; loadWithOverviewMode = true
                setSupportZoom(true); builtInZoomControls = true; displayZoomControls = false
                loadsImagesAutomatically = true
            }
            android.webkit.CookieManager.getInstance().setAcceptThirdPartyCookies(this, false)
        }
    }, update = { view ->
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            view.settings.isAlgorithmicDarkeningAllowed = isDark
        }
        view.webViewClient = object : WebViewClient() {
            override fun onRenderProcessGone(view: WebView?, detail: android.webkit.RenderProcessGoneDetail?): Boolean {
                view?.tag = "cloudmail-renderer-gone"
                failed = true
                return true
            }
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val url = request?.url
                if (url != null && request.isForMainFrame && safeExternalHttps(url)) {
                    currentOnExternalLink(url.toString())
                }
                return true
            }
            @Deprecated("Legacy navigation hook") override fun shouldOverrideUrlLoading(view: WebView?, url: String?) = true
            override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                val url = request?.url ?: return blocked()
                if (url.scheme == "data") return null
                if (loadImages && url.scheme == "https" && !request.isForMainFrame && !privateHost(url.host.orEmpty())) return null
                return blocked()
            }
            private fun blocked() = WebResourceResponse("text/plain", "UTF-8", ByteArrayInputStream(ByteArray(0)))
        }
        if (view.tag != content) { view.tag = content; view.loadDataWithBaseURL("https://email.invalid/", content, "text/html", "UTF-8", null) }
    }, onRelease = {
        if (it.tag != "cloudmail-renderer-gone") { it.stopLoading(); it.loadUrl("about:blank") }
        it.destroy()
    })
}

private fun safeExternalHttps(uri: Uri): Boolean {
    if (!uri.scheme.equals("https", ignoreCase = true)) return false
    val host = uri.host?.takeIf { it.isNotBlank() } ?: return false
    return !privateHost(host)
}

private fun privateHost(host: String): Boolean {
    val value = host.lowercase().trimEnd('.')
    return value == "localhost" || value.endsWith(".localhost") || value.endsWith(".local") || value == "0.0.0.0" || value == "::1" || value.startsWith("127.") || value.startsWith("10.") || value.startsWith("192.168.") || value.startsWith("169.254.") || Regex("172\\.(1[6-9]|2[0-9]|3[01])\\..*").matches(value) || value.startsWith("fc", true) && value.contains(':') || value.startsWith("fd", true) && value.contains(':')
}

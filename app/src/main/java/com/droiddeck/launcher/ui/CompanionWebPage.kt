package com.droiddeck.launcher.ui

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.HapticFeedbackConstants
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.MimeTypeMap
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.viewinterop.AndroidView
import com.droiddeck.launcher.R
import com.droiddeck.launcher.companion.CompanionBridge
import com.droiddeck.launcher.companion.CompanionGameFiles
import com.droiddeck.launcher.companion.CompanionManifest
import com.droiddeck.launcher.companion.CompanionStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue

private const val TAG = "CompanionPage"
private const val MAX_BATCH = 256

/** A package's page, drawn in a WebView that can reach only the package, the game's files (if allowed) and the bridge. */
@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun CompanionWebPage(pkg: CompanionStore.Installed, appId: Long) {
    val context = LocalContext.current
    val manifest = pkg.manifest
    val background = MaterialTheme.colorScheme.background.toArgb()
    val bridge = remember(pkg) { manifest.link?.let(::CompanionBridge) }
    var loaded by remember(pkg) { mutableStateOf(false) }
    var status by remember(pkg) { mutableStateOf(CompanionBridge.Status.WAITING) }
    val gameDir = remember(pkg, appId) {
        if (CompanionManifest.GAME_FILES_READ in manifest.permissions) CompanionGameFiles.gameDir(context, appId) else null
    }
    val web = remember(pkg) { companionWebView(context, pkg, appId, gameDir, bridge, background) { loaded = true } }
    val inbox = remember(pkg) { Inbox(web) }
    DisposableEffect(web) {
        onDispose {
            bridge?.close()
            web.destroy()
        }
    }
    LaunchedEffect(bridge, loaded) {
        if (bridge == null || !loaded) return@LaunchedEffect
        withContext(Dispatchers.IO) {
            bridge.run(
                onStatus = { s ->
                    status = s
                    web.post { web.evaluateJavascript("window.droiddeck&&droiddeck._status('${s.name.lowercase()}')", null) }
                },
                onMessage = inbox::add,
            )
        }
    }
    Box(Modifier.fillMaxSize()) {
        AndroidView({ web }, Modifier.fillMaxSize())
        if (status == CompanionBridge.Status.PORT_BUSY) {
            PanelNote(stringResource(R.string.companion_port_busy, manifest.link?.port ?: 0))
        }
    }
}

/** Hands messages to the page in batches, at most once per frame, so a chatty mod cannot flood the main thread. */
private class Inbox(private val web: WebView) {
    private val queue = ConcurrentLinkedQueue<String>()
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var scheduled = false

    fun add(message: String) {
        queue.add(message)
        if (scheduled) return
        scheduled = true
        main.postDelayed(::flush, 16)
    }

    private fun flush() {
        scheduled = false
        val batch = JSONArray()
        while (batch.length() < MAX_BATCH) batch.put(queue.poll() ?: break)
        if (batch.length() > 0) web.evaluateJavascript("window.droiddeck&&droiddeck._receive($batch)", null)
        if (queue.isNotEmpty() && !scheduled) {
            scheduled = true
            main.postDelayed(::flush, 16)
        }
    }
}

@SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
private fun companionWebView(
    context: Context, pkg: CompanionStore.Installed, appId: Long, gameDir: File?, bridge: CompanionBridge?, background: Int, onLoaded: () -> Unit,
): WebView {
    val manifest = pkg.manifest
    val origin = "https://${manifest.id}.companion.droiddeck"
    // Package authors inspect their page with chrome://inspect when the device's debugging tools are on.
    if (com.droiddeck.launcher.agent.AgentAccess.commandsAllowed(context)) WebView.setWebContentsDebuggingEnabled(true)
    val web = WebView(context)
    // With AndroidView's default WRAP_CONTENT, WebView sizes the page to its content and `height: 100%` resolves to 0.
    web.layoutParams = android.view.ViewGroup.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.MATCH_PARENT)
    web.settings.apply {
        javaScriptEnabled = true
        domStorageEnabled = true
        allowFileAccess = false
        allowContentAccess = false
        mediaPlaybackRequiresUserGesture = false
    }
    web.setBackgroundColor(background)
    // The game keeps the controller: the page is for touch only.
    web.isFocusable = false
    web.isFocusableInTouchMode = false
    web.addJavascriptInterface(object {
        @JavascriptInterface
        fun send(text: String): Boolean = CompanionManifest.COMMANDS in manifest.permissions && bridge?.send(text) == true

        @JavascriptInterface
        fun info(): String = JSONObject()
            .put("appId", appId).put("id", manifest.id).put("version", manifest.version)
            .put("gameFiles", gameDir != null).put("commands", CompanionManifest.COMMANDS in manifest.permissions)
            .toString()

        @JavascriptInterface
        fun haptic(ms: Int) {
            web.post { web.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY) }
        }
    }, "DroidDeckHost")
    web.webViewClient = object : WebViewClient() {
        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse {
            val url = request.url
            if (url.scheme != "https" || url.host != "${manifest.id}.companion.droiddeck") return notFound()
            val path = url.path.orEmpty()
            return when {
                path == "/droiddeck/bridge.js" -> response("bridge.js", context.assets.open("companion/bridge.js"))
                path.startsWith("/game/") -> gameDir?.let { serve(it, path.removePrefix("/game/")) } ?: notFound()
                path.startsWith("/page/") -> serve(pkg.dir, path.removePrefix("/page/"))
                else -> notFound()
            }
        }

        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true

        override fun onPageFinished(view: WebView, url: String) = onLoaded()
    }
    web.webChromeClient = object : WebChromeClient() {
        override fun onConsoleMessage(message: ConsoleMessage): Boolean {
            Log.i(TAG, "${manifest.id} ${message.messageLevel()}: ${message.message().take(400)} (${message.sourceId().substringAfterLast('/')}:${message.lineNumber()})")
            return true
        }
    }
    web.loadUrl("$origin/page/${manifest.page}")
    return web
}

private fun serve(root: File, rel: String): WebResourceResponse {
    val base = root.canonicalFile
    val file = File(base, rel).canonicalFile
    if (!file.path.startsWith(base.path + File.separator) || !file.isFile) return notFound()
    return response(file.name, file.inputStream())
}

private fun response(name: String, body: java.io.InputStream): WebResourceResponse {
    val ext = name.substringAfterLast('.', "").lowercase()
    val mime = when (ext) {
        "js", "mjs" -> "text/javascript"
        "wasm" -> "application/wasm"
        "json" -> "application/json"
        else -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
    }
    return WebResourceResponse(mime, if (mime.startsWith("text/") || mime == "application/json") "utf-8" else null, 200, "OK",
        mapOf("Cache-Control" to "no-cache"), body)
}

private fun notFound() = WebResourceResponse("text/plain", "utf-8", 404, "Not Found", emptyMap(), java.io.ByteArrayInputStream(ByteArray(0)))

package jp.nuits.echomuse.audio

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import java.io.ByteArrayInputStream
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject

internal class KomeTtsWebEngine(context: Context) {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val ready = CompletableDeferred<Unit>()
    private val pending = ConcurrentHashMap<String, CompletableDeferred<ByteArray>>()
    @Volatile private var closed = false

    val view = WebView(context)

    init {
        check(Looper.myLooper() == Looper.getMainLooper()) { "WebView must be created on the main thread" }
        view.settings.apply {
            javaScriptEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            domStorageEnabled = false
            setSupportZoom(false)
        }
        view.addJavascriptInterface(Bridge(), "KomeBridge")
        view.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse =
                serveLocalAsset(request.url)

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                request.url.scheme != "https" || request.url.host != LOCAL_HOST

            override fun onReceivedError(
                view: WebView,
                request: WebResourceRequest,
                error: android.webkit.WebResourceError,
            ) {
                if (request.isForMainFrame && request.url.host == LOCAL_HOST) {
                    failReady(IOException("Local Kome-TTS asset load failed (${error.errorCode})"))
                }
            }
        }
        view.loadUrl(BASE_URL)
    }

    suspend fun synthesize(text: String): ByteArray = withTimeout(30_000L) {
        ready.await()
        if (closed) throw CancellationException("Kome-TTS WebView is closed")
        val requestId = UUID.randomUUID().toString()
        val result = CompletableDeferred<ByteArray>()
        pending[requestId] = result
        try {
            withContext(Dispatchers.Main.immediate) {
                if (closed) throw CancellationException("Kome-TTS WebView is closed")
                val script = "window.komeSpeak(${JSONObject.quote(requestId)}, ${JSONObject.quote(text)});"
                view.evaluateJavascript(script, null)
            }
            result.await()
        } finally {
            pending.remove(requestId)
        }
    }

    fun close() {
        if (closed) return
        closed = true
        pending.values.forEach { it.cancel(CancellationException("Kome-TTS WebView closed")) }
        pending.clear()
        ready.cancel(CancellationException("Kome-TTS WebView closed"))
        mainHandler.post {
            view.stopLoading()
            view.loadUrl("about:blank")
            view.removeJavascriptInterface("KomeBridge")
            view.destroy()
        }
    }

    private fun serveLocalAsset(uri: Uri): WebResourceResponse {
        if (uri.scheme != "https" || uri.host != LOCAL_HOST) return forbiddenResponse()
        val name = uri.path?.removePrefix("/kome-tts/")?.takeIf { it in ASSETS } ?: return notFoundResponse()
        return try {
            val mime = when {
                name.endsWith(".html") -> "text/html"
                name.endsWith(".js") -> "text/javascript"
                name.endsWith(".wasm") -> "application/wasm"
                else -> "application/octet-stream"
            }
            WebResourceResponse(mime, if (name.endsWith(".wasm") || name.endsWith(".lzma") || name.endsWith(".gguf")) null else "UTF-8",
                appContext.assets.open("kome-tts/$name"))
        } catch (_: IOException) {
            notFoundResponse()
        }
    }

    private fun failReady(error: Exception) {
        if (!ready.isCompleted) ready.completeExceptionally(error)
    }

    private inner class Bridge {
        @JavascriptInterface
        fun onReady() {
            ready.complete(Unit)
        }

        @JavascriptInterface
        fun onInitError(message: String) {
            failReady(IllegalStateException(message.take(160)))
        }

        @JavascriptInterface
        fun onAudio(requestId: String, encodedWav: String) {
            val result = pending[requestId] ?: return
            if (encodedWav.length > MAX_BASE64_CHARS) {
                result.completeExceptionally(IOException("Kome-TTS audio exceeds the size limit"))
                return
            }
            try {
                val wav = Base64.decode(encodedWav, Base64.DEFAULT)
                if (wav.size > MAX_WAV_BYTES) throw IOException("Kome-TTS audio exceeds the size limit")
                result.complete(wav)
            } catch (e: Exception) {
                result.completeExceptionally(e)
            }
        }

        @JavascriptInterface
        fun onError(requestId: String, message: String) {
            pending[requestId]?.completeExceptionally(IllegalStateException(message.take(160)))
        }
    }

    private fun forbiddenResponse() = WebResourceResponse(
        "text/plain", "UTF-8", 403, "Forbidden", emptyMap(), ByteArrayInputStream(ByteArray(0)),
    )

    private fun notFoundResponse() = WebResourceResponse(
        "text/plain", "UTF-8", 404, "Not Found", emptyMap(), ByteArrayInputStream(ByteArray(0)),
    )

    private companion object {
        const val LOCAL_HOST = "echo-muse-kome.local"
        const val BASE_URL = "https://$LOCAL_HOST/kome-tts/index.html"
        const val MAX_WAV_BYTES = 2 * 1024 * 1024
        const val MAX_BASE64_CHARS = (MAX_WAV_BYTES * 4 / 3) + 8
        val ASSETS = setOf(
            "index.html", "mini.js", "kome.wasm", "chibi-yomi-int4.gguf",
            "voice-30kb.lzma",
        )
    }
}

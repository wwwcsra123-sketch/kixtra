package com.drzenith.kixtra.net

import android.annotation.SuppressLint
import android.util.Log
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import com.drzenith.kixtra.App
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Runs fetch() inside a hidden kick.com WebView so Cloudflare sees a real browser. */
@SuppressLint("SetJavaScriptEnabled", "StaticFieldLeak")
object WebFetcher {
    private const val TAG = "KixtraWeb"
    private var webView: WebView? = null
    private var ready = CompletableDeferred<Unit>()
    /** kick.com itself didn't load (e.g. offline): requests can't work until it's loaded again. */
    private var failed = false
    private val scope = MainScope()
    private var releaseJob: Job? = null
    private val pending = ConcurrentHashMap<String, CompletableDeferred<Pair<Int, String>>>()

    class Bridge {
        @JavascriptInterface
        fun done(id: String, status: Int, body: String) {
            pending.remove(id)?.complete(status to body)
        }
    }

    private fun create(): WebView {
        ready = CompletableDeferred()
        failed = false
        CookieManager.getInstance().setAcceptCookie(true)
        val wv = WebView(App.instance)
        wv.settings.javaScriptEnabled = true
        wv.settings.domStorageEnabled = true
        wv.settings.blockNetworkImage = true
        wv.settings.mediaPlaybackRequiresUserGesture = true
        wv.settings.userAgentString = Http.BROWSER_UA
        wv.addJavascriptInterface(Bridge(), "KixtraBridge")
        wv.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView, url: String?) {
                view.evaluateJavascript("document.title") { title ->
                    val t = title ?: ""
                    if (!t.contains("Just a moment", ignoreCase = true) &&
                        !t.contains("Attention Required", ignoreCase = true)
                    ) {
                        ready.complete(Unit)
                    }
                }
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.isForMainFrame) failed = true
            }

            // Android can kill the page's process to free memory; unhandled, that takes the app with it.
            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                if (webView === view) webView = null
                view.destroy()
                return true
            }
        }
        wv.loadUrl("https://kick.com/")
        return wv
    }

    private suspend fun ensureReady(): WebView {
        val wv = withContext(Dispatchers.Main) {
            releaseJob?.cancel()
            val existing = webView
            if (existing != null && failed) {
                failed = false
                ready = CompletableDeferred()
                existing.loadUrl("https://kick.com/")
            }
            existing ?: create().also { webView = it }
        }
        if (withTimeoutOrNull(30_000) { ready.await() } == null) {
            Log.w(TAG, "kick.com did not finish loading in time; trying anyway")
        }
        return wv
    }

    /** A loaded web page takes a lot of memory: drop it when it hasn't been needed for a while. */
    private fun releaseWhenIdle() {
        scope.launch {
            releaseJob?.cancel()
            releaseJob = launch {
                delay(120_000) // longer than any request can take
                webView?.destroy()
                webView = null
            }
        }
    }

    suspend fun fetch(url: String, method: String, body: String?): Pair<Int, String> = try {
        fetchInPage(url, method, body)
    } finally {
        releaseWhenIdle()
    }

    private suspend fun fetchInPage(url: String, method: String, body: String?): Pair<Int, String> {
        val wv = ensureReady()
        val id = UUID.randomUUID().toString()
        val deferred = CompletableDeferred<Pair<Int, String>>()
        pending[id] = deferred
        val bodyPart = if (method == "POST") ", body: ${JSONObject.quote(body ?: "{}")}" else ""
        val js = """
            (function(){
              fetch(${JSONObject.quote(url)}, {
                method: ${JSONObject.quote(method)},
                credentials: 'include',
                headers: {'Accept': 'application/json', 'Content-Type': 'application/json'}$bodyPart
              }).then(function(r){ return r.text().then(function(t){ KixtraBridge.done(${JSONObject.quote(id)}, r.status, t); }); })
                .catch(function(e){ KixtraBridge.done(${JSONObject.quote(id)}, -1, String(e)); });
            })();
        """.trimIndent()
        withContext(Dispatchers.Main) { wv.evaluateJavascript(js, null) }
        return withTimeoutOrNull(25_000) { deferred.await() } ?: run {
            pending.remove(id)
            -1 to "timeout"
        }
    }
}

package com.aidokukit.abi

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import com.aidokukit.runtime.HandleStore
import com.aidokukit.runtime.WamrEngine
import org.json.JSONObject
import org.json.JSONTokener
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Implements Aidoku's `js` WASM host imports using Android's Chromium V8 [WebView]
 * for both `context_*` (full ES2024+ JS execution) and `webview_*` + [CookieManager].
 */
internal class AidokuJsHandler(
    private val context: Context?,
    private val handles: HandleStore,
    private val instanceHandleProvider: () -> Long,
) {
    private val mainHandler = Handler(Looper.getMainLooper())

    internal class WebViewHolder(
        val webView: WebView,
        @Volatile var pageLoaded: Boolean = false,
        var loadLatch: CountDownLatch? = null,
        val userScripts: MutableList<String> = mutableListOf(),
        var currentUrl: String = "",
    )

    fun handle(func: String, args: IntArray): Int {
        return when (func) {
            "context_create" -> createWebView(loadBlank = true)
            "context_eval", "context_eval_async" -> {
                val holder = handles.getTyped<WebViewHolder>(args[0]) ?: return -2
                val script = readUtf8(args[1], args[2])
                val raw = evalInWebView(holder.webView, script)
                val decoded = unwrapJsResult(raw)
                handles.put(decoded.toByteArray(Charsets.UTF_8))
            }
            "context_get" -> {
                val holder = handles.getTyped<WebViewHolder>(args[0]) ?: return -2
                val name = readUtf8(args[1], args[2])
                val quotedName = JSONObject.quote(name)
                val expr = "(function(){var v=globalThis[$quotedName];" +
                    "if(v===undefined)return '__AIDOKU_UNDEF__';" +
                    "return typeof v==='string'?v:JSON.stringify(v);})()"
                val raw = evalInWebView(holder.webView, expr)
                val decoded = unwrapJsResult(raw)
                if (decoded == "__AIDOKU_UNDEF__") return -1
                handles.put(decoded.toByteArray(Charsets.UTF_8))
            }
            "webview_create" -> createWebView(loadBlank = false)
            "webview_set_rule_list" -> 0
            "webview_load" -> {
                val holder = handles.getTyped<WebViewHolder>(args[0]) ?: return -2
                val net = handles.getTyped<AidokuHostBridge.NetState>(args[1]) ?: return -5
                runOnMainSync {
                    holder.pageLoaded = false
                    holder.loadLatch = CountDownLatch(1)
                    holder.currentUrl = net.url
                    holder.webView.loadUrl(net.url, net.headers)
                }
                0
            }
            "webview_load_html" -> {
                val holder = handles.getTyped<WebViewHolder>(args[0]) ?: return -2
                val html = readUtf8(args[1], args[2])
                val baseUrl = readUtf8(args[3], args[4]).ifBlank { "about:blank" }
                runOnMainSync {
                    holder.pageLoaded = false
                    holder.loadLatch = CountDownLatch(1)
                    holder.currentUrl = baseUrl
                    holder.webView.loadDataWithBaseURL(baseUrl, html, "text/html", "UTF-8", null)
                }
                0
            }
            "webview_wait_for_load" -> {
                val holder = handles.getTyped<WebViewHolder>(args[0]) ?: return -2
                if (!holder.pageLoaded) {
                    holder.loadLatch?.await(15, TimeUnit.SECONDS)
                }
                0
            }
            "webview_eval", "webview_eval_async" -> {
                val holder = handles.getTyped<WebViewHolder>(args[0]) ?: return -2
                val script = readUtf8(args[1], args[2])
                val raw = evalInWebView(holder.webView, script)
                handles.put(unwrapJsResult(raw).toByteArray(Charsets.UTF_8))
            }
            "webview_add_user_script" -> {
                val holder = handles.getTyped<WebViewHolder>(args[0]) ?: return -2
                holder.userScripts.add(readUtf8(args[1], args[2]))
                0
            }
            "webview_get_cookies" -> {
                val holder = handles.getTyped<WebViewHolder>(args[0]) ?: return -2
                val cookieStr = runCatching {
                    CookieManager.getInstance().getCookie(holder.currentUrl)
                }.getOrNull() ?: ""
                val w = PostcardCodec.Writer()
                val pairs = cookieStr.split(";").mapNotNull { part ->
                    val idx = part.indexOf('=')
                    if (idx <= 0) null
                    else part.substring(0, idx).trim() to part.substring(idx + 1).trim()
                }
                w.writeUIntVarint(pairs.size.toLong())
                pairs.forEach { (k, v) ->
                    w.writeString(k)
                    w.writeString(v)
                }
                handles.put(w.toByteArray())
            }
            "webview_delete_cookie" -> 0
            else -> -1
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView(loadBlank: Boolean): Int {
        val ctx = context ?: return -2
        var holder: WebViewHolder? = null
        runOnMainSync {
            val wv = WebView(ctx).apply {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                if (loadBlank) {
                    loadDataWithBaseURL("https://localhost/", "<html></html>", "text/html", "UTF-8", null)
                }
            }
            val h = WebViewHolder(wv, pageLoaded = loadBlank)
            wv.webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    h.currentUrl = url ?: h.currentUrl
                    h.userScripts.forEach { script -> view?.evaluateJavascript(script, null) }
                    h.pageLoaded = true
                    h.loadLatch?.countDown()
                }
            }
            holder = h
        }
        return handles.put(holder)
    }

    private fun evalInWebView(webView: WebView, script: String): String {
        var evalResult = "null"
        val latch = CountDownLatch(1)
        mainHandler.post {
            webView.evaluateJavascript(script) { value ->
                evalResult = value ?: "null"
                latch.countDown()
            }
        }
        latch.await(15, TimeUnit.SECONDS)
        return evalResult
    }

    private fun unwrapJsResult(raw: String): String {
        if (raw == "null" || raw == "undefined" || raw.isEmpty()) return ""
        return runCatching {
            when (val parsed = JSONTokener(raw).nextValue()) {
                null, JSONObject.NULL -> ""
                is String -> parsed
                else -> parsed.toString()
            }
        }.getOrDefault(raw)
    }

    private fun runOnMainSync(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            val latch = CountDownLatch(1)
            mainHandler.post {
                try {
                    block()
                } finally {
                    latch.countDown()
                }
            }
            latch.await(5, TimeUnit.SECONDS)
        }
    }

    private fun readUtf8(ptr: Int, len: Int): String {
        if (ptr <= 0 || len <= 0) return ""
        val bytes = WamrEngine.nativeReadMemory(instanceHandleProvider(), ptr, len) ?: return ""
        return bytes.toString(Charsets.UTF_8)
    }
}

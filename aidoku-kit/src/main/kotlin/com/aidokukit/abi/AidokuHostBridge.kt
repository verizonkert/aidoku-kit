package com.aidokukit.abi

import android.content.Context
import android.graphics.BitmapFactory
import android.util.Log
import com.aidokukit.model.AidokuHomeComponent
import com.aidokukit.runtime.HandleStore
import com.aidokukit.runtime.WamrEngine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.jsoup.Jsoup
import org.jsoup.nodes.Comment
import org.jsoup.nodes.DataNode
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import org.jsoup.parser.Parser
import org.jsoup.select.Elements
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.CountDownLatch

/**
 * Implements Aidoku's `aidoku-rs` WASM Host ABI (`env`, `std`, `net`, `html`, `defaults`)
 * and routes callbacks from WAMR JNI to OkHttp, Jsoup, and SharedPreferences.
 */
class AidokuHostBridge(
    private val sourceId: String,
    private val httpClient: OkHttpClient,
    private val preferences: AidokuPreferences,
    private val context: Context? = null,
    val handles: HandleStore = HandleStore(),
) {
    @Volatile
    var instanceHandle: Long = 0L

    @Volatile
    var netTimeMsTotal: Long = 0L

    @Volatile
    var onPartialHomeSections: ((List<AidokuHomeComponent>) -> Unit)? = null

    private val canvasHandler = AidokuCanvasHandler(handles) { instanceHandle }
    private val jsHandler = AidokuJsHandler(context, handles) { instanceHandle }

    internal data class NetState(
        var method: String = "GET",
        var url: String = "",
        val headers: MutableMap<String, String> = LinkedHashMap(),
        var body: ByteArray? = null,
        var statusCode: Int = 0,
        var finalUrl: String = "",
        var responseBytes: ByteArray = ByteArray(0),
        var responseHeaders: Headers = Headers.headersOf(),
    )

    @Suppress("unused")
    fun getNetResponseBytes(rid: Int): ByteArray? =
        handles.getTyped<NetState>(rid)?.responseBytes

    @Suppress("unused")
    fun getNetFinalUrl(rid: Int): String {
        val state = handles.getTyped<NetState>(rid) ?: return ""
        return state.finalUrl.ifBlank { state.url }
    }

    @Suppress("unused")
    fun onHostCall(module: String, func: String, args: IntArray): Int {
        return when (module) {
            "env" -> handleEnv(func, args)
            "std" -> handleStd(func, args)
            "net" -> handleNet(func, args)
            "html" -> handleHtml(func, args)
            "defaults" -> handleDefaults(func, args)
            "canvas" -> canvasHandler.handle(func, args)
            "js" -> jsHandler.handle(func, args)
            else -> -1
        }
    }

    private fun handleEnv(func: String, args: IntArray): Int = when (func) {
        "print" -> {
            Log.d("Aidoku[$sourceId]", readUtf8(args[0], args[1]))
            0
        }
        "sleep" -> {
            runCatching { Thread.sleep(args[0].coerceAtLeast(0) * 1000L) }
            0
        }
        "abort" -> {
            Log.e("Aidoku[$sourceId]", "WASM called env.abort()")
            0
        }
        "send_partial_result" -> {
            val ptr = args[0]
            val callback = onPartialHomeSections
            if (ptr > 0 && callback != null) {
                runCatching {
                    val header = WamrEngine.nativeReadMemory(instanceHandle, ptr, 8) ?: return@runCatching
                    val len = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN).getInt(0)
                    if (len > 8) {
                        val full = WamrEngine.nativeReadMemory(instanceHandle, ptr, len) ?: return@runCatching
                        val sections = PostcardCodec.decodeHomePartialComponents(full.copyOfRange(8, len))
                        if (sections.isNotEmpty()) {
                            callback(sections)
                        }
                    }
                }.onFailure { err ->
                    Log.w("Aidoku[$sourceId]", "send_partial_result decode failed: ${err.message}")
                }
            }
            0
        }
        else -> 0
    }

    private fun handleStd(func: String, args: IntArray): Int {
        return when (func) {
        "destroy" -> {
            handles.remove(args[0])
            0
        }
        "buffer_len" -> {
            when (val v = handles.get(args[0])) {
                is ByteArray -> v.size
                is String -> v.toByteArray(Charsets.UTF_8).size
                else -> -1
            }
        }
        "read_buffer" -> {
            val bytes = when (val v = handles.get(args[0])) {
                is ByteArray -> v
                is String -> v.toByteArray(Charsets.UTF_8)
                else -> return -1
            }
            val ptr = args[1]
            val len = args[2]
            if (len < bytes.size) return -2
            if (bytes.isEmpty()) return 0
            if (WamrEngine.nativeWriteMemory(instanceHandle, ptr, bytes)) 0 else -3
        }
        "parse_date" -> {
            val str = readUtf8(args[0], args[1])
            val fmt = readUtf8(args[2], args[3])
            val loc = readUtf8(args[4], args[5])
            val tz = readUtf8(args[6], args[7])
            val locale = if (loc.isBlank()) Locale.US else Locale.forLanguageTag(loc)
            val timeZone = if (tz.isBlank()) TimeZone.getTimeZone("UTC") else TimeZone.getTimeZone(tz)
            runCatching {
                val sdf = SimpleDateFormat(fmt, locale).apply { this.timeZone = timeZone }
                ((sdf.parse(str)?.time ?: 0L) / 1000L).toInt()
            }.getOrDefault(-1)
        }
        else -> -1
        }
    }

    private fun handleNet(func: String, args: IntArray): Int {
        return when (func) {
        "init" -> {
            val method = when (args[0]) {
                1 -> "POST"
                2 -> "PUT"
                3 -> "HEAD"
                4 -> "DELETE"
                5 -> "PATCH"
                else -> "GET"
            }
            handles.put(NetState(method = method))
        }
        "set_url" -> {
            val state = handles.getTyped<NetState>(args[0]) ?: return -1
            state.url = readUtf8(args[1], args[2])
            0
        }
        "set_header" -> {
            val state = handles.getTyped<NetState>(args[0]) ?: return -1
            val key = readUtf8(args[1], args[2])
            val value = readUtf8(args[3], args[4])
            state.headers[key] = value
            0
        }
        "set_body" -> {
            val state = handles.getTyped<NetState>(args[0]) ?: return -1
            state.body = WamrEngine.nativeReadMemory(instanceHandle, args[1], args[2]) ?: ByteArray(0)
            0
        }
        "set_timeout" -> 0
        "send" -> {
            val state = handles.getTyped<NetState>(args[0]) ?: return -1
            if (state.url.isBlank()) return -9
            executeNetRequest(state)
        }
        "send_all" -> {
            val count = args[1]
            if (count <= 0) return 0
            val ridsBytes = WamrEngine.nativeReadMemory(instanceHandle, args[0], count * 4) ?: return -11
            val states = ArrayList<NetState>(count)
            val bb = ByteBuffer.wrap(ridsBytes).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until count) {
                val rid = bb.int
                handles.getTyped<NetState>(rid)?.let { states.add(it) }
            }
            if (states.size <= 1) {
                states.forEach { executeNetRequest(it) }
            } else {
                val latch = CountDownLatch(states.size)
                states.forEach { state ->
                    enqueueNetRequest(state, latch)
                }
                latch.await()
            }
            0
        }
        "data_len" -> handles.getTyped<NetState>(args[0])?.responseBytes?.size ?: -1
        "read_data" -> {
            val state = handles.getTyped<NetState>(args[0]) ?: return -1
            val len = args[2]
            if (len < state.responseBytes.size) return -6
            if (state.responseBytes.isEmpty()) return 0
            if (WamrEngine.nativeWriteMemory(instanceHandle, args[1], state.responseBytes)) 0 else -11
        }
        "get_status_code" -> handles.getTyped<NetState>(args[0])?.statusCode ?: -1
        "get_image" -> {
            val state = handles.getTyped<NetState>(args[0]) ?: return -1
            if (state.responseBytes.isEmpty()) return -7
            val bmp = BitmapFactory.decodeByteArray(state.responseBytes, 0, state.responseBytes.size)
                ?: return -12
            handles.put(bmp)
        }
        "get_header" -> {
            val state = handles.getTyped<NetState>(args[0]) ?: return -1
            val key = readUtf8(args[1], args[2])
            val value = state.responseHeaders[key] ?: return -7
            putStringBuffer(value)
        }
        "get_url" -> {
            val state = handles.getTyped<NetState>(args[0]) ?: return -1
            putStringBuffer(state.finalUrl.ifBlank { state.url })
        }
        "html" -> {
            val state = handles.getTyped<NetState>(args[0]) ?: return -1
            val text = state.responseBytes.toString(Charsets.UTF_8)
            val doc = Jsoup.parse(text, state.finalUrl.ifBlank { state.url })
            handles.put(doc)
        }
        else -> -1
        }
    }

    private fun buildOkHttpRequest(state: NetState): Request {
        val builder = Request.Builder().url(state.url)
        state.headers.forEach { (k, v) -> builder.header(k, v) }
        val contentType = state.headers["Content-Type"]?.toMediaTypeOrNull()
        val body = state.body?.toRequestBody(contentType)
        when (state.method) {
            "GET" -> builder.get()
            "HEAD" -> builder.head()
            "POST" -> builder.post(body ?: ByteArray(0).toRequestBody(contentType))
            "PUT" -> builder.put(body ?: ByteArray(0).toRequestBody(contentType))
            "DELETE" -> if (body != null) builder.delete(body) else builder.delete()
            else -> builder.method(state.method, body)
        }
        return builder.build()
    }

    private fun enqueueNetRequest(state: NetState, latch: CountDownLatch) {
        if (state.url.isBlank()) {
            latch.countDown()
            return
        }
        val t0 = System.nanoTime()
        runCatching { buildOkHttpRequest(state) }
            .onFailure { err ->
                Log.w("Aidoku[$sourceId]", "Invalid URL ${state.url}: ${err.message}")
                state.statusCode = 0
                state.responseBytes = ByteArray(0)
                latch.countDown()
            }
            .onSuccess { req ->
                httpClient.newCall(req).enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        val elapsedMs = (System.nanoTime() - t0) / 1_000_000
                        netTimeMsTotal += elapsedMs
                        Log.w("AidokuPerf", "[$sourceId] net.send FAILED ${state.url} (${elapsedMs}ms): ${e.message}")
                        state.statusCode = 0
                        state.responseBytes = ByteArray(0)
                        latch.countDown()
                    }

                    override fun onResponse(call: Call, response: Response) {
                        response.use { resp ->
                            state.statusCode = resp.code
                            state.finalUrl = resp.request.url.toString()
                            state.responseHeaders = resp.headers
                            state.responseBytes = resp.body?.bytes() ?: ByteArray(0)
                        }
                        val elapsedMs = (System.nanoTime() - t0) / 1_000_000
                        netTimeMsTotal += elapsedMs
                        Log.i("AidokuPerf", "[$sourceId] net.send ${state.method} ${state.url} -> ${state.statusCode} (${elapsedMs}ms, ${state.responseBytes.size}B)")
                        latch.countDown()
                    }
                })
            }
    }

    private fun executeNetRequest(state: NetState): Int {
        val t0 = System.nanoTime()
        return runCatching {
            val req = buildOkHttpRequest(state)
            httpClient.newCall(req).execute().use { resp ->
                state.statusCode = resp.code
                state.finalUrl = resp.request.url.toString()
                state.responseHeaders = resp.headers
                state.responseBytes = resp.body?.bytes() ?: ByteArray(0)
            }
            val elapsedMs = (System.nanoTime() - t0) / 1_000_000
            netTimeMsTotal += elapsedMs
            Log.i("AidokuPerf", "[$sourceId] net.send ${state.method} ${state.url} -> ${state.statusCode} (${elapsedMs}ms, ${state.responseBytes.size}B)")
            0
        }.getOrElse { err ->
            val elapsedMs = (System.nanoTime() - t0) / 1_000_000
            netTimeMsTotal += elapsedMs
            Log.w("AidokuPerf", "[$sourceId] net.send FAILED ${state.url} (${elapsedMs}ms): ${err.message}")
            Log.w("Aidoku[$sourceId]", "HTTP error for ${state.url}: ${err.message}")
            state.statusCode = 0
            state.responseBytes = ByteArray(0)
            -10
        }
    }

    private fun handleHtml(func: String, args: IntArray): Int = when (func) {
        "parse" -> {
            val html = readUtf8(args[0], args[1])
            val base = readUtf8(args[2], args[3])
            handles.put(Jsoup.parse(html, base))
        }
        "parse_fragment" -> {
            val html = readUtf8(args[0], args[1])
            val base = readUtf8(args[2], args[3])
            handles.put(Jsoup.parseBodyFragment(html, base).body())
        }
        "escape" -> putStringBuffer(org.jsoup.nodes.Entities.escape(readUtf8(args[0], args[1])))
        "unescape" -> putStringBuffer(Parser.unescapeEntities(readUtf8(args[0], args[1]), false))
        "kind" -> when (handles.get(args[0])) {
            is Document -> 0
            is Element -> 1
            is TextNode -> 2
            is Comment -> 3
            is DataNode -> 4
            else -> 1
        }
        "select" -> {
            val css = readUtf8(args[1], args[2])
            val els = when (val t = handles.get(args[0])) {
                is Element -> t.select(css)
                is Elements -> t.select(css)
                else -> return -1
            }
            handles.put(els)
        }
        "select_first" -> {
            val css = readUtf8(args[1], args[2])
            val first = when (val t = handles.get(args[0])) {
                is Element -> t.selectFirst(css)
                is Elements -> t.select(css).firstOrNull()
                else -> return -1
            } ?: return -5
            handles.put(first)
        }
        "size" -> when (val t = handles.get(args[0])) {
            is Elements -> t.size
            is List<*> -> t.size
            is Element -> 1
            else -> 0
        }
        "get" -> {
            val idx = args[1]
            val item = when (val t = handles.get(args[0])) {
                is Elements -> t.getOrNull(idx)
                is List<*> -> t.getOrNull(idx)
                is Element -> if (idx == 0) t else null
                else -> null
            } ?: return -5
            handles.put(item)
        }
        "first" -> {
            val item = when (val t = handles.get(args[0])) {
                is Elements -> t.firstOrNull()
                is List<*> -> t.firstOrNull()
                is Element -> t
                else -> null
            } ?: return -5
            handles.put(item)
        }
        "last" -> {
            val item = when (val t = handles.get(args[0])) {
                is Elements -> t.lastOrNull()
                is List<*> -> t.lastOrNull()
                is Element -> t
                else -> null
            } ?: return -5
            handles.put(item)
        }
        "attr" -> {
            val key = readUtf8(args[1], args[2])
            val v = when (val t = handles.get(args[0])) {
                is Element -> if (key.startsWith("abs:")) t.absUrl(key.removePrefix("abs:")) else t.attr(key)
                is Elements -> if (key.startsWith("abs:")) t.firstOrNull()?.absUrl(key.removePrefix("abs:")) ?: "" else t.attr(key)
                is Node -> t.attr(key)
                else -> return -1
            }
            putStringBuffer(v)
        }
        "has_attr" -> {
            val key = readUtf8(args[1], args[2])
            val has = when (val t = handles.get(args[0])) {
                is Element -> t.hasAttr(key)
                is Elements -> t.hasAttr(key)
                is Node -> t.hasAttr(key)
                else -> false
            }
            if (has) 1 else 0
        }
        "text" -> when (val t = handles.get(args[0])) {
            is Element -> putStringBuffer(t.text())
            is Elements -> putStringBuffer(t.text())
            is TextNode -> putStringBuffer(t.text())
            else -> -1
        }
        "untrimmed_text" -> when (val t = handles.get(args[0])) {
            is Element -> putStringBuffer(t.wholeText())
            is TextNode -> putStringBuffer(t.wholeText)
            else -> -1
        }
        "own_text" -> when (val t = handles.get(args[0])) {
            is Element -> putStringBuffer(t.ownText())
            else -> -1
        }
        "html" -> when (val t = handles.get(args[0])) {
            is Element -> putStringBuffer(t.html())
            is Elements -> putStringBuffer(t.html())
            else -> -1
        }
        "outer_html" -> when (val t = handles.get(args[0])) {
            is Element -> putStringBuffer(t.outerHtml())
            is Elements -> putStringBuffer(t.outerHtml())
            is Node -> putStringBuffer(t.outerHtml())
            else -> -1
        }
        "data" -> when (val t = handles.get(args[0])) {
            is Element -> putStringBuffer(t.data())
            is DataNode -> putStringBuffer(t.wholeData)
            else -> putStringBuffer("")
        }
        "base_uri" -> when (val t = handles.get(args[0])) {
            is Node -> putStringBuffer(t.baseUri())
            is Elements -> putStringBuffer(t.firstOrNull()?.baseUri() ?: "")
            else -> -1
        }
        "id" -> when (val t = handles.get(args[0])) {
            is Element -> putStringBuffer(t.id())
            else -> -1
        }
        "tag_name" -> when (val t = handles.get(args[0])) {
            is Element -> putStringBuffer(t.tagName())
            else -> -1
        }
        "class_name" -> when (val t = handles.get(args[0])) {
            is Element -> putStringBuffer(t.className())
            else -> -1
        }
        "has_class" -> {
            val cls = readUtf8(args[1], args[2])
            val has = (handles.get(args[0]) as? Element)?.hasClass(cls) == true
            if (has) 1 else 0
        }
        "children" -> {
            val el = handles.getTyped<Element>(args[0]) ?: return -1
            handles.put(el.children())
        }
        "child_nodes" -> {
            val node = handles.getTyped<Node>(args[0]) ?: return -1
            handles.put(node.childNodes())
        }
        "parent" -> {
            val parent = handles.getTyped<Element>(args[0])?.parent() ?: return -5
            handles.put(parent)
        }
        "siblings" -> {
            val el = handles.getTyped<Element>(args[0]) ?: return -1
            handles.put(el.siblingElements())
        }
        "next" -> {
            val next = handles.getTyped<Element>(args[0])?.nextElementSibling() ?: return -5
            handles.put(next)
        }
        "previous" -> {
            val prev = handles.getTyped<Element>(args[0])?.previousElementSibling() ?: return -5
            handles.put(prev)
        }
        else -> -1
    }

    private fun handleDefaults(func: String, args: IntArray): Int {
        return when (func) {
            "get" -> {
                val key = readUtf8(args[0], args[1])
                val value = preferences.get(key) ?: return -1
                val w = PostcardCodec.Writer()
                when (value) {
                    is Boolean -> w.writeBool(value)
                    is Int -> w.writeSInt32(value)
                    is Float -> w.writeF32(value)
                    is String -> w.writeString(value)
                    is Set<*> -> w.writeList(value.map { it.toString() }) { w.writeString(it) }
                    else -> w.writeString(value.toString())
                }
                handles.put(w.toByteArray())
            }
            "set" -> {
                val key = readUtf8(args[0], args[1])
                val kind = args[2]
                val valuePtr = args[3]
                if (kind == 6 || valuePtr <= 0) {
                    preferences.set(key, null)
                    return 0
                }
                val header = WamrEngine.nativeReadMemory(instanceHandle, valuePtr, 8) ?: return -1
                val len = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN).getInt(0)
                if (len <= 8) return -1
                val full = WamrEngine.nativeReadMemory(instanceHandle, valuePtr, len) ?: return -1
                val r = PostcardCodec.Reader(full.copyOfRange(8, len))
                val decoded: Any? = runCatching {
                    when (kind) {
                        1 -> r.readBool()
                        2 -> r.readSInt32()
                        3 -> r.readF32()
                        4 -> r.readString()
                        5 -> r.readList { r.readString() }
                        else -> null
                    }
                }.getOrNull()
                preferences.set(key, decoded)
                0
            }
            else -> -1
        }
    }

    private fun putStringBuffer(s: String): Int = handles.put(s.toByteArray(Charsets.UTF_8))

    private fun readUtf8(ptr: Int, len: Int): String {
        if (ptr <= 0 || len <= 0) return ""
        val bytes = WamrEngine.nativeReadMemory(instanceHandle, ptr, len) ?: return ""
        return bytes.toString(Charsets.UTF_8)
    }
}

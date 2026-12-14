package com.aidokukit.source

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import com.aidokukit.abi.AidokuHostBridge
import com.aidokukit.abi.PostcardCodec
import com.aidokukit.model.AidokuChapter
import com.aidokukit.model.AidokuDeepLink
import com.aidokukit.model.AidokuFilterSchema
import com.aidokukit.model.AidokuFilterValue
import com.aidokukit.model.AidokuHomeComponent
import com.aidokukit.model.AidokuHomeLayout
import com.aidokukit.model.AidokuImageRequest
import com.aidokukit.model.AidokuListing
import com.aidokukit.model.AidokuManga
import com.aidokukit.model.AidokuMangaPageResult
import com.aidokukit.model.AidokuPage
import com.aidokukit.model.AidokuSettingSchema
import com.aidokukit.model.InstalledAidokuSource
import com.aidokukit.runtime.WamrEngine
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Thread-safe, WAMR-backed Aidoku source runner for a single installed `.aix` extension.
 */
class AidokuSource internal constructor(
    val info: InstalledAidokuSource,
    private val bridge: AidokuHostBridge,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : Closeable {

    private val mutex = Mutex()

    @Volatile
    private var instanceHandle: Long = 0L

    @Volatile
    private var closed = false

    val id: String get() = info.sourceId
    val name: String get() = info.manifest.info.name
    val lang: String get() = info.manifest.info.lang
    val version: Int get() = info.manifest.info.version
    val listings: List<AidokuListing> get() = info.manifest.listings

    private fun ensureLoadedLocked(): Long {
        check(!closed) { "AidokuSource(${info.sourceId}) has been closed" }
        if (instanceHandle != 0L) return instanceHandle

        val t0 = System.nanoTime()
        WamrEngine.ensureInitialized()
        val tInit = System.nanoTime()
        val wasmBytes = File(info.wasmFilePath).readBytes()
        val handle = WamrEngine.nativeLoadModule(wasmBytes, bridge)
        check(handle != 0L) { "Failed to load WASM module for ${info.sourceId}" }
        val tLoad = System.nanoTime()

        bridge.instanceHandle = handle
        instanceHandle = handle

        // `aidoku-rs` exports `start()`; older sources export `initialize()`
        WamrEngine.nativeCallVoid(handle, "start", intArrayOf())
        val tStart = System.nanoTime()
        Log.i(
            "AidokuPerf",
            "[${info.sourceId}] coldLoad init=${(tInit - t0) / 1_000_000}ms " +
                "load=${(tLoad - tInit) / 1_000_000}ms start=${(tStart - tLoad) / 1_000_000}ms",
        )
        return handle
    }

    /**
     * Calls Aidoku's `get_home()` if exported by this source, streaming partial [AidokuHomeComponent]s
     * via [onPartialComponents] as they arrive. Returns `null` if the source does not export `get_home`.
     */
    suspend fun getHome(
        onPartialComponents: (List<AidokuHomeComponent>) -> Unit = {},
    ): AidokuHomeLayout? = withContext(ioDispatcher) {
        mutex.withLock {
            val handle = ensureLoadedLocked()
            if (!WamrEngine.nativeHasFunction(handle, "get_home")) {
                return@withLock null
            }
            val t0 = System.nanoTime()
            bridge.netTimeMsTotal = 0L
            bridge.onPartialHomeSections = onPartialComponents
            try {
                val resultPtr = WamrEngine.nativeCallI32(handle, "get_home", intArrayOf())
                val bytes = readAndFreeGuestResult(handle, resultPtr)
                    ?: return@withLock AidokuHomeLayout(emptyList())
                val layout = PostcardCodec.decodeHomeLayout(bytes)
                val totalMs = (System.nanoTime() - t0) / 1_000_000
                Log.i(
                    "AidokuPerf",
                    "[${info.sourceId}] getHome total=${totalMs}ms components=${layout.components.size}",
                )
                layout
            } finally {
                bridge.onPartialHomeSections = null
            }
        }
    }

    suspend fun getMangaList(
        filters: List<AidokuFilterValue> = emptyList(),
        page: Int = 1,
    ): AidokuMangaPageResult = withContext(ioDispatcher) {
        mutex.withLock {
            val handle = ensureLoadedLocked()
            val queryText = filters.filterIsInstance<AidokuFilterValue.Title>()
                .firstOrNull()?.value?.takeIf { it.isNotBlank() }
            val queryRid = if (queryText != null) {
                bridge.handles.put(queryText.toByteArray(Charsets.UTF_8))
            } else {
                -1
            }
            val nonTitleFilters = filters.filterNot { it is AidokuFilterValue.Title }
            val filtersRid = bridge.handles.put(PostcardCodec.encodeFilters(nonTitleFilters))

            val tCall0 = System.nanoTime()
            bridge.netTimeMsTotal = 0L
            val resultPtr = WamrEngine.nativeCallI32(
                handle,
                "get_search_manga_list",
                intArrayOf(queryRid, page, filtersRid),
            )
            bridge.handles.remove(queryRid)
            bridge.handles.remove(filtersRid)

            val bytes = readAndFreeGuestResult(handle, resultPtr)
                ?: return@withLock AidokuMangaPageResult(emptyList(), false)
            val decoded = PostcardCodec.decodeMangaPageResult(bytes)
            val totalMs = (System.nanoTime() - tCall0) / 1_000_000
            val netMs = bridge.netTimeMsTotal
            Log.i(
                "AidokuPerf",
                "[${info.sourceId}] getMangaList(p=$page) total=${totalMs}ms net=${netMs}ms " +
                    "wasm+lexbor=${(totalMs - netMs).coerceAtLeast(0)}ms items=${decoded.manga.size}",
            )
            decoded
        }
    }

    suspend fun getMangaListing(
        listing: AidokuListing,
        page: Int = 1,
    ): AidokuMangaPageResult = withContext(ioDispatcher) {
        mutex.withLock {
            val handle = ensureLoadedLocked()
            val w = PostcardCodec.Writer().apply {
                writeString(listing.id.ifBlank { listing.name }) // Listing.id
                writeString(listing.name) // Listing.name
                writeUIntVarint(if (listing.nsfw) 2L else 0L) // ListingKind
            }
            val listingRid = bridge.handles.put(w.toByteArray())
            val resultPtr = WamrEngine.nativeCallI32(
                handle,
                "get_manga_list",
                intArrayOf(listingRid, page),
            )
            bridge.handles.remove(listingRid)

            val bytes = readAndFreeGuestResult(handle, resultPtr)
                ?: return@withLock AidokuMangaPageResult(emptyList(), false)
            PostcardCodec.decodeMangaPageResult(bytes)
        }
    }

    /**
     * Fetches dynamic listings (`get_dynamic_listings`) if exported by the source.
     */
    suspend fun getDynamicListings(): List<AidokuListing> = withContext(ioDispatcher) {
        mutex.withLock {
            val handle = ensureLoadedLocked()
            val resultPtr = WamrEngine.nativeCallI32(handle, "get_dynamic_listings", intArrayOf())
            if (resultPtr <= 0) return@withLock emptyList()
            val bytes = readAndFreeGuestResult(handle, resultPtr) ?: return@withLock emptyList()
            PostcardCodec.decodeListings(bytes)
        }
    }

    suspend fun getMangaDetails(manga: AidokuManga): AidokuManga =
        getMangaDetailsAndChapters(manga).first

    suspend fun getChapterList(manga: AidokuManga): List<AidokuChapter> =
        getMangaDetailsAndChapters(manga).second

    /**
     * Fetches both updated [AidokuManga] metadata and its [AidokuChapter] list in a single
     * WASM `get_manga_update(manga, 1, 1)` call (avoiding duplicate HTTP requests).
     */
    suspend fun getMangaDetailsAndChapters(manga: AidokuManga): Pair<AidokuManga, List<AidokuChapter>> =
        withContext(ioDispatcher) {
            mutex.withLock {
                val handle = ensureLoadedLocked()
                val mangaRid = bridge.handles.put(PostcardCodec.encodeManga(manga))
                val resultPtr = WamrEngine.nativeCallI32(
                    handle,
                    "get_manga_update",
                    intArrayOf(mangaRid, 1, 1),
                )
                bridge.handles.remove(mangaRid)

                val bytes = readAndFreeGuestResult(handle, resultPtr)
                    ?: return@withLock (manga to emptyList())
                PostcardCodec.decodeMangaWithChapters(bytes)
            }
        }

    suspend fun getPageList(chapter: AidokuChapter, manga: AidokuManga? = null): List<AidokuPage> =
        withContext(ioDispatcher) {
            mutex.withLock {
                val handle = ensureLoadedLocked()
                val m = manga ?: AidokuManga(id = chapter.id, title = "")
                val mangaRid = bridge.handles.put(PostcardCodec.encodeManga(m))
                val chapterRid = bridge.handles.put(PostcardCodec.encodeChapter(chapter))
                val resultPtr = WamrEngine.nativeCallI32(
                    handle,
                    "get_page_list",
                    intArrayOf(mangaRid, chapterRid),
                )
                bridge.handles.remove(mangaRid)
                bridge.handles.remove(chapterRid)

                val bytes = readAndFreeGuestResult(handle, resultPtr) ?: return@withLock emptyList()
                PostcardCodec.decodePageList(bytes)
            }
        }

    /**
     * Returns `true` if the loaded WASM module exports [name].
     */
    suspend fun supportsFunction(name: String): Boolean = withContext(ioDispatcher) {
        mutex.withLock {
            val handle = ensureLoadedLocked()
            WamrEngine.nativeHasFunction(handle, name)
        }
    }

    /**
     * Calls `get_image_request(url, context)` for sources that require custom headers/Referer
     * when fetching cover or chapter page images. Returns `null` if not exported.
     */
    suspend fun getImageRequest(
        url: String,
        context: Map<String, String>? = null,
    ): AidokuImageRequest? = withContext(ioDispatcher) {
        mutex.withLock {
            val handle = ensureLoadedLocked()
            if (!WamrEngine.nativeHasFunction(handle, "get_image_request")) {
                return@withLock null
            }
            val urlRid = bridge.handles.put(url.toByteArray(Charsets.UTF_8))
            val ctxRid = context?.let { bridge.handles.put(PostcardCodec.encodePageContext(it)) } ?: -1
            val netRid = WamrEngine.nativeCallI32(handle, "get_image_request", intArrayOf(urlRid, ctxRid))
            bridge.handles.remove(urlRid)
            if (ctxRid > 0) bridge.handles.remove(ctxRid)
            val netState = bridge.handles.getTyped<AidokuHostBridge.NetState>(netRid) ?: return@withLock null
            val result = AidokuImageRequest(
                url = netState.url.ifBlank { url },
                method = netState.method,
                headers = netState.headers.toMap(),
                body = netState.body,
            )
            bridge.handles.remove(netRid)
            result
        }
    }

    suspend fun getDynamicFilters(): List<AidokuFilterSchema> = withContext(ioDispatcher) {
        mutex.withLock {
            val handle = ensureLoadedLocked()
            if (!WamrEngine.nativeHasFunction(handle, "get_dynamic_filters")) {
                return@withLock emptyList()
            }
            val ptr = WamrEngine.nativeCallI32(handle, "get_dynamic_filters", intArrayOf())
            val bytes = readAndFreeGuestResult(handle, ptr) ?: return@withLock emptyList()
            PostcardCodec.decodeDynamicFilters(bytes)
        }
    }

    suspend fun getDynamicSettings(): List<AidokuSettingSchema> = withContext(ioDispatcher) {
        mutex.withLock {
            val handle = ensureLoadedLocked()
            if (!WamrEngine.nativeHasFunction(handle, "get_dynamic_settings")) {
                return@withLock emptyList()
            }
            val ptr = WamrEngine.nativeCallI32(handle, "get_dynamic_settings", intArrayOf())
            val bytes = readAndFreeGuestResult(handle, ptr) ?: return@withLock emptyList()
            PostcardCodec.decodeDynamicSettings(bytes)
        }
    }

    suspend fun processPageImage(
        imageBytes: ByteArray,
        context: Map<String, String>? = null,
    ): ByteArray? = withContext(ioDispatcher) {
        mutex.withLock {
            val handle = ensureLoadedLocked()
            if (!WamrEngine.nativeHasFunction(handle, "process_page_image")) {
                return@withLock null
            }
            val bmp = BitmapFactory.decodeByteArray(imageBytes, 0, imageBytes.size)
                ?: return@withLock null
            val imgRid = bridge.handles.put(bmp)
            val ctxRid = context?.let { bridge.handles.put(PostcardCodec.encodePageContext(it)) } ?: -1
            val outPtr = WamrEngine.nativeCallI32(handle, "process_page_image", intArrayOf(imgRid, ctxRid))
            bridge.handles.remove(imgRid)
            if (ctxRid > 0) bridge.handles.remove(ctxRid)
            val bytes = readAndFreeGuestResult(handle, outPtr) ?: return@withLock null
            val outImgRid = PostcardCodec.Reader(bytes).readSInt32()
            val outBmp = bridge.handles.getTyped<Bitmap>(outImgRid)
            bridge.handles.remove(outImgRid)
            outBmp?.let {
                ByteArrayOutputStream().apply { it.compress(Bitmap.CompressFormat.PNG, 100, this) }.toByteArray()
            }
        }
    }

    suspend fun processCoverImage(imageBytes: ByteArray): ByteArray? = withContext(ioDispatcher) {
        mutex.withLock {
            val handle = ensureLoadedLocked()
            if (!WamrEngine.nativeHasFunction(handle, "process_cover_image")) {
                return@withLock null
            }
            val bmp = BitmapFactory.decodeByteArray(imageBytes, 0, imageBytes.size)
                ?: return@withLock null
            val imgRid = bridge.handles.put(bmp)
            val outPtr = WamrEngine.nativeCallI32(handle, "process_cover_image", intArrayOf(imgRid))
            bridge.handles.remove(imgRid)
            val bytes = readAndFreeGuestResult(handle, outPtr) ?: return@withLock null
            val outImgRid = PostcardCodec.Reader(bytes).readSInt32()
            val outBmp = bridge.handles.getTyped<Bitmap>(outImgRid)
            bridge.handles.remove(outImgRid)
            outBmp?.let {
                ByteArrayOutputStream().apply { it.compress(Bitmap.CompressFormat.PNG, 100, this) }.toByteArray()
            }
        }
    }

    suspend fun getPageDescription(page: AidokuPage): String? = withContext(ioDispatcher) {
        mutex.withLock {
            val handle = ensureLoadedLocked()
            if (!WamrEngine.nativeHasFunction(handle, "get_page_description")) return@withLock null
            val pageRid = bridge.handles.put(PostcardCodec.encodePage(page))
            val ptr = WamrEngine.nativeCallI32(handle, "get_page_description", intArrayOf(pageRid))
            bridge.handles.remove(pageRid)
            val bytes = readAndFreeGuestResult(handle, ptr) ?: return@withLock null
            PostcardCodec.decodeString(bytes)
        }
    }

    suspend fun getAlternateCovers(manga: AidokuManga): List<String> = withContext(ioDispatcher) {
        mutex.withLock {
            val handle = ensureLoadedLocked()
            if (!WamrEngine.nativeHasFunction(handle, "get_alternate_covers")) return@withLock emptyList()
            val mangaRid = bridge.handles.put(PostcardCodec.encodeManga(manga))
            val ptr = WamrEngine.nativeCallI32(handle, "get_alternate_covers", intArrayOf(mangaRid))
            bridge.handles.remove(mangaRid)
            val bytes = readAndFreeGuestResult(handle, ptr) ?: return@withLock emptyList()
            PostcardCodec.decodeStringList(bytes)
        }
    }

    suspend fun getBaseUrl(): String? = withContext(ioDispatcher) {
        mutex.withLock {
            val handle = ensureLoadedLocked()
            if (!WamrEngine.nativeHasFunction(handle, "get_base_url")) return@withLock null
            val ptr = WamrEngine.nativeCallI32(handle, "get_base_url", intArrayOf())
            val bytes = readAndFreeGuestResult(handle, ptr) ?: return@withLock null
            PostcardCodec.decodeString(bytes)
        }
    }

    suspend fun handleNotification(notification: String) = withContext(ioDispatcher) {
        mutex.withLock {
            val handle = ensureLoadedLocked()
            if (!WamrEngine.nativeHasFunction(handle, "handle_notification")) return@withLock
            val rid = bridge.handles.put(notification.toByteArray(Charsets.UTF_8))
            WamrEngine.nativeCallVoid(handle, "handle_notification", intArrayOf(rid))
            bridge.handles.remove(rid)
        }
    }

    suspend fun handleDeepLink(url: String): AidokuDeepLink? = withContext(ioDispatcher) {
        mutex.withLock {
            val handle = ensureLoadedLocked()
            if (!WamrEngine.nativeHasFunction(handle, "handle_deep_link")) return@withLock null
            val rid = bridge.handles.put(url.toByteArray(Charsets.UTF_8))
            val ptr = WamrEngine.nativeCallI32(handle, "handle_deep_link", intArrayOf(rid))
            bridge.handles.remove(rid)
            val bytes = readAndFreeGuestResult(handle, ptr) ?: return@withLock null
            PostcardCodec.decodeDeepLink(bytes)
        }
    }

    suspend fun handleBasicLogin(key: String, username: String, password: String): Boolean =
        withContext(ioDispatcher) {
            mutex.withLock {
                val handle = ensureLoadedLocked()
                if (!WamrEngine.nativeHasFunction(handle, "handle_basic_login")) return@withLock false
                val kRid = bridge.handles.put(key.toByteArray(Charsets.UTF_8))
                val uRid = bridge.handles.put(username.toByteArray(Charsets.UTF_8))
                val pRid = bridge.handles.put(password.toByteArray(Charsets.UTF_8))
                val ptr = WamrEngine.nativeCallI32(handle, "handle_basic_login", intArrayOf(kRid, uRid, pRid))
                bridge.handles.remove(kRid)
                bridge.handles.remove(uRid)
                bridge.handles.remove(pRid)
                val bytes = readAndFreeGuestResult(handle, ptr) ?: return@withLock false
                PostcardCodec.decodeBool(bytes)
            }
        }

    suspend fun handleWebLogin(key: String, cookies: Map<String, String>): Boolean =
        withContext(ioDispatcher) {
            mutex.withLock {
                val handle = ensureLoadedLocked()
                if (!WamrEngine.nativeHasFunction(handle, "handle_web_login")) return@withLock false
                val kRid = bridge.handles.put(key.toByteArray(Charsets.UTF_8))
                val cRid = bridge.handles.put(PostcardCodec.encodeStringMap(cookies))
                val ptr = WamrEngine.nativeCallI32(handle, "handle_web_login", intArrayOf(kRid, cRid))
                bridge.handles.remove(kRid)
                bridge.handles.remove(cRid)
                val bytes = readAndFreeGuestResult(handle, ptr) ?: return@withLock false
                PostcardCodec.decodeBool(bytes)
            }
        }

    suspend fun handleMangaMigration(key: String): String = withContext(ioDispatcher) {
        mutex.withLock {
            val handle = ensureLoadedLocked()
            if (!WamrEngine.nativeHasFunction(handle, "handle_manga_migration")) return@withLock key
            val kRid = bridge.handles.put(key.toByteArray(Charsets.UTF_8))
            val ptr = WamrEngine.nativeCallI32(handle, "handle_manga_migration", intArrayOf(kRid))
            bridge.handles.remove(kRid)
            val bytes = readAndFreeGuestResult(handle, ptr) ?: return@withLock key
            PostcardCodec.decodeString(bytes).ifBlank { key }
        }
    }

    suspend fun handleChapterMigration(mangaKey: String, chapterKey: String): String =
        withContext(ioDispatcher) {
            mutex.withLock {
                val handle = ensureLoadedLocked()
                if (!WamrEngine.nativeHasFunction(handle, "handle_chapter_migration")) {
                    return@withLock chapterKey
                }
                val mRid = bridge.handles.put(mangaKey.toByteArray(Charsets.UTF_8))
                val cRid = bridge.handles.put(chapterKey.toByteArray(Charsets.UTF_8))
                val ptr = WamrEngine.nativeCallI32(handle, "handle_chapter_migration", intArrayOf(mRid, cRid))
                bridge.handles.remove(mRid)
                bridge.handles.remove(cRid)
                val bytes = readAndFreeGuestResult(handle, ptr) ?: return@withLock chapterKey
                PostcardCodec.decodeString(bytes).ifBlank { chapterKey }
            }
        }

    /**
     * Reads an `aidoku-rs` result buffer (`[len: i32][cap: i32][postcard_bytes...]`)
     * from guest linear memory and frees it via `free_result(ptr)`.
     *
     * Throws [IllegalStateException] if the source returned an `AidokuError` (`len == -1`)
     * or if the WASM call failed (`ptr <= 0`).
     */
    private fun readAndFreeGuestResult(handle: Long, ptr: Int): ByteArray? {
        if (ptr <= 0) {
            throw IllegalStateException("WASM function failed or is not exported (ptr=$ptr)")
        }
        return try {
            val header = WamrEngine.nativeReadMemory(handle, ptr, 8)
                ?: throw IllegalStateException("Failed to read WASM result header")
            val bb = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
            val len = bb.getInt(0)
            if (len == -1) {
                // Error sentinel: [0..4]=-1, [4..8]=cap, [8..12]=real_len, [12..real_len]=AidokuError
                val errHeader = WamrEngine.nativeReadMemory(handle, ptr, 12)
                val realLen = if (errHeader != null) {
                    ByteBuffer.wrap(errHeader).order(ByteOrder.LITTLE_ENDIAN).getInt(8)
                } else {
                    0
                }
                val errMsg = if (realLen > 12) {
                    val errFull = WamrEngine.nativeReadMemory(handle, ptr, realLen)
                    if (errFull != null) {
                        errFull.copyOfRange(12, realLen).toString(Charsets.UTF_8).ifBlank {
                            "Source returned an error"
                        }
                    } else {
                        "Unknown AidokuError"
                    }
                } else {
                    "Source returned an error"
                }
                throw IllegalStateException(errMsg)
            }
            if (len <= 8) return null
            val full = WamrEngine.nativeReadMemory(handle, ptr, len)
                ?: throw IllegalStateException("Failed to read WASM result payload ($len bytes)")
            full.copyOfRange(8, len)
        } finally {
            WamrEngine.nativeCallVoid(handle, "free_result", intArrayOf(ptr))
        }
    }

    override fun close() {
        closed = true
        val handle = instanceHandle
        instanceHandle = 0L
        bridge.instanceHandle = 0L
        if (handle != 0L) {
            WamrEngine.nativeUnloadModule(handle)
        }
        bridge.handles.clear()
    }
}

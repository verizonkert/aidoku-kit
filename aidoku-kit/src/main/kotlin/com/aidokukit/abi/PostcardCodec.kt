package com.aidokukit.abi

import com.aidokukit.model.AidokuChapter
import com.aidokukit.model.AidokuContentRating
import com.aidokukit.model.AidokuDeepLink
import com.aidokukit.model.AidokuFilterSchema
import com.aidokukit.model.AidokuFilterValue
import com.aidokukit.model.AidokuHomeComponent
import com.aidokukit.model.AidokuHomeComponentValue
import com.aidokukit.model.AidokuHomeFilterItem
import com.aidokukit.model.AidokuHomeLayout
import com.aidokukit.model.AidokuHomeLink
import com.aidokukit.model.AidokuHomeLinkValue
import com.aidokukit.model.AidokuListing
import com.aidokukit.model.AidokuManga
import com.aidokukit.model.AidokuMangaPageResult
import com.aidokukit.model.AidokuMangaStatus
import com.aidokukit.model.AidokuMangaViewer
import com.aidokukit.model.AidokuMangaWithChapter
import com.aidokukit.model.AidokuPage
import com.aidokukit.model.AidokuSettingSchema
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Minimal Postcard binary codec matching `aidoku-rs` (`postcard` + `serde`) wire format.
 */
internal object PostcardCodec {

    class Writer {
        private val out = ByteArrayOutputStream()

        fun writeBool(v: Boolean) {
            out.write(if (v) 1 else 0)
        }

        fun writeUIntVarint(v: Long) {
            var x = v
            while (true) {
                if ((x and 0x7FL.inv()) == 0L) {
                    out.write(x.toInt())
                    return
                }
                out.write(((x and 0x7FL) or 0x80L).toInt())
                x = x ushr 7
            }
        }

        fun writeSInt32(v: Int) {
            // ZigZag encoding for signed i32
            val zz = ((v shl 1) xor (v shr 31)).toLong() and 0xFFFFFFFFL
            writeUIntVarint(zz)
        }

        fun writeSInt64(v: Long) {
            val zz = (v shl 1) xor (v shr 63)
            writeUIntVarint(zz)
        }

        fun writeF32(v: Float) {
            val buf = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putFloat(v).array()
            out.write(buf)
        }

        fun writeString(s: String) {
            val bytes = s.toByteArray(Charsets.UTF_8)
            writeUIntVarint(bytes.size.toLong())
            out.write(bytes)
        }

        fun <T> writeOption(value: T?, writeFn: (T) -> Unit) {
            if (value == null) {
                out.write(0)
            } else {
                out.write(1)
                writeFn(value)
            }
        }

        fun <T> writeList(items: List<T>, writeFn: (T) -> Unit) {
            writeUIntVarint(items.size.toLong())
            items.forEach(writeFn)
        }

        fun toByteArray(): ByteArray = out.toByteArray()
    }

    class Reader(private val data: ByteArray, startOffset: Int = 0) {
        private var pos = startOffset

        fun readBool(): Boolean = data[pos++].toInt() != 0

        fun readUIntVarint(): Long {
            var res = 0L
            var shift = 0
            while (true) {
                val b = data[pos++].toInt() and 0xFF
                res = res or ((b and 0x7F).toLong() shl shift)
                if ((b and 0x80) == 0) return res
                shift += 7
            }
        }

        fun readSInt32(): Int {
            val zz = readUIntVarint().toInt()
            return (zz ushr 1) xor -(zz and 1)
        }

        fun readSInt64(): Long {
            val zz = readUIntVarint()
            return (zz ushr 1) xor -(zz and 1L)
        }

        fun readF32(): Float {
            val v = ByteBuffer.wrap(data, pos, 4).order(ByteOrder.LITTLE_ENDIAN).float
            pos += 4
            return v
        }

        fun readString(): String {
            val len = readUIntVarint().toInt()
            if (len <= 0) return ""
            val s = String(data, pos, len, Charsets.UTF_8)
            pos += len
            return s
        }

        fun <T> readOption(readFn: () -> T): T? =
            if (data[pos++].toInt() == 0) null else readFn()

        fun <T> readList(readFn: () -> T): List<T> {
            val count = readUIntVarint().toInt().coerceAtLeast(0)
            val list = ArrayList<T>(count)
            repeat(count) { list.add(readFn()) }
            return list
        }
    }

    fun encodeFilters(filters: List<AidokuFilterValue>): ByteArray {
        val w = Writer()
        w.writeList(filters) { f ->
            when (f) {
                is AidokuFilterValue.Title -> {
                    w.writeUIntVarint(0) // FilterValue::Text
                    w.writeString(f.name)
                    w.writeString(f.value)
                }
                is AidokuFilterValue.Author -> {
                    w.writeUIntVarint(0)
                    w.writeString(f.name)
                    w.writeString(f.value)
                }
                is AidokuFilterValue.Select -> {
                    w.writeUIntVarint(3) // Select
                    w.writeString(f.name)
                    w.writeString(f.value.toString())
                }
                is AidokuFilterValue.Sort -> {
                    w.writeUIntVarint(1) // Sort
                    w.writeString(f.name)
                    w.writeSInt32(f.index)
                    w.writeBool(f.ascending)
                }
                is AidokuFilterValue.Check -> {
                    w.writeUIntVarint(2) // Check
                    w.writeString(f.name)
                    w.writeBool(f.value != 0)
                }
                is AidokuFilterValue.Genre -> {
                    w.writeUIntVarint(2)
                    w.writeString(f.name)
                    w.writeBool(f.included)
                }
                is AidokuFilterValue.Group -> {
                    w.writeUIntVarint(0)
                    w.writeString(f.name)
                    w.writeString("")
                }
            }
        }
        return w.toByteArray()
    }

    fun encodeManga(manga: AidokuManga): ByteArray = Writer().apply {
        writeManga(this, manga)
    }.toByteArray()

    fun encodeChapter(chapter: AidokuChapter): ByteArray = Writer().apply {
        writeChapter(this, chapter)
    }.toByteArray()

    private fun writeManga(w: Writer, m: AidokuManga) {
        w.writeString(m.id)
        w.writeString(m.title)
        w.writeOption(m.coverUrl) { w.writeString(it) }
        w.writeOption(m.artist?.let { listOf(it) }) { list -> w.writeList(list) { w.writeString(it) } }
        w.writeOption(m.author?.let { listOf(it) }) { list -> w.writeList(list) { w.writeString(it) } }
        w.writeOption(m.description) { w.writeString(it) }
        w.writeOption(m.url) { w.writeString(it) }
        w.writeOption(m.categories.takeIf { it.isNotEmpty() }) { list -> w.writeList(list) { w.writeString(it) } }
        w.writeUIntVarint(m.status.value.toLong())
        w.writeUIntVarint(m.contentRating.value.toLong())
        w.writeUIntVarint(m.viewer.value.toLong())
        w.writeUIntVarint(0L) // UpdateStrategy::Always
        w.writeOption<Long>(null) { w.writeSInt64(it) } // next_update_time
        w.writeOption<List<AidokuChapter>>(null) { } // chapters
    }

    private fun writeChapter(w: Writer, c: AidokuChapter) {
        w.writeString(c.id)
        w.writeOption(c.title) { w.writeString(it) }
        w.writeOption(c.chapterNumber) { w.writeF32(it) }
        w.writeOption(c.volumeNumber) { w.writeF32(it) }
        w.writeOption(c.dateUploaded) { w.writeSInt64(it) }
        w.writeOption(c.scanlator?.let { listOf(it) }) { list -> w.writeList(list) { w.writeString(it) } }
        w.writeOption(c.url) { w.writeString(it) }
        w.writeOption(c.lang) { w.writeString(it) }
        w.writeOption<String>(null) { w.writeString(it) } // thumbnail
        w.writeBool(false) // locked
    }

    fun decodeMangaPageResult(bytes: ByteArray): AidokuMangaPageResult {
        val r = Reader(bytes)
        val entries = r.readList { readManga(r).first }
        val hasNext = r.readBool()
        return AidokuMangaPageResult(manga = entries, hasMore = hasNext)
    }

    fun decodeMangaWithChapters(bytes: ByteArray): Pair<AidokuManga, List<AidokuChapter>> {
        val r = Reader(bytes)
        return readManga(r)
    }

    fun decodePageList(bytes: ByteArray): List<AidokuPage> {
        val r = Reader(bytes)
        val rawPages = r.readList { readPage(r) }
        return rawPages.mapIndexed { index, page -> page.copy(index = index) }
    }

    /**
     * Decodes `AidokuError` enum:
     * 0 = Unimplemented, 1 = RequestError, 2 = Message(String), 3 = SerializeError, 4 = DeserializeError, 5 = ValueCastError
     */
    fun decodeError(bytes: ByteArray): String = runCatching {
        val r = Reader(bytes)
        when (val variant = r.readUIntVarint().toInt()) {
            0 -> "Unimplemented in source"
            1 -> "Network request error"
            2 -> r.readString().ifBlank { "Source error" }
            3 -> "Serialization error"
            4 -> "Deserialization error"
            5 -> "Value cast error"
            else -> "Source error (code=$variant)"
        }
    }.getOrDefault("Unknown source error")

    fun decodeHomePartialComponents(bytes: ByteArray): List<AidokuHomeComponent> {
        val r = Reader(bytes)
        return when (r.readUIntVarint().toInt()) {
            0 -> r.readList { readHomeComponent(r) }
            1 -> listOf(readHomeComponent(r))
            else -> emptyList()
        }
    }

    private fun readManga(r: Reader): Pair<AidokuManga, List<AidokuChapter>> {
        val key = r.readString()
        val title = r.readString()
        val cover = r.readOption { r.readString() }
        val artists = r.readOption { r.readList { r.readString() } }
        val authors = r.readOption { r.readList { r.readString() } }
        val description = r.readOption { r.readString() }
        val url = r.readOption { r.readString() }
        val tags = r.readOption { r.readList { r.readString() } } ?: emptyList()
        val status = AidokuMangaStatus.fromInt(r.readUIntVarint().toInt())
        val contentRating = AidokuContentRating.fromInt(r.readUIntVarint().toInt())
        val viewer = AidokuMangaViewer.fromInt(r.readUIntVarint().toInt())
        r.readUIntVarint() // UpdateStrategy
        r.readOption { r.readSInt64() } // next_update_time
        val chapters = r.readOption { r.readList { readChapter(r) } } ?: emptyList()

        val manga = AidokuManga(
            id = key,
            title = title,
            author = authors?.joinToString(", "),
            artist = artists?.joinToString(", "),
            description = description,
            categories = tags,
            coverUrl = cover,
            url = url,
            status = status,
            contentRating = contentRating,
            viewer = viewer,
        )
        return manga to chapters
    }

    private fun readChapter(r: Reader): AidokuChapter {
        val key = r.readString()
        val title = r.readOption { r.readString() }
        val chapterNumber = r.readOption { r.readF32() }
        val volumeNumber = r.readOption { r.readF32() }
        val dateUploaded = r.readOption { r.readSInt64() }
        val scanlators = r.readOption { r.readList { r.readString() } }
        val url = r.readOption { r.readString() }
        val language = r.readOption { r.readString() } ?: "en"
        r.readOption { r.readString() } // thumbnail
        r.readBool() // locked

        return AidokuChapter(
            id = key,
            title = title,
            volumeNumber = volumeNumber,
            chapterNumber = chapterNumber,
            dateUploaded = dateUploaded,
            scanlator = scanlators?.joinToString(", "),
            url = url,
            lang = language,
        )
    }

    private fun readPage(r: Reader): AidokuPage {
        val variant = r.readUIntVarint().toInt()
        var url: String? = null
        var text: String? = null
        when (variant) {
            0 -> { // PageContent::Url(String, Option<PageContext>)
                url = r.readString()
                r.readOption {
                    val count = r.readUIntVarint().toInt()
                    repeat(count) {
                        r.readString()
                        r.readString()
                    }
                }
            }
            1 -> { // PageContent::Text(String)
                text = r.readString()
            }
            2 -> { // PageContent::Image(ImageRef) -> i32 rid
                r.readSInt32()
            }
            3 -> { // PageContent::Zip(String, String)
                url = r.readString()
                r.readString()
            }
        }
        r.readOption { r.readString() } // thumbnail
        r.readBool() // has_description
        r.readOption { r.readString() } // description
        return AidokuPage(index = 0, url = url, text = text)
    }

    fun decodeListings(bytes: ByteArray): List<AidokuListing> {
        val r = Reader(bytes)
        return r.readList { readListing(r) }
    }

    fun decodeHomeLayout(bytes: ByteArray): AidokuHomeLayout {
        val r = Reader(bytes)
        val components = r.readList { readHomeComponent(r) }
        return AidokuHomeLayout(components = components)
    }

    fun encodePageContext(context: Map<String, String>): ByteArray = Writer().apply {
        writeUIntVarint(context.size.toLong())
        context.forEach { (k, v) ->
            writeString(k)
            writeString(v)
        }
    }.toByteArray()

    fun encodeStringMap(map: Map<String, String>): ByteArray = encodePageContext(map)

    fun encodePage(page: AidokuPage): ByteArray = Writer().apply {
        if (!page.text.isNullOrBlank()) {
            writeUIntVarint(1)
            writeString(page.text)
        } else {
            writeUIntVarint(0)
            writeString(page.url.orEmpty())
            writeOption<Map<String, String>>(null) {}
        }
        writeOption<String>(null) {} // thumbnail
        writeBool(false) // has_description
        writeOption<String>(null) {} // description
    }.toByteArray()

    fun decodeString(bytes: ByteArray): String = Reader(bytes).readString()

    fun decodeBool(bytes: ByteArray): Boolean = Reader(bytes).readBool()

    fun decodeStringList(bytes: ByteArray): List<String> = Reader(bytes).let { r ->
        r.readList { r.readString() }
    }

    fun decodeDeepLink(bytes: ByteArray): AidokuDeepLink? {
        val r = Reader(bytes)
        return r.readOption {
            val mangaKey = r.readOption { r.readString() }
            val chapterKey = r.readOption { r.readString() }
            val listing = r.readOption { readListing(r) }
            AidokuDeepLink(
                manga = mangaKey?.let { AidokuManga(id = it, title = "") },
                chapter = chapterKey?.let { AidokuChapter(id = it) },
                listing = listing,
            )
        }
    }

    fun decodeDynamicFilters(bytes: ByteArray): List<AidokuFilterSchema> = runCatching {
        val r = Reader(bytes)
        r.readList {
            val typeIdx = r.readUIntVarint().toInt()
            val name = r.readString()
            val typeName = when (typeIdx) {
                0 -> "text"
                1 -> "sort"
                2 -> "check"
                3 -> "select"
                4 -> "range"
                5 -> "multi-select"
                else -> "text"
            }
            AidokuFilterSchema(type = typeName, name = name)
        }
    }.getOrDefault(emptyList())

    fun decodeDynamicSettings(bytes: ByteArray): List<AidokuSettingSchema> = runCatching {
        val r = Reader(bytes)
        r.readList {
            val typeIdx = r.readUIntVarint().toInt()
            val key = r.readString()
            val title = r.readString()
            AidokuSettingSchema(type = "setting_$typeIdx", key = key, title = title)
        }
    }.getOrDefault(emptyList())

    private fun readListing(r: Reader): AidokuListing {
        val id = r.readString()
        val name = r.readString()
        val kind = r.readUIntVarint().toInt()
        return AidokuListing(name = name, nsfw = kind == 2, id = id)
    }

    private fun readHomeComponent(r: Reader): AidokuHomeComponent {
        val title = r.readOption { r.readString() }
        val subtitle = r.readOption { r.readString() }
        val value = when (val variant = r.readUIntVarint().toInt()) {
            0 -> AidokuHomeComponentValue.ImageScroller(
                links = r.readList { readHomeLink(r) },
                autoScrollInterval = r.readOption { r.readF32() },
                width = r.readOption { r.readSInt32() },
                height = r.readOption { r.readSInt32() },
            )
            1 -> AidokuHomeComponentValue.BigScroller(
                entries = r.readList { readManga(r).first },
                autoScrollInterval = r.readOption { r.readF32() },
            )
            2 -> AidokuHomeComponentValue.Scroller(
                entries = r.readList { readHomeLink(r) },
                listing = r.readOption { readListing(r) },
            )
            3 -> AidokuHomeComponentValue.MangaList(
                ranking = r.readBool(),
                pageSize = r.readOption { r.readSInt32() },
                entries = r.readList { readHomeLink(r) },
                listing = r.readOption { readListing(r) },
            )
            4 -> AidokuHomeComponentValue.MangaChapterList(
                pageSize = r.readOption { r.readSInt32() },
                entries = r.readList {
                    AidokuMangaWithChapter(
                        manga = readManga(r).first,
                        chapter = readChapter(r),
                    )
                },
                listing = r.readOption { readListing(r) },
            )
            5 -> AidokuHomeComponentValue.Filters(
                items = r.readList { readHomeFilterItem(r) },
            )
            6 -> AidokuHomeComponentValue.Links(
                links = r.readList { readHomeLink(r) },
            )
            else -> throw IllegalStateException("Unknown HomeComponentValue variant: $variant")
        }
        return AidokuHomeComponent(title = title, subtitle = subtitle, value = value)
    }

    private fun readHomeLink(r: Reader): AidokuHomeLink {
        val title = r.readString()
        val subtitle = r.readOption { r.readString() }
        val imageUrl = r.readOption { r.readString() }
        val value = r.readOption {
            when (val variant = r.readUIntVarint().toInt()) {
                0 -> AidokuHomeLinkValue.Url(r.readString())
                1 -> AidokuHomeLinkValue.Listing(readListing(r))
                2 -> AidokuHomeLinkValue.Manga(readManga(r).first)
                else -> throw IllegalStateException("Unknown LinkValue variant: $variant")
            }
        }
        return AidokuHomeLink(
            title = title,
            subtitle = subtitle,
            imageUrl = imageUrl,
            value = value,
        )
    }

    private fun readHomeFilterItem(r: Reader): AidokuHomeFilterItem {
        val title = r.readString()
        val values = r.readOption { r.readList { readFilterValue(r) } } ?: emptyList()
        return AidokuHomeFilterItem(title = title, values = values)
    }

    private fun readFilterValue(r: Reader): AidokuFilterValue {
        return when (val variant = r.readUIntVarint().toInt()) {
            0 -> {
                val id = r.readString()
                val value = r.readString()
                AidokuFilterValue.Title(name = id, value = value)
            }
            1 -> {
                val id = r.readString()
                val index = r.readSInt32()
                val ascending = r.readBool()
                AidokuFilterValue.Sort(name = id, index = index, ascending = ascending)
            }
            2 -> {
                val id = r.readString()
                val value = r.readSInt32()
                AidokuFilterValue.Check(name = id, value = value)
            }
            3 -> {
                val id = r.readString()
                val value = r.readString()
                AidokuFilterValue.Select(name = id, value = value.toIntOrNull() ?: 0)
            }
            4 -> {
                val id = r.readString()
                val included = r.readList { r.readString() }
                r.readList { r.readString() } // excluded
                AidokuFilterValue.Genre(name = id, included = included.isNotEmpty())
            }
            5 -> {
                val id = r.readString()
                r.readOption { r.readF32() } // from
                r.readOption { r.readF32() } // to
                AidokuFilterValue.Title(name = id, value = "")
            }
            else -> throw IllegalStateException("Unknown FilterValue variant: $variant")
        }
    }
}

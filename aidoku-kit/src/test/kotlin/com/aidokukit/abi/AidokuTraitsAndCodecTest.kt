package com.aidokukit.abi

import com.aidokukit.model.AidokuChapter
import com.aidokukit.model.AidokuHomeComponentValue
import com.aidokukit.model.AidokuManga
import com.aidokukit.model.AidokuMangaStatus
import com.aidokukit.model.AidokuPage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AidokuTraitsAndCodecTest {

    @Test
    fun `round-trips Manga and Chapter via PostcardCodec`() {
        val manga = AidokuManga(
            id = "manga-123",
            title = "Test Manga",
            author = "Author A",
            artist = "Artist B",
            description = "Synopsis",
            categories = listOf("Action", "Fantasy"),
            coverUrl = "https://example.com/cover.jpg",
            url = "https://example.com/manga-123",
            status = AidokuMangaStatus.ONGOING,
        )

        val encoded = PostcardCodec.encodeManga(manga)
        val (decoded, chapters) = PostcardCodec.decodeMangaWithChapters(encoded)

        assertEquals(manga.id, decoded.id)
        assertEquals(manga.title, decoded.title)
        assertEquals(manga.author, decoded.author)
        assertEquals(manga.artist, decoded.artist)
        assertEquals(manga.categories, decoded.categories)
        assertEquals(manga.coverUrl, decoded.coverUrl)
        assertEquals(manga.status, decoded.status)
        assertTrue(chapters.isEmpty())
    }

    @Test
    fun `decodes DeepLink, DynamicFilters, and DynamicSettings`() {
        // DeepLink: Option::Some(manga_key = Some("m1"), chapter_key = None, listing = None)
        val dlBytes = PostcardCodec.Writer().apply {
            writeBool(true) // Some(DeepLinkResult)
            writeOption("m1") { writeString(it) }
            writeOption<String>(null) {}
            writeOption<Unit>(null) {}
        }.toByteArray()

        val dl = PostcardCodec.decodeDeepLink(dlBytes)
        assertNotNull(dl)
        assertEquals("m1", dl?.manga?.id)

        // DynamicFilters: Vec of 1 Text filter
        val filterBytes = PostcardCodec.Writer().apply {
            writeUIntVarint(1)
            writeUIntVarint(0) // Text
            writeString("Genre")
        }.toByteArray()
        val filters = PostcardCodec.decodeDynamicFilters(filterBytes)
        assertEquals(1, filters.size)
        assertEquals("text", filters[0].type)
        assertEquals("Genre", filters[0].name)

        // DynamicSettings: Vec of 1 setting
        val settingBytes = PostcardCodec.Writer().apply {
            writeUIntVarint(1)
            writeUIntVarint(2)
            writeString("lang")
            writeString("Language")
        }.toByteArray()
        val settings = PostcardCodec.decodeDynamicSettings(settingBytes)
        assertEquals(1, settings.size)
        assertEquals("lang", settings[0].key)
        assertEquals("Language", settings[0].title)
    }

    @Test
    fun `encodes Page, PageContext, and decodes HomePartialComponents`() {
        val pageBytes = PostcardCodec.encodePage(AidokuPage(index = 0, url = "https://img/1.png"))
        assertTrue(pageBytes.isNotEmpty())

        val ctxBytes = PostcardCodec.encodePageContext(mapOf("Referer" to "https://site.com"))
        assertTrue(ctxBytes.isNotEmpty())

        // HomePartialResult::Component(HomeComponent(title="Popular", value=Links([])))
        val partialBytes = PostcardCodec.Writer().apply {
            writeUIntVarint(1) // Component
            writeOption("Popular") { writeString(it) }
            writeOption<String>(null) {}
            writeUIntVarint(6) // Links
            writeUIntVarint(0) // empty list
        }.toByteArray()

        val components = PostcardCodec.decodeHomePartialComponents(partialBytes)
        assertEquals(1, components.size)
        assertEquals("Popular", components[0].title)
        assertTrue(components[0].value is AidokuHomeComponentValue.Links)
    }

    @Test
    fun `decodes primitive strings, bools, and string lists`() {
        val strBytes = PostcardCodec.Writer().apply { writeString("https://base.url") }.toByteArray()
        assertEquals("https://base.url", PostcardCodec.decodeString(strBytes))

        val boolBytes = PostcardCodec.Writer().apply { writeBool(true) }.toByteArray()
        assertTrue(PostcardCodec.decodeBool(boolBytes))

        val listBytes = PostcardCodec.Writer().apply {
            writeList(listOf("c1", "c2")) { writeString(it) }
        }.toByteArray()
        assertEquals(listOf("c1", "c2"), PostcardCodec.decodeStringList(listBytes))

        val chBytes = PostcardCodec.encodeChapter(AidokuChapter(id = "ch-1", chapterNumber = 12f))
        assertTrue(chBytes.isNotEmpty())
    }
}

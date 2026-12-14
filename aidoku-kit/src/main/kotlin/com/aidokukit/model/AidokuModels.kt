package com.aidokukit.model

import kotlinx.serialization.Serializable

/**
 * Publication status matching Aidoku's MangaStatus enum.
 */
enum class AidokuMangaStatus(val value: Int) {
    UNKNOWN(0),
    ONGOING(1),
    COMPLETED(2),
    CANCELLED(3),
    HIATUS(4);

    companion object {
        fun fromInt(value: Int): AidokuMangaStatus =
            entries.firstOrNull { it.value == value } ?: UNKNOWN
    }
}

/**
 * Content rating matching Aidoku's MangaContentRating enum.
 */
enum class AidokuContentRating(val value: Int) {
    SAFE(0),
    SUGGESTIVE(1),
    NSFW(2);

    companion object {
        fun fromInt(value: Int): AidokuContentRating =
            entries.firstOrNull { it.value == value } ?: SAFE
    }
}

/**
 * Viewer/reading direction matching Aidoku's MangaViewer enum.
 */
enum class AidokuMangaViewer(val value: Int) {
    DEFAULT(0),
    RTL(1),
    LTR(2),
    VERTICAL(3),
    SCROLL(4);

    companion object {
        fun fromInt(value: Int): AidokuMangaViewer =
            entries.firstOrNull { it.value == value } ?: DEFAULT
    }
}

/**
 * Named listing defined by a source (e.g., Popular, Latest).
 */
@Serializable
data class AidokuListing(
    val name: String = "",
    val nsfw: Boolean = false,
    val id: String = name,
)

/**
 * Pure Kotlin representation of an Aidoku Manga.
 */
data class AidokuManga(
    val id: String,
    val title: String,
    val author: String? = null,
    val artist: String? = null,
    val description: String? = null,
    val categories: List<String> = emptyList(),
    val coverUrl: String? = null,
    val url: String? = null,
    val status: AidokuMangaStatus = AidokuMangaStatus.UNKNOWN,
    val contentRating: AidokuContentRating = AidokuContentRating.SAFE,
    val viewer: AidokuMangaViewer = AidokuMangaViewer.DEFAULT,
)

/**
 * Paginated result returned by `getMangaList` and `getMangaListing`.
 */
data class AidokuMangaPageResult(
    val manga: List<AidokuManga>,
    val hasMore: Boolean,
)

/**
 * Pure Kotlin representation of an Aidoku Chapter.
 */
data class AidokuChapter(
    val id: String,
    val title: String? = null,
    val volumeNumber: Float? = null,
    val chapterNumber: Float? = null,
    val dateUploaded: Long? = null,
    val scanlator: String? = null,
    val url: String? = null,
    val lang: String = "en",
)

/**
 * Pure Kotlin representation of an Aidoku Page.
 */
data class AidokuPage(
    val index: Int,
    val url: String? = null,
    val base64: String? = null,
    val text: String? = null,
)

/**
 * Filter value passed into `getMangaList`.
 */
sealed class AidokuFilterValue(val type: Int, val name: String) {
    class Title(name: String = "Title", val value: String) : AidokuFilterValue(1, name)
    class Author(name: String = "Author", val value: String) : AidokuFilterValue(2, name)
    class Select(name: String, val value: Int) : AidokuFilterValue(3, name)
    class Sort(name: String, val index: Int, val ascending: Boolean) : AidokuFilterValue(4, name)
    class Check(name: String, val value: Int) : AidokuFilterValue(5, name)
    class Group(name: String, val filters: List<AidokuFilterValue>) : AidokuFilterValue(6, name)
    class Genre(name: String, val included: Boolean, val excluded: Boolean = false) :
        AidokuFilterValue(7, name)
}

/**
 * Deep link resolution result from `handle_deep_link`.
 */
data class AidokuDeepLink(
    val manga: AidokuManga? = null,
    val chapter: AidokuChapter? = null,
    val listing: AidokuListing? = null,
)

/**
 * Custom HTTP request returned by `get_image_request` for protected covers/pages.
 */
data class AidokuImageRequest(
    val url: String,
    val method: String = "GET",
    val headers: Map<String, String> = emptyMap(),
    val body: ByteArray? = null,
)

/**
 * Home page layout returned by `get_home` in `aidoku-rs` sources.
 */
data class AidokuHomeLayout(
    val components: List<AidokuHomeComponent>,
)

data class AidokuHomeComponent(
    val title: String? = null,
    val subtitle: String? = null,
    val value: AidokuHomeComponentValue,
)

sealed class AidokuHomeLinkValue {
    data class Url(val url: String) : AidokuHomeLinkValue()
    data class Listing(val listing: AidokuListing) : AidokuHomeLinkValue()
    data class Manga(val manga: AidokuManga) : AidokuHomeLinkValue()
}

data class AidokuHomeLink(
    val title: String,
    val subtitle: String? = null,
    val imageUrl: String? = null,
    val value: AidokuHomeLinkValue? = null,
)

data class AidokuMangaWithChapter(
    val manga: AidokuManga,
    val chapter: AidokuChapter,
)

data class AidokuHomeFilterItem(
    val title: String,
    val values: List<AidokuFilterValue> = emptyList(),
)

sealed class AidokuHomeComponentValue {
    data class ImageScroller(
        val links: List<AidokuHomeLink>,
        val autoScrollInterval: Float? = null,
        val width: Int? = null,
        val height: Int? = null,
    ) : AidokuHomeComponentValue()

    data class BigScroller(
        val entries: List<AidokuManga>,
        val autoScrollInterval: Float? = null,
    ) : AidokuHomeComponentValue()

    data class Scroller(
        val entries: List<AidokuHomeLink>,
        val listing: AidokuListing? = null,
    ) : AidokuHomeComponentValue()

    data class MangaList(
        val ranking: Boolean,
        val pageSize: Int? = null,
        val entries: List<AidokuHomeLink>,
        val listing: AidokuListing? = null,
    ) : AidokuHomeComponentValue()

    data class MangaChapterList(
        val pageSize: Int? = null,
        val entries: List<AidokuMangaWithChapter>,
        val listing: AidokuListing? = null,
    ) : AidokuHomeComponentValue()

    data class Filters(
        val items: List<AidokuHomeFilterItem>,
    ) : AidokuHomeComponentValue()

    data class Links(
        val links: List<AidokuHomeLink>,
    ) : AidokuHomeComponentValue()
}

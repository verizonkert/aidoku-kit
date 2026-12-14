package com.aidokukit.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * Entry in an Aidoku repository index (`index.min.json` or `index.json`).
 */
@Serializable
data class AidokuRepoSource(
    val id: String,
    val name: String,
    val version: Int = 1,
    val icon: String? = null,
    val file: String? = null,
    val lang: String = "en",
    val nsfw: Int = 0,
    val minAppVersion: String? = null,
    val maxAppVersion: String? = null,
) {
    /** Resolves the `.aix` download URL relative to the repository base URL. */
    fun resolveAixUrl(repoBaseUrl: String): String {
        val target = file ?: "sources/$id-v$version.aix"
        if (target.startsWith("http://") || target.startsWith("https://")) {
            return target
        }
        val normalizedBase = repoBaseUrl.trimEnd('/')
        val normalizedTarget = target.trimStart('/')
        return "$normalizedBase/$normalizedTarget"
    }

    /** Resolves the icon URL relative to the repository base URL, if present. */
    fun resolveIconUrl(repoBaseUrl: String): String? {
        val iconPath = icon ?: return null
        if (iconPath.startsWith("http://") || iconPath.startsWith("https://")) {
            return iconPath
        }
        val normalizedBase = repoBaseUrl.trimEnd('/')
        val normalizedIcon = iconPath.trimStart('/')
        return "$normalizedBase/$normalizedIcon"
    }
}

/**
 * Parsed Aidoku repository index.
 */
data class AidokuRepository(
    val baseUrl: String,
    val name: String? = null,
    val sources: List<AidokuRepoSource>,
)

/**
 * Metadata inside `Payload/source.json` of an unpacked `.aix` package.
 */
@Serializable
data class AidokuSourceManifest(
    val info: Info,
    val listings: List<AidokuListing> = emptyList(),
) {
    @Serializable
    data class Info(
        val id: String,
        val name: String,
        val version: Int = 1,
        val lang: String = "en",
        val url: String? = null,
        val urls: List<String> = emptyList(),
        val nsfw: Int = 0,
    )
}

/**
 * Flat `source.json` variant used by some Aidoku packages.
 */
@Serializable
internal data class FlatSourceInfo(
    val id: String,
    val name: String,
    val version: Int = 1,
    val lang: String = "en",
    val url: String? = null,
    val urls: List<String> = emptyList(),
    val nsfw: Int = 0,
    val listings: List<AidokuListing> = emptyList(),
)

/**
 * Filter schema item from `Payload/filters.json`.
 */
@Serializable
data class AidokuFilterSchema(
    val type: String,
    val name: String = "",
    val default: JsonElement? = null,
    val options: List<String> = emptyList(),
    val ids: List<String> = emptyList(),
    val filters: JsonArray? = null,
    @SerialName("canExclude") val canExclude: Boolean = false,
) {
    val defaultInt: Int?
        get() = runCatching { default?.jsonPrimitive?.intOrNull }.getOrNull()
}

/**
 * Setting schema item from `Payload/settings.json`.
 */
@Serializable
data class AidokuSettingSchema(
    val type: String,
    val key: String = "",
    val title: String = "",
    val subtitle: String? = null,
    val default: JsonElement? = null,
    val values: List<String> = emptyList(),
    val titles: List<String> = emptyList(),
    val items: List<JsonObject> = emptyList(),
    val placeholder: String? = null,
    val notification: String? = null,
    val requires: String? = null,
) {
    val defaultBoolean: Boolean?
        get() = runCatching { default?.jsonPrimitive?.booleanOrNull }.getOrNull()

    val defaultString: String?
        get() = runCatching { default?.jsonPrimitive?.contentOrNull }.getOrNull()
}

/**
 * Represents an unpacked `.aix` extension on disk.
 */
data class InstalledAidokuSource(
    val sourceId: String,
    val directoryPath: String,
    val wasmFilePath: String,
    val iconFilePath: String? = null,
    val manifest: AidokuSourceManifest,
    val filters: List<AidokuFilterSchema>,
    val settings: List<AidokuSettingSchema>,
)

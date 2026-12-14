package com.aidokukit.repo

import com.aidokukit.model.AidokuRepoSource
import com.aidokukit.model.AidokuRepository
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException

/**
 * Fetches and parses Aidoku repository index JSON files (`index.min.json` or `index.json`).
 */
class AidokuRepoClient(
    private val httpClient: OkHttpClient,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }

    /**
     * Downloads and parses an Aidoku repository index.
     *
     * Accepts either a direct URL to `index.min.json` / `index.json`, or a base repository URL
     * (in which case `/index.min.json` is appended).
     */
    suspend fun fetchRepository(repoOrIndexUrl: String): AidokuRepository = withContext(ioDispatcher) {
        val indexUrl = normalizeIndexUrl(repoOrIndexUrl)
        val baseUrl = indexUrl.substringBeforeLast('/')

        val request = Request.Builder().url(indexUrl).get().build()
        val bodyText = httpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw IOException("Failed to fetch Aidoku repository ($indexUrl): HTTP ${response.code}")
            }
            response.body?.string() ?: throw IOException("Empty response body from $indexUrl")
        }

        parseRepositoryJson(baseUrl, bodyText)
    }

    internal fun parseRepositoryJson(baseUrl: String, jsonString: String): AidokuRepository {
        val root = json.parseToJsonElement(jsonString)
        return when (root) {
            is JsonArray -> {
                val sources = root.map { json.decodeFromJsonElement<AidokuRepoSource>(it) }
                AidokuRepository(baseUrl = baseUrl, sources = sources)
            }
            is JsonObject -> {
                val name = root["name"]?.jsonPrimitive?.content
                val sourcesElement = root["sources"]
                    ?: throw IllegalArgumentException("Aidoku index object missing 'sources' array")
                val sources = json.decodeFromJsonElement<List<AidokuRepoSource>>(sourcesElement)
                AidokuRepository(baseUrl = baseUrl, name = name, sources = sources)
            }
            else -> throw IllegalArgumentException("Unexpected JSON root type in Aidoku repository index")
        }
    }

    private fun normalizeIndexUrl(url: String): String {
        val trimmed = url.trim().trimEnd('/')
        return if (trimmed.endsWith(".json", ignoreCase = true)) {
            trimmed
        } else {
            "$trimmed/index.min.json"
        }
    }
}

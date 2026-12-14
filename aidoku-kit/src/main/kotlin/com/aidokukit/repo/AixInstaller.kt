package com.aidokukit.repo

import com.aidokukit.model.AidokuFilterSchema
import com.aidokukit.model.AidokuListing
import com.aidokukit.model.AidokuSettingSchema
import com.aidokukit.model.AidokuSourceManifest
import com.aidokukit.model.FlatSourceInfo
import com.aidokukit.model.InstalledAidokuSource
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.zip.ZipInputStream

/**
 * Downloads and unpacks `.aix` Aidoku source packages into a structured directory.
 *
 * Expected `.aix` ZIP layout:
 * - `Payload/main.wasm`
 * - `Payload/source.json`
 * - `Payload/filters.json` (optional)
 * - `Payload/settings.json` (optional)
 */
class AixInstaller(
    private val httpClient: OkHttpClient,
    private val installRootDir: File,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }

    /**
     * Downloads an `.aix` package from [aixUrl] and installs it under [installRootDir].
     */
    suspend fun installFromUrl(aixUrl: String): InstalledAidokuSource = withContext(ioDispatcher) {
        val request = Request.Builder().url(aixUrl).get().build()
        httpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw IOException("Failed to download .aix ($aixUrl): HTTP ${response.code}")
            }
            val stream = response.body?.byteStream()
                ?: throw IOException("Empty .aix response body from $aixUrl")
            installFromStream(stream)
        }
    }

    /**
     * Unpacks a local `.aix` file into [installRootDir].
     */
    suspend fun installFromFile(aixFile: File): InstalledAidokuSource = withContext(ioDispatcher) {
        aixFile.inputStream().use { installFromStream(it) }
    }

    /**
     * Reads an already-unpacked Aidoku source directory from disk.
     */
    suspend fun loadInstalled(sourceDir: File): InstalledAidokuSource = withContext(ioDispatcher) {
        val wasmFile = File(sourceDir, "main.wasm")
        val sourceJsonFile = File(sourceDir, "source.json")
        if (!wasmFile.isFile || !sourceJsonFile.isFile) {
            throw IOException("Invalid installed Aidoku source in ${sourceDir.absolutePath}")
        }

        val manifest = parseSourceManifest(sourceJsonFile.readText())
        val filtersFile = File(sourceDir, "filters.json")
        val filters = if (filtersFile.isFile) {
            parseFilters(filtersFile.readText())
        } else {
            emptyList()
        }
        val settingsFile = File(sourceDir, "settings.json")
        val settings = if (settingsFile.isFile) {
            parseSettings(settingsFile.readText())
        } else {
            emptyList()
        }
        val iconFile = listOf("icon.png", "Icon.png")
            .map { File(sourceDir, it) }
            .firstOrNull { it.isFile }

        InstalledAidokuSource(
            sourceId = manifest.info.id,
            directoryPath = sourceDir.absolutePath,
            wasmFilePath = wasmFile.absolutePath,
            iconFilePath = iconFile?.absolutePath,
            manifest = manifest,
            filters = filters,
            settings = settings,
        )
    }

    /**
     * Lists all valid installed Aidoku sources under [installRootDir].
     */
    suspend fun listInstalled(): List<InstalledAidokuSource> = withContext(ioDispatcher) {
        if (!installRootDir.exists()) return@withContext emptyList()
        installRootDir.listFiles()
            ?.filter { it.isDirectory && File(it, "main.wasm").isFile && File(it, "source.json").isFile }
            ?.mapNotNull { dir -> runCatching { loadInstalled(dir) }.getOrNull() }
            ?: emptyList()
    }

    /**
     * Deletes an installed source directory by [sourceId].
     */
    suspend fun uninstall(sourceId: String): Boolean = withContext(ioDispatcher) {
        val target = File(installRootDir, sanitizeId(sourceId))
        target.exists() && target.deleteRecursively()
    }

    private suspend fun installFromStream(inputStream: InputStream): InstalledAidokuSource {
        installRootDir.mkdirs()
        val stagingDir = File(installRootDir, ".staging_${System.nanoTime()}")
        stagingDir.mkdirs()

        try {
            extractPayload(inputStream, stagingDir)

            val wasmFile = File(stagingDir, "main.wasm")
            val sourceJsonFile = File(stagingDir, "source.json")
            if (!wasmFile.isFile) {
                throw IOException("Invalid .aix archive: missing Payload/main.wasm")
            }
            if (!sourceJsonFile.isFile) {
                throw IOException("Invalid .aix archive: missing Payload/source.json")
            }

            val manifest = parseSourceManifest(sourceJsonFile.readText())
            val finalDir = File(installRootDir, sanitizeId(manifest.info.id))
            if (finalDir.exists()) {
                finalDir.deleteRecursively()
            }
            if (!stagingDir.renameTo(finalDir)) {
                stagingDir.copyRecursively(finalDir, overwrite = true)
                stagingDir.deleteRecursively()
            }

            return loadInstalled(finalDir)
        } catch (t: Throwable) {
            stagingDir.deleteRecursively()
            throw t
        }
    }

    private fun extractPayload(inputStream: InputStream, targetDir: File) {
        val canonicalTarget = targetDir.canonicalPath + File.separator
        ZipInputStream(inputStream.buffered()).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                if (!entry.isDirectory) {
                    val normalizedName = entry.name.replace('\\', '/')
                    val relativePath = when {
                        normalizedName.startsWith("Payload/") -> normalizedName.removePrefix("Payload/")
                        normalizedName == "main.wasm" || normalizedName == "source.json" ||
                            normalizedName == "filters.json" || normalizedName == "settings.json" ||
                            normalizedName.equals("icon.png", ignoreCase = true) -> normalizedName
                        else -> null
                    }

                    if (!relativePath.isNullOrBlank()) {
                        val outFile = File(targetDir, relativePath)
                        // Guard against Zip Slip path traversal
                        if (!outFile.canonicalPath.startsWith(canonicalTarget)) {
                            throw SecurityException("Blocked unsafe ZIP entry: ${entry.name}")
                        }
                        outFile.parentFile?.mkdirs()
                        outFile.outputStream().use { out -> zis.copyTo(out) }
                    }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
    }

    internal fun parseSourceManifest(rawJson: String): AidokuSourceManifest {
        val element = json.parseToJsonElement(rawJson)
        if (element is JsonObject && "info" in element) {
            return json.decodeFromString(AidokuSourceManifest.serializer(), rawJson)
        }
        val flat = json.decodeFromString(FlatSourceInfo.serializer(), rawJson)
        return AidokuSourceManifest(
            info = AidokuSourceManifest.Info(
                id = flat.id,
                name = flat.name,
                version = flat.version,
                lang = flat.lang,
                url = flat.url,
                urls = flat.urls,
                nsfw = flat.nsfw,
            ),
            listings = flat.listings,
        )
    }

    private fun parseFilters(rawJson: String): List<AidokuFilterSchema> =
        json.decodeFromString(rawJson)

    private fun parseSettings(rawJson: String): List<AidokuSettingSchema> =
        json.decodeFromString(rawJson)

    private fun sanitizeId(sourceId: String): String =
        sourceId.replace(Regex("[^a-zA-Z0-9._-]"), "_")
}

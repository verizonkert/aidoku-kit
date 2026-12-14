package com.aidokukit

import android.content.Context
import android.util.LruCache
import com.aidokukit.abi.AidokuHostBridge
import com.aidokukit.abi.AidokuPreferences
import com.aidokukit.abi.SharedPreferencesAidokuStore
import com.aidokukit.model.AidokuRepoSource
import com.aidokukit.model.AidokuRepository
import com.aidokukit.model.InstalledAidokuSource
import com.aidokukit.repo.AidokuRepoClient
import com.aidokukit.repo.AixInstaller
import com.aidokukit.source.AidokuSource
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import okhttp3.OkHttpClient
import java.io.File

/**
 * Main entry point for `aidoku-kit`: manages Aidoku repositories, `.aix` package installation,
 * and an LRU-cached pool of WAMR-backed [AidokuSource] instances.
 */
class AidokuKit private constructor(
    private val context: Context,
    private val httpClient: OkHttpClient,
    private val installRootDir: File,
    private val ioDispatcher: CoroutineDispatcher,
    private val preferencesFactory: (String) -> AidokuPreferences,
    maxCachedSources: Int,
) {
    private val repoClient = AidokuRepoClient(httpClient, ioDispatcher)
    private val installer = AixInstaller(httpClient, installRootDir, ioDispatcher)

    private val sourceCache = object : LruCache<String, AidokuSource>(maxCachedSources.coerceAtLeast(1)) {
        override fun entryRemoved(
            evicted: Boolean,
            key: String,
            oldValue: AidokuSource,
            newValue: AidokuSource?,
        ) {
            if (oldValue !== newValue) {
                oldValue.close()
            }
        }
    }

    suspend fun fetchRepository(repoOrIndexUrl: String): AidokuRepository =
        repoClient.fetchRepository(repoOrIndexUrl)

    suspend fun installSource(repoBaseUrl: String, source: AidokuRepoSource): InstalledAidokuSource {
        sourceCache.remove(source.id)
        return installer.installFromUrl(source.resolveAixUrl(repoBaseUrl))
    }

    suspend fun installFromUrl(aixUrl: String): InstalledAidokuSource =
        installer.installFromUrl(aixUrl)

    suspend fun installFromFile(aixFile: File): InstalledAidokuSource =
        installer.installFromFile(aixFile)

    suspend fun listInstalledSources(): List<InstalledAidokuSource> =
        installer.listInstalled()

    suspend fun uninstallSource(sourceId: String): Boolean {
        sourceCache.remove(sourceId)
        return installer.uninstall(sourceId)
    }

    /**
     * Loads (or retrieves from the LRU cache) an [AidokuSource] ready to execute WASM calls.
     */
    fun getOrLoadSource(installed: InstalledAidokuSource): AidokuSource {
        sourceCache.get(installed.sourceId)?.let { return it }

        val prefs = preferencesFactory(installed.sourceId)
        val bridge = AidokuHostBridge(
            sourceId = installed.sourceId,
            httpClient = httpClient,
            preferences = prefs,
            context = context,
        )
        val source = AidokuSource(installed, bridge, ioDispatcher)
        sourceCache.put(installed.sourceId, source)
        return source
    }

    /**
     * Returns the [AidokuPreferences] store for [sourceId].
     */
    fun getPreferences(sourceId: String): AidokuPreferences = preferencesFactory(sourceId)

    /**
     * Unloads all cached WAMR instances and frees native memory.
     */
    fun closeAll() {
        sourceCache.evictAll()
    }

    class Builder(private val context: Context) {
        private var httpClient: OkHttpClient = OkHttpClient()
        private var installRootDir: File = File(context.filesDir, "aidoku_sources")
        private var ioDispatcher: CoroutineDispatcher = Dispatchers.IO
        private var maxCachedSources: Int = 4
        private var preferencesFactory: (String) -> AidokuPreferences = { sourceId ->
            SharedPreferencesAidokuStore(context.applicationContext, sourceId)
        }

        fun httpClient(client: OkHttpClient) = apply { this.httpClient = client }
        fun installDir(dir: File) = apply { this.installRootDir = dir }
        fun ioDispatcher(dispatcher: CoroutineDispatcher) = apply { this.ioDispatcher = dispatcher }
        fun maxCachedSources(count: Int) = apply { this.maxCachedSources = count }
        fun preferencesFactory(factory: (String) -> AidokuPreferences) =
            apply { this.preferencesFactory = factory }

        fun build(): AidokuKit = AidokuKit(
            context = context.applicationContext,
            httpClient = httpClient,
            installRootDir = installRootDir,
            ioDispatcher = ioDispatcher,
            preferencesFactory = preferencesFactory,
            maxCachedSources = maxCachedSources,
        )
    }
}

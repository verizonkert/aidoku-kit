package com.aidokukit.repo

import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class AidokuRepoAndInstallerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `parses array-style index min json`() {
        val client = AidokuRepoClient(OkHttpClient())
        val raw = """
            [
              {
                "id": "en.mangadex",
                "name": "MangaDex",
                "version": 5,
                "lang": "en",
                "file": "sources/en.mangadex-v5.aix",
                "nsfw": 0
              }
            ]
        """.trimIndent()

        val repo = client.parseRepositoryJson("https://example.com/sources", raw)
        assertEquals(1, repo.sources.size)
        assertEquals("en.mangadex", repo.sources[0].id)
        assertEquals(
            "https://example.com/sources/sources/en.mangadex-v5.aix",
            repo.sources[0].resolveAixUrl(repo.baseUrl),
        )
    }

    @Test
    fun `parses object-style index json`() {
        val client = AidokuRepoClient(OkHttpClient())
        val raw = """
            {
              "name": "Community Sources",
              "sources": [
                { "id": "en.test", "name": "TestSource", "version": 2 }
              ]
            }
        """.trimIndent()

        val repo = client.parseRepositoryJson("https://example.com", raw)
        assertEquals("Community Sources", repo.name)
        assertEquals(1, repo.sources.size)
        assertEquals("https://example.com/sources/en.test-v2.aix", repo.sources[0].resolveAixUrl(repo.baseUrl))
    }

    @Test
    fun `installs aix zip and extracts payload files`() = runTest {
        val rootDir = tempFolder.newFolder("installed")
        val aixFile = tempFolder.newFile("test.aix")

        ZipOutputStream(aixFile.outputStream()).use { zos ->
            zos.putNextEntry(ZipEntry("Payload/main.wasm"))
            zos.write(byteArrayOf(0x00, 0x61, 0x73, 0x6D, 0x01, 0x00, 0x00, 0x00))
            zos.closeEntry()

            zos.putNextEntry(ZipEntry("Payload/source.json"))
            zos.write("""{"info":{"id":"en.demo","name":"Demo","version":3,"lang":"en"}}""".toByteArray())
            zos.closeEntry()

            zos.putNextEntry(ZipEntry("Payload/filters.json"))
            zos.write("""[{"type":"title","name":"Title"}]""".toByteArray())
            zos.closeEntry()
        }

        val installer = AixInstaller(OkHttpClient(), rootDir)
        val installed = installer.installFromFile(aixFile)

        assertEquals("en.demo", installed.sourceId)
        assertEquals("Demo", installed.manifest.info.name)
        assertEquals(1, installed.filters.size)
        assertTrue(File(installed.wasmFilePath).isFile)
    }
}

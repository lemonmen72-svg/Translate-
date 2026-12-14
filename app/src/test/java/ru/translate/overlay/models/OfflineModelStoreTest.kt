package ru.translate.overlay.models

import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OfflineModelStoreTest {
    @get:Rule val folder = TemporaryFolder()

    private val payload = "abc".toByteArray()

    private fun manifest(vararg keys: String, data: ByteArray = payload): ByteArray {
        val hash = MessageDigest.getInstance("SHA-256").digest(data)
            .joinToString("") { "%02x".format(it) }
        val fields = keys.joinToString(",") {
            """"$it":{"file":"$it.onnx","size":${data.size},"sha256":"$hash"}"""
        }
        return """{"version":1,"files":{$fields}}""".toByteArray()
    }

    private fun offline(assets: Map<String, ByteArray>) = ModelStore(
        folder.root,
        openAsset = { assets[it]?.inputStream() },
        remote = { name, _, _ -> error("Неожиданный сетевой запрос $name") },
    )

    @Test
    fun cleanInstallUsesOnlySelectedBundledModels() = runBlocking {
        val store = offline(
            mapOf(
                "offline/manifest.json" to manifest("zh-ru", "zh-en", "en-ru", "other"),
                "offline/zh-en.onnx" to payload,
                "offline/en-ru.onnx" to payload,
                "offline/other.onnx" to payload,
            ),
        )
        val (choice, entries) = store.resolveFirstAvailable(
            listOf(listOf("zh-ru"), listOf("zh-en", "en-ru"))
        )
        assertEquals(1, choice)
        store.ensure(entries)
        assertEquals(setOf("zh-en.onnx", "en-ru.onnx"), folder.root.list()!!.toSet())
        entries.forEach { assertEquals("abc", File(store.localPath(it)).readText()) }
        store.ensure(entries) { _, _ -> error("Повторная распаковка") }
    }

    @Test
    fun embeddedManifestOverridesOutdatedCacheAndRepairsCorruption() = runBlocking {
        File(folder.root, "manifest.json").writeBytes(manifest("en", data = "old".toByteArray()))
        val target = File(folder.root, "en.onnx").apply { writeText("old") }
        val store = offline(
            mapOf("offline/manifest.json" to manifest("en"), "offline/en.onnx" to payload)
        )
        store.ensure(store.resolve(listOf("en")))
        assertEquals("abc", target.readText())
        target.writeText("bad")
        store.ensure(store.resolve(listOf("en")))
        assertEquals("abc", target.readText())
    }

    @Test
    fun brokenBundledFileDoesNotReplaceOldFileOrInvokeNetwork() = runBlocking {
        val target = File(folder.root, "en.onnx").apply { writeText("old") }
        for (invalid in listOf("bad", "ab")) {
            val store = offline(
                mapOf(
                    "offline/manifest.json" to manifest("en"),
                    "offline/en.onnx" to invalid.toByteArray(),
                )
            )
            val error = runCatching { store.ensure(store.resolve(listOf("en"))) }.exceptionOrNull()
            assertTrue(error?.message.orEmpty().contains("повреждён"))
            assertEquals("old", target.readText())
            assertFalse(folder.root.list()!!.any { it.endsWith(".part") })
        }
    }

    @Test
    fun cancelledCopyDiscardsTemporaryFile() = runBlocking {
        val bytes = ByteArray(256 * 1024) { 1 }
        val store = offline(
            mapOf(
                "offline/manifest.json" to manifest("big", data = bytes),
                "offline/big.onnx" to bytes,
            )
        )
        val job = launch {
            store.ensure(store.resolve(listOf("big"))) { _, percent ->
                if (percent in 1..99) cancel(CancellationException("Остановка"))
            }
        }
        job.join()
        assertTrue(job.isCancelled)
        assertTrue(folder.root.list()!!.isEmpty())
    }

    @Test
    fun partialBundleOnlyDownloadsMissingFile() = runBlocking {
        val assets = mapOf(
            "offline/manifest.json" to manifest("offline", "remote"),
            "offline/offline.onnx" to payload,
        )
        val requested = mutableListOf<String>()
        val store = ModelStore(
            folder.root,
            openAsset = { assets[it]?.inputStream() },
            remote = { name, file, _ ->
                requested.add(name)
                file.writeBytes(payload)
            },
        )
        store.ensure(store.resolve(listOf("offline", "remote")))
        assertEquals(listOf("remote.onnx"), requested)
    }

    @Test
    fun smallApkWorksWithoutBundledManifest() = runBlocking {
        val requested = mutableListOf<String>()
        val store = ModelStore(
            folder.root,
            remote = { name, file, _ ->
                requested.add(name)
                file.writeBytes(if (name == "manifest.json") manifest("en") else payload)
            },
        )
        store.ensure(store.resolve(listOf("en")))
        assertEquals(listOf("manifest.json", "en.onnx"), requested)
    }
}

package ru.translate.overlay.models

import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ExternalImportStoreTest {
    @get:Rule val folder = TemporaryFolder()

    private val payload = "abc".toByteArray()
    private var selected: ExternalSource? = null

    private fun manifest(bytes: ByteArray): ByteArray {
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }
        val fields = listOf("first", "second", "third").joinToString(",") {
            """"$it":{"file":"$it.onnx","size":${bytes.size},"sha256":"$hash"}"""
        }
        return """{"files":{$fields}}""".toByteArray()
    }

    private fun store(bytes: ByteArray = payload) = ModelStore(
        folder.root,
        openAsset = { if (it == "offline/manifest.json") manifest(bytes).inputStream() else null },
        remote = { name, _, _ -> throw AssertionError("Сетевой запрос $name") },
        external = { selected },
    )

    @Test
    fun onePassOnlyMissingFilesInAnyOrderAndNoStreamClose() = runBlocking {
        val store = store()
        val progress = mutableListOf<Int>()
        var passes = 0
        File(folder.root, "first.onnx").writeBytes(payload)
        File(folder.root, "manifest.json").writeBytes(manifest("old".toByteArray()))
        selected = ExternalSource { entries, consume ->
            passes++
            assertEquals(listOf("second", "third"), entries.map { it.key })
            for (entry in entries.reversed()) {
                var closed = false
                val stream = object : ByteArrayInputStream(payload) {
                    override fun close() { closed = true }
                }
                stream.use {
                    consume(entry, it)
                    assertFalse(closed)
                }
                assertTrue(closed)
            }
        }
        val keys = listOf("first", "second", "third")
        store.ensure(store.resolve(keys)) { _, percent -> progress.add(percent) }
        assertEquals(1, passes)
        assertTrue(progress.zipWithNext().all { (a, b) -> b >= a })
        assertEquals(100, progress.last())
        for (key in keys) assertEquals("abc", File(folder.root, "$key.onnx").readText())

        // Сменили источник в уже открытом экране, затем отвязали его совсем.
        selected = ExternalSource { _, _ -> throw AssertionError("Лишний импорт") }
        store.ensure(store.resolve(keys))
        selected = null
        store.ensure(store.resolve(keys))
    }

    @Test
    fun noManifestRefreshEvenOnUnknownKeyOrSourceFailure() = runBlocking {
        val store = store()
        selected = ExternalSource { _, _ -> throw IOException("Нет доступа к папке") }
        val unknown = runCatching { store.resolve(listOf("missing")) }.exceptionOrNull()
        assertTrue(unknown is ExternalModelException)
        val failed = runCatching { store.ensure(store.resolve(listOf("first"))) }.exceptionOrNull()
        assertTrue(failed is ExternalModelException)
        assertTrue(failed?.message.orEmpty().contains("Нет доступа"))
    }

    @Test
    fun partialFolderReportsFileAndRetryOnlyRequestsThatFile() = runBlocking {
        val store = store()
        val keys = listOf("first", "second")
        selected = ExternalSource { entries, consume ->
            payload.inputStream().use { consume(entries.first(), it) }
        }
        val error = runCatching { store.ensure(store.resolve(keys)) }.exceptionOrNull()
        assertTrue(error is ExternalModelException)
        assertTrue(error?.message.orEmpty().contains("second.onnx"))
        selected = ExternalSource { entries, consume ->
            assertEquals("second", entries.single().key)
            payload.inputStream().use { consume(entries.single(), it) }
        }
        store.ensure(store.resolve(keys))
    }

    @Test
    fun corruptedTruncatedAndOversizedDataPreservePreviousFile() = runBlocking {
        val store = store()
        val target = File(folder.root, "first.onnx").apply { writeText("old") }
        for (bytes in listOf("bad".toByteArray(), byteArrayOf(1), ByteArray(150_000))) {
            val stream = bytes.inputStream()
            selected = ExternalSource { entries, consume ->
                stream.use { consume(entries.single(), it) }
            }
            val error = runCatching { store.ensure(store.resolve(listOf("first"))) }.exceptionOrNull()
            assertTrue(error is ExternalModelException)
            if (bytes.size > 3) assertEquals(4, bytes.size - stream.available())
            assertEquals("old", target.readText())
            assertFalse(folder.root.list()!!.any { it.endsWith(".part") })
        }
    }

    @Test
    fun cancellationIsNotConvertedToImportError() = runBlocking {
        val big = ByteArray(256 * 1024) { 1 }
        val store = store(big)
        selected = ExternalSource { entries, consume ->
            big.inputStream().use { consume(entries.single(), it) }
        }
        val job = launch {
            store.ensure(store.resolve(listOf("first"))) { _, percent ->
                if (percent in 1..99) cancel("Остановить импорт")
            }
        }
        job.join()
        assertTrue(job.isCancelled)
        assertTrue(folder.root.list()!!.isEmpty())
    }
}

package ru.translate.overlay.mt

import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import ru.translate.overlay.models.ModelStore

class TranslationModelStoreTest {
    @get:Rule val folder = TemporaryFolder()

    private fun entry(key: String) = ModelStore.Entry(
        key, "$key.onnx", 3,
        "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
    )

    @Test
    fun chineseTranslationChoosesInstalledPairWithoutDirectModel() {
        val store = ModelStore(folder.root)
        val choices = listOf(listOf("zh-ru"), listOf("zh-en", "en-ru"))
        val local = choices.last().associateWith { key ->
            entry(key).also { File(store.localPath(it)).writeText("abc") }
        }
        assertEquals(1, store.choose(choices, local)?.first)
        val all = local + ("zh-ru" to entry("zh-ru"))
        assertEquals(1, store.choose(choices, all)?.first)
        runBlocking { store.ensure(local.values.toList()) { _, _ -> error("Повторная загрузка") } }
    }

    @Test
    fun sameSizeCorruptionTriggersRepairWithoutDeletingOriginal() {
        val store = ModelStore(folder.root)
        val entry = entry("en-ru")
        val file = File(store.localPath(entry))
        file.writeText("bad")
        val stopped = runCatching {
            runBlocking { store.ensure(listOf(entry)) { _, _ -> error("Загрузка запрошена") } }
        }
        assertEquals("Загрузка запрошена", stopped.exceptionOrNull()?.message)
        assertEquals("bad", file.readText())
    }

    @Test
    fun voiceDataUsesConsistentDirectoryAndRefreshesChangedArchive() {
        val store = ModelStore(folder.root)
        val item = entry("voice")
        fun unpack(text: String): File {
            ZipOutputStream(File(store.localPath(item)).outputStream()).use {
                it.putNextEntry(ZipEntry("folder/test.txt"))
                it.write(text.toByteArray())
                it.closeEntry()
            }
            return File(runBlocking { store.unpackZip(item, "data") }, "test.txt")
        }
        val file = unpack("first")
        assertTrue(file.isFile)
        val reuse = runBlocking { store.unpackZip(item, "data") }
        assertEquals(file.parent, reuse)
        assertEquals("second", unpack("second").readText())
    }
}

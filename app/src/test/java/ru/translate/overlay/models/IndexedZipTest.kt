package ru.translate.overlay.models

import java.io.File
import java.util.zip.*
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder
import kotlinx.coroutines.runBlocking

class IndexedZipTest {
    @get:Rule val folder = TemporaryFolder()
    private val item = ModelStore.Entry("a", "a.onnx",3,
        "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad")
    private fun pack() = folder.newFile().also { file ->
        ZipOutputStream(file.outputStream()).use {
            it.putNextEntry(ZipEntry("ignore"))
            it.write(ByteArray(102400))
            it.closeEntry()
            it.putNextEntry(ZipEntry("TranslatorModels/a.onnx"))
            it.write("abc".toByteArray())
            it.closeEntry()
        }
    }
    @Test fun indexedAndStreamIdentifySamePayload() = runBlocking {
        val archive = pack()
        val content = mutableListOf<String>()
        ZipFile(archive).use {
            ModelArchive.readIndexed(it, listOf(item)) { _, data -> content.add(data.readBytes().decodeToString()) }
        }
        archive.inputStream().use {
            ModelArchive.read(it, listOf(item)) { _, data -> content.add(data.readBytes().decodeToString()) }
        }
        assertEquals(listOf("abc","abc"), content)
    }
    @Test fun wrongSizeIsRejectedBeforeUse() {
        val error = runCatching {
            runBlocking {
                ZipFile(pack()).use {
                    ModelArchive.readIndexed(it,listOf(item.copy(size=4))) { _, _ -> fail() }
                }
            }
        }.exceptionOrNull()
        assertTrue(error is ExternalModelException)
    }
    @Test fun newSessionRechecksSameSizeAndDate() = runBlocking {
        val store = ModelStore(folder.root).forSession()
        val file = File(store.localPath(item))
        file.writeText("abc")
        val date=file.lastModified()
        assertTrue(store.verified(item))
        file.writeText("def")
        file.setLastModified(date)
        assertFalse(store.forSession().verified(item))
    }
}

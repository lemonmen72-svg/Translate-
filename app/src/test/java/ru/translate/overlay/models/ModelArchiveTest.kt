package ru.translate.overlay.models

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ModelArchiveTest {
    private fun archive(vararg records: Pair<String, String>): InputStream {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { zip ->
            for ((name, value) in records) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(value.toByteArray())
                zip.closeEntry()
            }
        }
        return bytes.toByteArray().inputStream()
    }

    private val a = ModelStore.Entry("a", "a.onnx", 3, "unused")
    private val b = ModelStore.Entry("b", "b.txt", 3, "unused")

    @Test fun onlyRequestedFilesReadFromOneStream() = runBlocking {
        val source = archive(
            "TranslatorModels/" to "", "TranslatorModels/manifest.json" to "ignored",
            "../a.onnx" to "bad", "TranslatorModels/b.txt" to "two", "other" to "skip", "a.onnx" to "one",
        )
        val files = mutableMapOf<String, String>()
        ModelArchive.read(source, listOf(a, b)) { file, input ->
            files[file.file] = String(input.readBytes())
        }
        assertEquals(mapOf("a.onnx" to "one", "b.txt" to "two"), files)
    }

    @Test fun missingModelReportsName() {
        val error = runCatching {
            runBlocking {
                ModelArchive.read(archive("a.onnx" to "one"), listOf(a, b)) { _, stream -> stream.readBytes() }
            }
        }.exceptionOrNull()
        assertTrue(error is ExternalModelException && error.message!!.contains("b.txt"))
    }

    @Test fun invalidContainerGivesHelpfulMessage() {
        val error = runCatching {
            runBlocking {
                ModelArchive.read("not a zip".byteInputStream(), listOf(a)) { _, _ -> fail() }
            }
        }.exceptionOrNull()
        assertTrue(error is ExternalModelException && error.message!!.contains("ZIP"))
    }
}

package ru.translate.overlay.mt

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import ru.translate.overlay.models.ModelKeys
import ru.translate.overlay.models.ModelStore
import java.io.File
import java.nio.FloatBuffer
import java.security.MessageDigest

class FastDecoderTest {
    @get:Rule val folder = TemporaryFolder()

    private fun sha(s: String) = MessageDigest.getInstance("SHA-256")
        .digest(s.toByteArray()).joinToString("") { "%02x".format(it) }

    @Test fun patchIsPinnedAndCacheIsRepaired() = runBlocking {
        val root = folder.root
        val source = File(root, "regular.onnx").apply { writeText("abcd") }
        val descriptor = JSONObject().put("version", 1).put("size", 4)
            .put("source", sha("abcd")).put("result", sha("aZcd"))
            .put("steps", org.json.JSONArray("""[[1,1,"Wg=="],[2,0,""]]"""))
        val store = ModelStore(root, openAsset = {
            if (it == "fastmt/en-ru.json") descriptor.toString().byteInputStream() else null
        })
        val entry = ModelStore.Entry(ModelKeys.mtDecoder("en-ru"), source.name, 4L, sha("abcd"))
        assertEquals(1, OpusMtTranslator.prepareFast(store, listOf(entry, entry)))
        val file = checkNotNull(FastDecoder.prepare(store, entry))
        assertEquals("aZcd", file.readText())
        file.writeText("a!cd")
        assertEquals("aZcd", FastDecoder.prepare(store, entry)?.readText())
        assertNull(FastDecoder.prepare(store, entry.copy(sha256 = sha("aZcd"))))
        assertNull(FastDecoder.prepare(store, entry.copy(key = ModelKeys.mtDecoder("zh-ru"))))
        descriptor.put("result", sha("oops"))
        assertNull(FastDecoder.prepare(store, entry))
        assertEquals("aZcd", file.readText())
        assertEquals(1, store.fastDir.listFiles()!!.size)
        assertEquals("abcd", source.readText())
        source.writeText("bad!")
        assertNull(FastDecoder.prepare(store, entry))
    }

    @Test fun fullAndLastPositionSelectTheSameTokens() {
        val full = Seq2SeqOnnx.outputStride(longArrayOf(2L, 2L, 5L), 2, 2)
        val fast = Seq2SeqOnnx.outputStride(longArrayOf(2L, 1L, 5L), 2, 2)
        assertEquals(10, full)
        assertEquals(5, fast)
        assertThrows(IllegalArgumentException::class.java) {
            Seq2SeqOnnx.outputStride(longArrayOf(2L, 3L, 5L), 2, 2)
        }
        fun search(stride: Int): List<Pair<List<Int>, Double>> {
            val engine = BeamSearch(1, 1, 0, 2)
            engine.advance(FloatBuffer.wrap(floatArrayOf(-10f, 4f, 3f, 2f, 1f)), 5, 5)
            val rows = FloatArray(2 * stride) { 100f }
            floatArrayOf(-1f, 20f, 2f, 3f, 1f).copyInto(rows, stride - 5)
            floatArrayOf(-2f, 3f, 3f, 1f, 3f).copyInto(rows, stride * 2 - 5)
            engine.advance(FloatBuffer.wrap(rows), 5, stride)
            assertTrue(engine.truncated)
            return engine.live.map { it.tokens to it.logProb }
        }
        assertEquals(search(full), search(fast))
    }
}

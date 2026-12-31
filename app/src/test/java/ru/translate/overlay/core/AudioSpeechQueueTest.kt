package ru.translate.overlay.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.Before
import org.junit.After
import java.util.concurrent.atomic.AtomicLong
import ru.translate.overlay.tts.Speaker

class AudioSpeechQueueTest {
    private val now = AtomicLong(0)
    private fun phrase(text: String) = Phrase(SessionState.nextPhraseId(), now.get(), text, text, Timings())
    private fun SpeechQueue.enqueue(text: String) = enqueue(phrase(text))

    @Before fun init() = SessionState.reset()
    @After fun clean() {
        SessionState.reset()
        SessionState.clearHistory()
    }

    private class Voice : Speaker {
        override val name = "Проверка"
        override val isSpeaking = false
        val heard = Channel<Pair<String, Float>>(Channel.UNLIMITED)
        val proceed = Channel<Unit>(Channel.UNLIMITED)
        val stopped = CompletableDeferred<Unit>()
        override suspend fun speakAndWait(text: String, speed: Float) {
            heard.send(text to speed)
            // Имитация синхронного синтеза, который нельзя прервать отменой.
            withContext(NonCancellable) { proceed.receiveCatching() }
        }
        override fun stop() { stopped.complete(Unit) }
        override fun release() = Unit
    }

    @Test
    fun overflowOnlyCountsPhrasesThatWillPlay() = runBlocking {
        val voice = Voice()
        val queue = SpeechQueue(voice, 1f, 4, now::get)
        queue.start(this)
        try {
            withTimeout(5_000) {
                queue.enqueue("начало")
                assertEquals("начало", voice.heard.receive().first)
                for (i in 1..10) queue.enqueue(i.toString())
                assertEquals(4, SessionState.speechLag.value)
                assertEquals(6, SessionState.losses.value.speechOverflow)
                for (i in 7..10) {
                    voice.proceed.send(Unit)
                    val (text, speed) = voice.heard.receive()
                    assertEquals(i.toString(), text)
                    assertEquals(10 - i, SessionState.speechLag.value)
                    if (i == 10) assertEquals(1f, speed, 0.001f)
                }
            }
        } finally {
            voice.proceed.close()
            queue.stopAndJoin()
        }
    }

    @Test
    fun muteAndResumeSkipsOldPhrases() = runBlocking {
        val voice = Voice()
        val queue = SpeechQueue(voice, 1f, 2, now::get)
        queue.start(this)
        try {
            withTimeout(5_000) {
                queue.enqueue("первая")
                voice.heard.receive()
                queue.enqueue("старая")
                queue.setEnabled(false)
                queue.enqueue("без звука")
                assertEquals(0, SessionState.speechLag.value)
                queue.setEnabled(true)
                queue.enqueue("новая")
                voice.proceed.send(Unit)
                assertEquals("новая", voice.heard.receive().first)
            }
        } finally {
            voice.proceed.close()
            queue.stopAndJoin()
        }
    }

    @Test
    fun ignoresUncertainExpiredAndRepeatedIdsAndReadsCorrection() = runBlocking {
        val voice = Voice()
        val queue = SpeechQueue(voice, 1f, 4, now::get)
        queue.start(this)
        try {
            withTimeout(5_000) {
                val first = phrase("первая")
                queue.enqueue(first)
                assertEquals("первая", voice.heard.receive().first)
                queue.enqueue(first)
                queue.enqueue(phrase("сомнение").copy(uncertain = true))
                queue.enqueue(phrase("выключено").copy(speakable = false))
                queue.enqueue(phrase("опоздает"))
                now.set(1_000)
                val part = phrase("до правки")
                SessionState.publish(part)
                queue.enqueue(part)
                SessionState.publish(part.copy(translatedText = "после правки"))
                queue.enqueue(part)
                now.set(4_500)
                assertEquals(2, SessionState.speechLag.value)
                voice.proceed.send(Unit)
                assertEquals("после правки", voice.heard.receive().first)
                assertEquals(1, SessionState.losses.value.speechLate)
                queue.enqueue(phrase("уже старая").copy(endedAtMs = 0L))
                assertEquals(2, SessionState.losses.value.speechLate)
                assertEquals(0, SessionState.speechLag.value)
            }
        } finally {
            voice.proceed.close()
            queue.stopAndJoin()
        }
        assertEquals(0, SessionState.losses.value.speechErrors)
    }

    @Test
    fun shutdownWaitsForSynthesis() = runBlocking {
        val voice = Voice()
        val queue = SpeechQueue(voice, 1f, 1, now::get)
        queue.start(this)
        try {
            withTimeout(5_000) {
                queue.enqueue("синтез")
                voice.heard.receive()
                val closing = async { queue.stopAndJoin() }
                voice.stopped.await()
                assertFalse(closing.isCompleted)
                voice.proceed.send(Unit)
                closing.await()
            }
        } finally {
            voice.proceed.close()
            queue.stopAndJoin()
        }
    }
}

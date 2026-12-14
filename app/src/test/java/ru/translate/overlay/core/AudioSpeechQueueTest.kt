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
import ru.translate.overlay.tts.Speaker

class AudioSpeechQueueTest {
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
        val queue = SpeechQueue(voice, 1f, 4)
        queue.start(this)
        try {
            withTimeout(5_000) {
                queue.enqueue("начало")
                assertEquals("начало", voice.heard.receive().first)
                for (i in 1..10) queue.enqueue(i.toString())
                assertEquals(4, SessionState.speechLag.value)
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
        val queue = SpeechQueue(voice, 1f, 2)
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
    fun shutdownWaitsForSynthesis() = runBlocking {
        val voice = Voice()
        val queue = SpeechQueue(voice, 1f, 1)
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

package ru.translate.overlay.core

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ru.translate.overlay.tts.Speaker

/**
 * Озвучка по одной фразе. Канал только будит читателя. Сама очередь и её
 * размер меняются под одним замком, в том числе при вытеснении старых фраз.
 */
class SpeechQueue(
    private val speaker: Speaker,
    private val baseSpeed: Float,
    maxPending: Int,
) {
    private val capacity = maxPending.coerceAtLeast(1)
    private val queue = ArrayDeque<String>()
    private val signal = Channel<Unit>(Channel.CONFLATED)
    private var worker: Job? = null
    private var current: Job? = null
    private var enabled = true
    private var closed = false

    @Synchronized
    fun start(scope: CoroutineScope) {
        if (worker != null || closed) return
        worker = scope.launch(Dispatchers.IO) {
            for (event in signal) {
                while (true) {
                    val phrase = next(this) ?: break
                    phrase.join()
                }
            }
        }
    }

    /** Запуск после выхода из замка. Отмена между next и join отменяет и фразу. */
    @Synchronized
    private fun next(scope: CoroutineScope): Job? {
        current = null
        if (!enabled || closed || queue.isEmpty()) return null
        val text = queue.removeFirst()
        val waiting = queue.size
        SessionState.setSpeechLag(waiting)
        val speed = if (waiting <= 1) baseSpeed
            else (baseSpeed * (1f + (waiting - 1) * 0.12f)).coerceAtMost(1.6f)
        return scope.launch(start = CoroutineStart.LAZY) {
            try {
                speaker.speakAndWait(text, speed)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("SpeechQueue", "Фраза не озвучилась", e)
            }
        }.also { current = it }
    }

    @Synchronized
    fun enqueue(text: String) {
        if (!enabled || closed || text.isBlank()) return
        if (queue.size == capacity) queue.removeFirst()
        queue.addLast(text)
        SessionState.setSpeechLag(queue.size)
        signal.trySend(Unit)
    }

    @Synchronized
    fun setEnabled(enabled: Boolean) {
        if (closed || this.enabled == enabled) return
        this.enabled = enabled
        if (!enabled) {
            queue.clear()
            SessionState.setSpeechLag(0)
            current?.cancel()
            speaker.stop()
        }
    }

    @Synchronized
    fun stop() {
        if (closed) return
        setEnabled(false)
        closed = true
        signal.close()
        worker?.cancel()
    }

    /** Отмена не прерывает синхронный вызов Piper. До join освобождать голос нельзя. */
    suspend fun stopAndJoin() {
        stop()
        withContext(NonCancellable) { worker?.join() }
    }
}

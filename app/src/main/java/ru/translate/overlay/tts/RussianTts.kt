package ru.translate.overlay.tts

import android.content.Context
import android.media.AudioAttributes
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/** Системный голос Android. Неисправный движок не должен блокировать субтитры. */
class RussianTts(context: Context) {
    private val appContext = context.applicationContext
    val speaking = AtomicBoolean(false)
    private var engine: TextToSpeech? = null
    private var counter = 0L
    private val waiting = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()

    suspend fun init(): Boolean {
        var ready = false
        try {
            // Колбэк может прийти ещё до возврата из конструктора.
            val result = CompletableDeferred<Int>()
            val tts = TextToSpeech(appContext) { status -> result.complete(status) }
            engine = tts
            if (withTimeoutOrNull(8_000L) { result.await() } != TextToSpeech.SUCCESS) {
                Log.w(TAG, "Системный голос не запустился")
                return false
            }
            if (tts.setLanguage(Locale.forLanguageTag("ru-RU")) < TextToSpeech.LANG_AVAILABLE) {
                Log.w(TAG, "Русский голос недоступен в системном TTS")
                return false
            }
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANT)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            if (tts.setAudioAttributes(attrs) != TextToSpeech.SUCCESS ||
                tts.setOnUtteranceProgressListener(listener) != TextToSpeech.SUCCESS
            ) {
                Log.w(TAG, "Не удалось настроить системную озвучку")
                return false
            }
            ready = true
            return true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Инициализация системного голоса не удалась", e)
            return false
        } finally {
            if (!ready) release()
        }
    }

    private val listener = object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String?) = Unit
        override fun onDone(utteranceId: String?) = finish(utteranceId, true)

        @Deprecated("Требуется базовым классом")
        override fun onError(utteranceId: String?) = finish(utteranceId, false)
        override fun onError(utteranceId: String?, errorCode: Int) = finish(utteranceId, false)
        override fun onStop(utteranceId: String?, interrupted: Boolean) = finish(utteranceId, false)
    }

    private fun finish(id: String?, success: Boolean) {
        if (id != null) waiting.remove(id)?.complete(success)
    }

    suspend fun speakAndWait(text: String, speed: Float) {
        val tts = engine ?: return
        if (text.isBlank()) return
        val id = "u${++counter}"
        val completion = CompletableDeferred<Boolean>()
        val ctx = currentCoroutineContext()
        try {
            tts.setSpeechRate(speed.coerceIn(0.5f, 2.0f))
            synchronized(this) {
                ctx.ensureActive()
                waiting[id] = completion
                speaking.set(true)
                check(tts.speak(text, TextToSpeech.QUEUE_ADD, null, id) == TextToSpeech.SUCCESS) {
                    "Системный голос отклонил фразу"
                }
            }
            val done = withTimeoutOrNull(60_000L) { completion.await() }
            if (done == null) {
                stop()
                Log.w(TAG, "Системный голос не сообщил о завершении фразы")
            } else if (!done) {
                Log.w(TAG, "Системная озвучка прервана")
            }
        } finally {
            waiting.remove(id)
            speaking.set(false)
        }
    }

    @Synchronized
    fun stop() {
        runCatching { engine?.stop() }
        speaking.set(false)
        waiting.keys.toList().forEach { finish(it, false) }
    }

    fun release() {
        stop()
        runCatching { engine?.shutdown() }
        engine = null
    }

    private companion object {
        const val TAG = "RussianTts"
    }
}

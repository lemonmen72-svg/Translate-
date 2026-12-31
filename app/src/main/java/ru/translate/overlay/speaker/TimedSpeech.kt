package ru.translate.overlay.speaker

/**
 * TinyASR иногда подтверждает фразу, когда следующий человек уже начал говорить.
 * Храним скользящее окно звука и отдаём распознавателю голоса только интервал
 * подтверждённых слов. Время и смещения считаются по поданным в TinyASR сэмплам.
 */
internal class TimedSpeech(private val rate: Int = 16_000, seconds: Int = 12) {
    private val ring = FloatArray(seconds * rate)
    private var end = 0L

    fun append(frame: FloatArray) {
        val offset = (frame.size - ring.size).coerceAtLeast(0)
        val pos = ((end + offset) % ring.size).toInt()
        val first = minOf(frame.size - offset, ring.size - pos)
        frame.copyInto(ring, pos, offset, offset + first)
        if (offset + first < frame.size) frame.copyInto(ring, 0, offset + first)
        end += frame.size
    }

    fun segment(startMs: Long, endMs: Long): FloatArray? {
        val from = maxOf(0L, end - ring.size, startMs * rate / 1_000)
        val until = minOf(end, endMs * rate / 1_000)
        if (from >= until) return null
        val out = FloatArray((until - from).toInt())
        val pos = (from % ring.size).toInt()
        val first = minOf(out.size, ring.size - pos)
        ring.copyInto(out, 0, pos, pos + first)
        if (first < out.size) ring.copyInto(out, first, 0, out.size - first)
        return out
    }
}

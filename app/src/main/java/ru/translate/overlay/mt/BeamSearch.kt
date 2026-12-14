package ru.translate.overlay.mt

import java.nio.FloatBuffer
import kotlin.math.exp
import kotlin.math.ln

/** Поиск с ограниченным числом гипотез. Один экземпляр на предложение. */
internal class BeamSearch(
    startId: Int,
    private val padId: Int,
    private val eosId: Int,
    private val beams: Int,
) {
    class Hypothesis(val tokens: List<Int>, val logProb: Double) {
        fun score(): Double = logProb / tokens.size
    }

    var live = listOf(Hypothesis(listOf(startId), 0.0))
        private set
    private val done = ArrayList<Hypothesis>(beams)

    /** На входе логиты последнего шага каждого луча, с шагом строки [stride]. */
    fun advance(buffer: FloatBuffer, vocab: Int, stride: Int) {
        val candidates = ArrayList<Triple<Int, Int, Double>>(live.size * beams)
        for ((b, hypothesis) in live.withIndex()) {
            val offset = (b + 1) * stride - vocab
            for ((tokenId, lp) in topKLogProbs(buffer, offset, vocab, beams)) {
                candidates.add(Triple(b, tokenId, hypothesis.logProb + lp))
            }
        }
        candidates.sortByDescending { it.third }
        val next = ArrayList<Hypothesis>(beams)
        for ((beamIndex, tokenId, logProb) in candidates) {
            if (next.size >= beams) break
            val h = Hypothesis(live[beamIndex].tokens + tokenId, logProb)
            if (tokenId == eosId) done.add(h) else next.add(h)
        }

        // При досрочной остановке выбирать можно только завершённый перевод.
        // В частности, префиксы с прошлого шага больше не участвуют в сравнении.
        live = if (done.size >= beams &&
            (next.isEmpty() || next.maxOf { it.score() } <= done.maxOf { it.score() })
        ) emptyList() else next
    }

    /** Незаконченные гипотезы остаются только при достижении лимита шагов. */
    fun bestTokens(): List<Int> = (done + live)
        .maxByOrNull { it.score() }?.tokens.orEmpty().drop(1)
        .filter { it != eosId && it != padId }

    /**
     * Логарифмы вероятностей для лучших [k] токенов. Считаем log-softmax, а не
     * берём сырые логиты: складывать между шагами можно только сравнимые
     * величины, иначе beam search сравнивает несравнимое.
     */
    private fun topKLogProbs(
        buffer: FloatBuffer,
        offset: Int,
        vocab: Int,
        k: Int,
    ): List<Pair<Int, Double>> {
        var max = Float.NEGATIVE_INFINITY
        for (i in 0 until vocab) {
            val value = buffer.get(offset + i)
            if (value > max) max = value
        }
        var sum = 0.0
        for (i in 0 until vocab) {
            sum += exp((buffer.get(offset + i) - max).toDouble())
        }
        val logSum = ln(sum) + max

        // Частичный отбор k лучших: полная сортировка словаря на 60 тысяч токенов
        // на каждом шаге каждого лука обошлась бы дороже самого инференса.
        val bestIds = IntArray(k) { -1 }
        val bestValues = DoubleArray(k) { Double.NEGATIVE_INFINITY }
        for (i in 0 until vocab) {
            // PAD не должен вытеснять допустимый токен даже при ширине поиска 1.
            if (i == padId) continue
            val value = buffer.get(offset + i).toDouble()
            if (value <= bestValues[k - 1]) continue
            var pos = k - 1
            while (pos > 0 && bestValues[pos - 1] < value) {
                bestValues[pos] = bestValues[pos - 1]
                bestIds[pos] = bestIds[pos - 1]
                pos--
            }
            bestValues[pos] = value
            bestIds[pos] = i
        }

        val out = ArrayList<Pair<Int, Double>>(k)
        for (i in 0 until k) {
            if (bestIds[i] < 0) continue
            out.add(bestIds[i] to (bestValues[i] - logSum))
        }
        return out
    }
}

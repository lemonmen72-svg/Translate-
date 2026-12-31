package ru.translate.overlay.mt

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.text.Normalizer

internal data class Decoded(val text: String, val truncated: Boolean = false)

/** Проверки смысла общие для Opus-MT и ML Kit. Контрольная строка всегда исходная. */
internal object TranslationQuality {
    private fun insensitive(pattern: String) = Regex(pattern, RegexOption.IGNORE_CASE)
    private val game = insensitive("""\b(?:dungeon|raid|guild|mana|healer|respawn|quest|loot|level up|boss fight|hit points)\b""")
    private val party = insensitive("""\bparty\b(?![-'’]|\s+(?:dress|invitation|hat|cake|music|leader election))""")
    private val partyEvent = insensitive("""\b(?:birthday|political|halloween|christmas|cocktail|dance|dinner|house|throw a|election)\b""")
    private val river = insensitive("""\bright bank of (?:the |a )?(?:river|stream)\b""")
    private val riverRu = insensitive("""(?<!\p{L})правильн(ом|ого|ому|ым|ый)(?=\s+берег(?:у|а|ом|е)?(?!\p{L}))""")
    private val nameContrast = insensitive("""\b(?:my name is|i am|i['’]m)\s+([a-z][a-z-]+),?\s+not\s+([a-z][a-z-]+)\b""")
    private val sameName = insensitive("""(?<!\p{L})([а-яё-]+),?\s+(?:а\s+)?не\s+\1(?!\p{L})""")
    private val negativeEn = insensitive("""\b(?:no|never|not|cannot|nothing|nobody|nowhere|without)\b|n['’]t\b""")
    private val negativeJa = Regex("""ないで|なかった|ません|ではない|じゃない|いけない|だめ|禁止""")
    private val negativeZh = Regex("""不是|不要|不能|没有|不许|禁止|别[开走去说动]""")
    private val negativeRu = insensitive("""(?<!\p{L})(?:не|нет|ни|никогда|никто|ничего|ничто|никого|нигде|никуда|нельзя|без|незачем|некуда|невозможно|запрещ\p{L}*|прекрати\p{L}*|перестань\p{L}*)(?!\p{L})""")
    private val words = Regex("""[\p{L}\d]+""")
    private val numbers = Regex("""\d+(?:[.,:]\d+)*""")
    private val clauses = Regex("""[、，；;]|(?<!\d),(?!\d)""")
    private val units = listOf(
        insensitive("""\d\s*(?:seconds?\b|sec\b|秒)""") to insensitive("""(?<!\p{L})секунд\p{L}*|\d\s*с(?!\p{L})"""),
        insensitive("""\d\s*(?:km\b|kilometers?\b|キロメートル|公里)""") to insensitive("""километр\p{L}*|км(?!\p{L})"""),
        Regex("""\d\s*%""") to insensitive("""%|процент\p{L}*"""),
        Regex("""\$\s*\d""") to insensitive("""\$|доллар\p{L}*|USD"""),
    )

    /** Ищем несколько повторов подряд, в том числе повторы группы слов через запятые. */
    private fun repeats(text: String): Boolean {
        val tokens = words.findAll(text.lowercase()).map { it.value }.toList()
        for (width in 1..minOf(10, tokens.size / 3)) {
            var count = 0
            for (i in width until tokens.size) {
                count = if (tokens[i] == tokens[i - width]) count + 1 else 0
                if (count >= 2 * width) return true
            }
        }
        return false
    }

    private fun sourceForModel(pair: String, input: String, glossary: Boolean): String {
        if (pair != "en-ru" || !glossary || !game.containsMatchIn(input) ||
            partyEvent.containsMatchIn(input)) return input
        return party.replace(input) { if (it.value[0].isUpperCase()) "Team" else "team" }
    }

    private fun prepareRussian(pair: String, source: String, output: String): String {
        if (pair != "en-ru") return output
        var result = output
        if (river.containsMatchIn(source)) {
            result = riverRu.replace(result) {
                (if (it.value[0].isUpperCase()) "Прав" else "прав") + it.groupValues[1]
            }
        }
        // Сохраняем исходное написание, если две разные фамилии/имени стали одинаковыми.
        val names = nameContrast.find(source)?.groupValues
        if (names != null && !names[1].equals(names[2], true)) {
            result = sameName.replace(result) { names[1] + ", а не " + names[2] }
        }
        return result
    }

    private const val REPEAT = "Повтор в переводе"
    private const val INCOMPLETE = "Незавершённый перевод"
    private const val NEGATION = "Проверьте отрицание"
    private const val NUMBERS = "Проверьте числа"
    private const val TIME = "Проверьте время"
    private const val UNITS = "Проверьте единицы"
    private const val NAME = "Проверьте имена"
    private data class Checked(val text: String, val issue: String? = null)

    private fun check(pair: String, input: String, decoded: Decoded): Checked {
        if (decoded.truncated || decoded.text.isBlank()) return Checked(input, INCOMPLETE)
        val output = prepareRussian(pair, input, decoded.text.trim())
        if (repeats(output) && !repeats(input)) return Checked(input, REPEAT)
        val negative = when (pair.substringBefore('-')) {
            "ja" -> negativeJa
            "zh" -> negativeZh
            else -> negativeEn
        }
        val targetNegative = if (pair.endsWith("-en")) negativeEn else negativeRu
        if (negative.containsMatchIn(input) && !targetNegative.containsMatchIn(output)) {
            // Отсутствие частицы бывает законным перефразированием. Для явного
            // запрета особенно опасна обратная команда, показываем исходник.
            val command = input.contains("ないで") || input.startsWith("别") ||
                input.startsWith("Don't ", true) || input.startsWith("Do not ", true)
            return Checked(if (command) input else output, NEGATION)
        }
        val normalized = Normalizer.normalize(input, Normalizer.Form.NFKC)
        val clock = when (pair) {
            "ja-ru" -> SpokenTime.japaneseTime(normalized)
            "en-ru" -> SpokenTime.englishTime(normalized)
            else -> null
        }
        val adjusted = clock?.fix(output) ?: output
        if (clock != null && !clock.confirmed(adjusted)) return Checked(output, TIME)
        val sourceNumbers = numbers.findAll(clock?.withoutTime ?: normalized)
        val remaining = numbers.findAll(adjusted).map { it.value.replace(',', '.') }.toMutableList()
        if (sourceNumbers.any { !remaining.remove(it.value.replace(',', '.')) }) {
            return Checked(adjusted, NUMBERS)
        }
        if (pair.endsWith("-ru") && units.any { (unit, translated) ->
                unit.containsMatchIn(normalized) && !translated.containsMatchIn(adjusted)
            }) return Checked(adjusted, UNITS)
        if (pair == "en-ru" && nameContrast.containsMatchIn(input) &&
            !adjusted.contains("не ", true)) return Checked(adjusted, NAME)
        return Checked(adjusted)
    }

    /** Не более одной повторной попытки. Разделяем только по явной границе
     * частей реплики и принимаем вариант после повторной проверки всего смысла. */
    private suspend fun checkedPart(
        pair: String, source: String, glossary: Boolean, decode: suspend (String) -> Decoded,
    ): Checked {
        suspend fun once(part: String): Decoded {
            currentCoroutineContext().ensureActive()
            if (pair == "en-ru") TextSplitter.shortAnswerRu(part)?.let { return Decoded(it) }
            if (pair == "ja-ru" && part.trimEnd('！', '!', '。', '.') == "待って") return Decoded("Подожди!")
            return decode(sourceForModel(pair, part, glossary))
        }
        val first = check(pair, source, once(source))
        if (first.issue == null) return first
        val parts = clauses.split(source).map { it.trim() }.filter { it.isNotBlank() }
        if (parts.size !in 2..3) return first
        val retry = ArrayList<String>(parts.size)
        for (piece in parts) {
            val next = check(pair, piece, once(piece))
            if (next.issue != null) return first
            retry.add(next.text)
        }
        if (pair == "ja-ru" && parts.first() == "待って" && retry[1].startsWith("Не ") &&
            retry[1].substringAfter(' ').substringBefore(' ').trimEnd('!', '.', '?').endsWith("те")) {
            retry[0] = "Подождите!"
        }
        val joined = retry.joinToString(" ")
        return check(pair, source, Decoded(joined)).takeIf { it.issue == null } ?: first
    }

    suspend fun translate(
        text: String, pairs: List<String>, glossary: Boolean,
        decode: suspend (Int, String) -> Decoded,
    ): MtResult {
        val started = System.nanoTime()
        val warnings = linkedSetOf<String>()
        val lines = TextSplitter.split(text).map { sentence ->
            var current = listOf(sentence)
            for ((index, pair) in pairs.withIndex()) {
                val parts = ArrayList<String>()
                for (input in current) {
                    val result = checkedPart(pair, input, glossary) { decode(index, it) }
                    result.issue?.let { warnings.add(it) }
                    if (result.issue != null && result.text == input && index < pairs.lastIndex) {
                        // Нельзя отправлять китайский исходник на вход английской модели.
                        return@map sentence
                    }
                    // На переходе zh→en→ru из одной реплики могут получиться две.
                    if (index < pairs.lastIndex) parts.addAll(TextSplitter.split(result.text))
                    else parts.add(result.text)
                }
                current = parts
            }
            current.joinToString(" ")
        }
        return MtResult(lines.joinToString(" "), (System.nanoTime() - started) / 1_000_000,
            warnings.joinToString(" · ").ifEmpty { null })
    }
}

/** Приводим только однозначную отметку 午前/午後 или AM/PM к 24 часам.
 * При нескольких отметках или несовпадении минут никаких догадок не делаем. */
private class SpokenTime(
    private val hour: Int, private val minute: Int, val withoutTime: String,
) {
    private fun value(match: MatchResult) = match.groupValues[1].toInt() to match.groupValues[2].toInt()
    fun confirmed(text: String) = russian.findAll(text).any { value(it) == (hour to minute) }

    fun fix(text: String): String {
        val match = russian.findAll(text).singleOrNull() ?: return text
        val (h, m) = value(match)
        if (m != minute || h !in 1..12 || h % 12 != hour % 12) return text
        return text.replaceRange(match.range, "$hour:" + minute.toString().padStart(2, '0'))
    }

    companion object {
        private val japanese = Regex("""(午前|午後)([0-9一二三四五六七八九十]+)時(?:(半)|([0-9一二三四五六七八九十]+)分)?""")
        private val english = Regex("""(?i)(?<![\d:])(\d{1,2}):(\d{2})\s*([ap])\.?m\b\.?""")
        private val russian = Regex("""(?<!\d)(\d{1,2}):(\d{2})(?!\d)""")

        private fun number(text: String): Int? {
            text.toIntOrNull()?.let { return it }
            val digits = "〇一二三四五六七八九"
            if (text.length == 1 && text[0] in digits) return digits.indexOf(text[0])
            val parts = text.split('十')
            if (parts.size != 2 || parts.any { it.length > 1 }) return null
            val tens = if (parts[0].isEmpty()) 1 else digits.indexOf(parts[0][0])
            val ones = if (parts[1].isEmpty()) 0 else digits.indexOf(parts[1][0])
            if (tens < 1 || ones < 0) return null
            return tens * 10 + ones
        }

        fun englishTime(text: String): SpokenTime? {
            val match = english.findAll(text).singleOrNull() ?: return null
            val (_, h, m, period) = match.groupValues
            val hour = h.toInt()
            val minute = m.toInt()
            if (hour !in 1..12 || minute !in 0..59) return null
            val offset = if (period.equals("p", true)) 12 else 0
            return SpokenTime(hour % 12 + offset, minute, text.removeRange(match.range))
        }

        fun japaneseTime(text: String): SpokenTime? {
            val match = japanese.findAll(text).singleOrNull() ?: return null
            val (_, period, h, half, m) = match.groupValues
            val hour = number(h) ?: return null
            val minute = if (half.isNotEmpty()) 30 else if (m.isEmpty()) 0 else number(m) ?: return null
            if (hour !in 1..12 || minute !in 0..59) return null
            return SpokenTime(hour % 12 + (if (period == "午後") 12 else 0), minute, text.removeRange(match.range))
        }
    }
}

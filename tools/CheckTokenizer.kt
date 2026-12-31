import org.json.JSONArray
import org.json.JSONObject
import ru.translate.overlay.mt.SentencePieceUnigram
import java.io.File

/**
 * Прогоняем именно токенизатор приложения. Компиляция и запуск описаны в check_tokenizer.py.
 * Веса ONNX и сеть не нужны.
 */
fun main(args: Array<String>) {
    require(args.size == 2) { "Укажите папку JSON моделей и файл tokenizer_golden.json" }
    val cases = JSONObject(File(args[1]).readText()).getJSONArray("cases")
    val rows = List(cases.length()) { cases.getJSONObject(it) }
    for ((pair, inputs) in rows.groupBy { it.getString("pair") }) {
        fun read(key: String) = File(args[0], "opus-mt-$pair-$key.json").readText()
        val pieces = read("source.spm")
        val tokenizer = SentencePieceUnigram.fromJson(pieces)
        val raw = JSONArray(pieces)
        val indices = (0 until raw.length()).associateBy { raw.getJSONArray(it).getString(0) }
        val vocab = JSONObject(read("vocab"))
        val meta = JSONObject(read("meta"))
        for (row in inputs) {
            val text = row.getString("text")
            val tokens = tokenizer.encode(text)
            val sp = tokens.map { indices[it] ?: indices.getValue("<unk>") }
            val ids = tokens.map { vocab.optInt(it, meta.getInt("unk_token_id")) } + meta.getInt("eos_token_id")
            fun expected(field: String): List<Int> {
                val list = row.getJSONArray(field)
                return List(list.length()) { list.getInt(it) }
            }
            check(sp == expected("sp_ids") && ids == expected("ids")) { "Kotlin, $pair: $text" }
        }
        println("Kotlin, $pair: совпали все " + inputs.size)
    }
}

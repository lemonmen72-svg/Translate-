#!/usr/bin/env python3
"""Автономная проверка ID токенизаторов, без загрузки моделей или сети.

В tokenizer_golden.json записаны исходные ID SentencePiece (sp_ids), а также
входные ID модели после замены словарём Marian и добавления EOS (ids).
Эталоны получены через sentencepiece 0.2.1 из Helsinki-NLP/opus-mt-{пара},
source.spm. SHA-256 трёх исходных файлов указаны в самом эталоне.

Из корня проекта, используя только JSON трёх пар:
  python tools/check_tokenizer.py ПАПКА_МОДЕЛЕЙ

Для проверки реализации приложения также нужен org.json:json:20240303.
Соберите проверочный JAR, указав свой путь к json.jar:
  kotlinc tools/CheckTokenizer.kt app/src/main/java/ru/translate/overlay/mt/SentencePieceUnigram.kt -cp json.jar -include-runtime -d check.jar
  python tools/check_tokenizer.py ПАПКА_МОДЕЛЕЙ --kotlin-jar check.jar --json-jar json.jar

Для дополнительной проверки оригинала установите sentencepiece и передайте
--originals ПАПКА с файлами en-ru.spm, ja-ru.spm и zh-en.spm.
"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import subprocess

from validate_mt import Unigram


def read(path):
    return json.loads(path.read_text(encoding="utf-8"))


def check(pair, args, data):
    def model(key):
        return read(args.models / f"opus-mt-{pair}-{key}.json")

    pieces, vocab, meta = model("source.spm"), model("vocab"), model("meta")
    tokenizer = Unigram(pieces)
    indices = {piece: idx for idx, (piece, _) in enumerate(pieces)}
    original = None
    if args.originals:
        import sentencepiece
        path = args.originals / f"{pair}.spm"
        if hashlib.sha256(path.read_bytes()).hexdigest() != data["source_sha256"][pair]:
            raise ValueError(f"{pair}: SHA-256 исходника отличается от эталона")
        original = sentencepiece.SentencePieceProcessor(model_file=str(path))
        if original.get_piece_size() != len(pieces) or any(
            original.id_to_piece(i) != p or original.get_score(i) != score
            for i, (p, score) in enumerate(pieces)
        ):
            raise ValueError(f"{pair}: фрагменты или их веса отличаются от оригинала")
    cases = [row for row in data["cases"] if row["pair"] == pair]
    if not cases:
        raise ValueError(f"{pair}: нет данных для проверки")
    for row in cases:
        text = row["text"]
        tokens = tokenizer.encode(text)
        sp_ids = [indices.get(p, indices["<unk>"]) for p in tokens]
        ids = [vocab.get(p, meta["unk_token_id"]) for p in tokens] + [meta["eos_token_id"]]
        if sp_ids != row["sp_ids"] or ids != row["ids"]:
            raise ValueError(f"Python, {pair}: {text!r}")
        if original and (original.encode_as_pieces(text) != tokens or original.encode_as_ids(text) != sp_ids):
            raise ValueError(f"SentencePiece, {pair}: {text!r}")
    print(f"Python, {pair}: совпали все {len(cases)}", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("models", type=Path)
    parser.add_argument("--originals", type=Path)
    parser.add_argument("--golden", type=Path, default=Path(__file__).with_name("tokenizer_golden.json"))
    parser.add_argument("--java", default="java")
    parser.add_argument("--kotlin-jar", type=Path)
    parser.add_argument("--json-jar", type=Path)
    args = parser.parse_args()
    if bool(args.kotlin_jar) != bool(args.json_jar):
        parser.error("Нужны оба параметра --kotlin-jar и --json-jar")
    data = read(args.golden)
    for pair in data["source_sha256"]:
        check(pair, args, data)
    if args.kotlin_jar:
        cp = os.pathsep.join(map(str, (args.kotlin_jar, args.json_jar)))
        subprocess.run([args.java, "-cp", cp, "CheckTokenizerKt", str(args.models), str(args.golden)], check=True)


if __name__ == "__main__":
    main()

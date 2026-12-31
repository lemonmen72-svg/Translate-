#!/usr/bin/env python3
"""Готовит маленькие поправки для опубликованных int8-декодеров Opus-MT.

Из корня проекта: python tools/fast_mt.py ../TranslatorModels --write
Проверка без перезаписи: python tools/fast_mt.py ../TranslatorModels --bench 3
Для пересборки нужен onnx==1.24.0, для замеров ещё onnxruntime и numpy.
"""
import argparse
import base64
import hashlib
import json
from pathlib import Path
import statistics
import time

ASSETS = Path(__file__).resolve().parents[1] / "app/src/main/assets/fastmt"


def optimized(data):
    import onnx
    from onnx import helper
    model = onnx.load_model_from_string(data)
    graph = model.graph
    index, = [i for i, node in enumerate(graph.node)
              if node.op_type == "MatMulInteger" and node.output[0].startswith("/lm_head/")]
    head = graph.node[index]
    original = head.input[0]
    # Диапазон динамического квантования должен по-прежнему считаться по всей истории.
    if not any(n.op_type == "DynamicQuantizeLinear" and n.output[0] == original for n in graph.node):
        raise ValueError("Неизвестный вход проекции словаря")
    graph.initializer.append(helper.make_tensor("last_position", onnx.TensorProto.INT64, [1], [-1]))
    head.input[0] = "last_quantized_token"
    graph.node.insert(index, helper.make_node(
        "Gather", [original, "last_position"], ["last_quantized_token"], axis=1))
    graph.output[0].type.tensor_type.shape.dim[1].dim_value = 1
    onnx.checker.check_model(model)
    return model.SerializeToString()


def digest(data):
    return hashlib.sha256(data).hexdigest()


def delta(source, target):
    """Потоковые команды: перенести N байт, пропустить M, дописать короткую вставку."""
    x = y = 0
    steps = []
    while y < len(target):
        match = 0
        high = min(len(source) - x, len(target) - y)
        while match < high:
            mid = (match + high + 1) // 2
            if source[x + match:x + mid] == target[y + match:y + mid]:
                match = mid
            else:
                high = mid - 1
        x += match
        y += match
        # Вставка захватывает соседние служебные поля protobuf.
        stop = min(y + 256, len(target))
        if stop + 64 > len(target):
            stop, start = len(target), len(source)
        else:
            for stop in range(stop, min(y + 1024, len(target) - 64), 64):
                start = source.find(target[stop:stop + 64], x, x + 2048)
                if start >= 0:
                    break
            if start == -1:
                raise ValueError("Изменения выходят за пределы ожидаемого участка графа")
        insert = base64.b64encode(target[y:stop]).decode("ascii")
        steps.append([match, start - x, insert])
        x, y = start, stop
    if len(steps) > 16 or x != len(source):
        raise ValueError("Неизвестная структура графа")
    return dict(version=1, source=digest(source), result=digest(target), size=len(target), steps=steps)


def apply(source, patch):
    if patch["version"] != 1 or patch["source"] != digest(source):
        raise ValueError("Неверная версия или контрольная сумма исходного файла")
    data = bytearray()
    position = 0
    for keep, skip, encoded in patch["steps"]:
        data.extend(source[position:position + keep])
        data.extend(base64.b64decode(encoded))
        position += keep + skip
    if position != len(source) or len(data) != patch["size"] or digest(data) != patch["result"]:
        raise ValueError("Ошибка восстановления модели")
    return bytes(data)


def benchmark(base, pair, source, target, repeats):
    import numpy as np
    import onnxruntime as ort
    from validate_mt import CASES, Unigram, translate_onnx
    from compare_mt import ZH_CASES, JA_CASES

    class Probe:
        def __init__(self, data):
            self.model = ort.InferenceSession(data, options, providers=["CPUExecutionProvider"])
            self.check = None

        def run(self, *args):
            result = self.model.run(*args)
            if self.check is not None:
                self.check.update(np.ascontiguousarray(result[0][:, -1, :]).tobytes())
            return result

    options = ort.SessionOptions()
    options.intra_op_num_threads = 2
    options.inter_op_num_threads = 1
    options.add_session_config_entry("session.intra_op.allow_spinning", "0")
    prefix = "opus-mt-" + pair + "-"

    def read(name):
        return json.loads((base / (prefix + name + ".json")).read_text(encoding="utf-8"))

    encoder = Probe(str(base / (prefix + "encoder.int8.onnx")))
    vocab = read("vocab")
    tokenizer = Unigram(read("source.spm")), vocab, {idx: word for word, idx in vocab.items()}
    meta = read("meta")
    decoders = [Probe(source), Probe(target)]
    phrases = {"en-ru": CASES, "zh-en": ZH_CASES, "ja-ru": JA_CASES}[pair]
    times = [[], []]
    for run in range(-1, repeats):
        for index, phrase in enumerate(phrases):
            results = []
            for slot in ((0, 1) if (run + index) % 2 else (1, 0)):
                decoder = decoders[slot]
                decoder.check = hashlib.sha256() if run == -1 else None
                start = time.perf_counter()
                text = translate_onnx(encoder, decoder, tokenizer, meta, phrase, 4)
                if run >= 0:
                    times[slot].append(1000 * (time.perf_counter() - start))
                results.append((text, decoder.check.hexdigest() if decoder.check else None))
            if results[0] != results[1]:
                raise ValueError((pair, phrase, results))
    print(pair, len(phrases), "фраз, текст и оценки последнего шага совпадают, медиана мс",
          [round(statistics.median(t), 1) for t in times], flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("models", type=Path)
    parser.add_argument("--assets", type=Path, default=ASSETS)
    parser.add_argument("--write", action="store_true")
    parser.add_argument("--bench", type=int, default=0, metavar="ПРОХОДЫ")
    args = parser.parse_args()
    for pair in ("en-ru", "ja-ru", "zh-en"):
        source = (args.models / f"opus-mt-{pair}-decoder.int8.onnx").read_bytes()
        path = args.assets / (pair + ".json")
        if args.write:
            patch = delta(source, optimized(source))
            apply(source, patch)
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes((json.dumps(patch, indent=2) + "\n").encode())
        target = apply(source, json.loads(path.read_text(encoding="utf-8")))
        print(pair, path.stat().st_size, "байт поправок, SHA-256", digest(target), flush=True)
        if args.bench > 0:
            benchmark(args.models, pair, source, target, args.bench)


if __name__ == "__main__":
    main()

#!/usr/bin/env python3
"""Загружает проверенные модели TinyASR и статическую сборку sherpa-onnx."""

import hashlib
import http.client
from pathlib import Path
import shutil
import time
import urllib.request

# Статическая сборка не конфликтует с отдельной библиотекой ONNX Runtime для Opus-MT.
URL = "https://github.com/k2-fsa/sherpa-onnx/releases/download/v2.0.4/sherpa-onnx-static-link-onnxruntime-2.0.4.aar"
SHA256 = "0a8a733aeec4da28f0a22375606ee1c7d8b9c7125babd707a9a0d4e3a3975087"
DEST = Path(__file__).resolve().parent.parent / "app" / "libs" / "sherpa-onnx.aar"


def digest(path: Path) -> str:
    hasher = hashlib.sha256()
    with path.open("rb") as src:
        for chunk in iter(lambda: src.read(1024 * 1024), b""):
            hasher.update(chunk)
    return hasher.hexdigest()


def main() -> None:
    from tinyasr.build import prepare_models

    prepare_models()
    DEST.parent.mkdir(parents=True, exist_ok=True)
    if DEST.is_file() and digest(DEST) == SHA256:
        print("Библиотека уже проверена.")
        return
    temp = DEST.with_suffix(".aar.part")
    for attempt in range(1, 5):
        try:
            print(f"Скачиваю {URL}", flush=True)
            with urllib.request.urlopen(URL, timeout=120) as src, temp.open("wb") as target:
                shutil.copyfileobj(src, target)
            if digest(temp) != SHA256:
                raise OSError("Не совпала контрольная сумма sherpa-onnx")
            temp.replace(DEST)
            return
        except (OSError, http.client.HTTPException) as exc:
            if attempt == 4:
                raise
            print(f"Ошибка загрузки {exc}. Повтор через {3 * attempt} с.", flush=True)
            time.sleep(3 * attempt)
        finally:
            temp.unlink(missing_ok=True)


if __name__ == "__main__":
    main()

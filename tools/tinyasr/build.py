"""Получить проверенные модели и собрать JNI TinyASR для Android 10+ (ARM64)."""
import argparse
import concurrent.futures
import hashlib
import json
import os
from pathlib import Path
import platform
import shutil
import subprocess
import urllib.request

HERE = Path(__file__).resolve().parent
PROJECT = HERE.parents[1]
APP = PROJECT / "app/src/main"
ASSETS = APP / "assets/tinyasr"
LOCK = json.loads((HERE / "sources.json").read_text(encoding="utf-8"))
BASE = "https://raw.githubusercontent.com/dkaraush/tinyasr/" + LOCK["commit"] + "/"
PACKS = {
    "en-ru-uk.tzf.gz": ("speech.bin", "5215d4e6c90b9c119f1267862d83833ba5b6ea9c28c5df4ebefe4265e26f2f53"),
    "silero_vad.onnx.gz": ("voice-activity.bin", "4f4fd094f7d05a852d037c5c190c91fd2c0b87047f4f788da63ad7322e7fbc13"),
}
TARGET = "aarch64-linux-android"


def fetch(name):
    with urllib.request.urlopen(BASE + name, timeout=180) as response:
        return response.read()


def prepare(source, models):
    ASSETS.mkdir(parents=True, exist_ok=True)

    def verify(path):
        dest = source / path
        content = dest.read_bytes() if dest.is_file() else fetch(path)
        # Сравниваем с идентификатором неизменённого объекта Git из закреплённого дерева.
        blob = b"blob %d\0" % len(content) + content
        if hashlib.sha1(blob).hexdigest() != LOCK["files"][path]:
            raise RuntimeError(f"Исходник не совпадает с закреплённой ревизией: {path}")
        if not dest.is_file():
            dest.parent.mkdir(parents=True, exist_ok=True)
            dest.write_bytes(content)

    with concurrent.futures.ThreadPoolExecutor(4) as pool:
        list(pool.map(verify, LOCK["files"]))
    shutil.copyfile(source / "LICENSE", ASSETS / "LICENSE-TinyASR.txt")
    prepare_models(models)


def prepare_models(models=None):
    """Получить модели из закреплённой ревизии без пересборки библиотеки JNI."""
    ASSETS.mkdir(parents=True, exist_ok=True)
    for filename, (asset, expected) in PACKS.items():
        dest = ASSETS / asset
        if models:
            data = (models / filename).read_bytes()
        elif dest.is_file():
            data = dest.read_bytes()
        else:
            data = fetch("models/" + filename)
        if hashlib.sha256(data).hexdigest() != expected:
            raise RuntimeError(f"Не совпала контрольная сумма модели {filename}")
        if not dest.is_file() or dest.read_bytes() != data:
            dest.write_bytes(data)
        print(f"Проверен {filename}", flush=True)


def build(args):
    build_dir = PROJECT / "build/tinyasr"
    build_dir.mkdir(parents=True, exist_ok=True)
    source = (args.source or build_dir / "sources").resolve()
    prepare(source, args.models)
    if args.assets_only:
        return
    if not args.ndk:
        raise RuntimeError("Укажите --ndk или переменную ANDROID_NDK_HOME")
    host = {"Linux": "linux-x86_64", "Windows": "windows-x86_64", "Darwin": "darwin-x86_64"}[platform.system()]
    exe = ".exe" if os.name == "nt" else ""
    llvm_bin = Path(args.ndk).resolve() / "toolchains/llvm/prebuilt" / host / "bin"
    lib = build_dir / "libtinyasr.a"
    cmd = [
        args.rustc, "--edition=2024", "--crate-name", "tinyasr", "--crate-type=staticlib",
        "--target", TARGET, "--cfg", 'feature="std"', "--cfg", 'feature="c-api"',
        "-Copt-level=3", "-Cpanic=abort", "-Ccodegen-units=1", "-Crelocation-model=pic",
        "src/lib.rs", "-o", str(lib),
    ]
    if args.sysroot:
        cmd.extend(["--sysroot", str(args.sysroot.resolve())])
    subprocess.run(cmd, check=True, cwd=source)
    shared = build_dir / "libtinyasr_jni.so"
    subprocess.run([
        llvm_bin / ("clang" + exe), "--target=aarch64-linux-android29", "-std=c11",
        "-D_POSIX_C_SOURCE=200809L", "-Wall", "-Wextra", "-Werror", "-fPIC", "-O2",
        "-shared", "-Wl,-z,max-page-size=16384", "-Wl,--no-undefined", "-Wl,--exclude-libs,ALL",
        "-Wl,-soname,libtinyasr_jni.so", "-Wl,--gc-sections", "-Wl,--strip-all",
        "-I", source / "include", HERE / "bridge.c", lib, "-lm", "-ldl", "-llog", "-o", shared,
    ], check=True)
    symbols = subprocess.check_output([llvm_bin / ("llvm-nm" + exe), "-D", "--defined-only", shared], text=True)
    for name in ("open", "process", "close"):
        if "Java_ru_translate_overlay_asr_tiny_TinyNative_" + name not in symbols:
            raise RuntimeError(f"Отсутствует JNI-функция {name}")
    dest = APP / "jniLibs/arm64-v8a" / shared.name
    dest.parent.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(shared, dest)
    print(f"{dest.name} SHA-256 {hashlib.sha256(dest.read_bytes()).hexdigest()}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--source", type=Path)
    parser.add_argument("--models", type=Path)
    parser.add_argument("--assets-only", action="store_true")
    parser.add_argument("--rustc", default="rustc")
    parser.add_argument("--sysroot", type=Path)
    parser.add_argument("--ndk", default=os.environ.get("ANDROID_NDK_HOME"))
    build(parser.parse_args())

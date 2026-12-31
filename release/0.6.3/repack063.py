#!/usr/bin/env python3
"""Автономная сборка трёх проверенных комплектов для Переводчика 0.6.3, Python 3.12.

python repack063.py TranslatorModels dist > model-checksums.txt
При различиях версий zlib SHA-256 ZIP может отличаться. Размер и SHA-256
каждой модели сверяются с каталогом APK независимо от zlib.
"""
import argparse
import concurrent.futures
import hashlib
from pathlib import Path
import sys
import tempfile
import zipfile
import zlib

# Имя, размер и SHA-256 файлов из assets/offline/manifest.json версии 0.6.3.
# Модель Whisper Base не используется ни в одном из её профилей.
FILES = {
    "espeak-ng-data.zip": (9006726, "242eae48d4a47b8aec39e274c4206aa102d1cdc6ad7961c18fdeb2999837ea83"),
    "gtcrn_simple.onnx": (535638, "e77603ac0c23dac3227dd2d7135b3a585cbee2679048aecfa886657d3ae1b534"),
    "opus-mt-en-ru-decoder.int8.onnx": (90288630, "8bfdd515d15710fadc17b837728b69227d6240734a2605e6c3be0b5d629be0a9"),
    "opus-mt-en-ru-encoder.int8.onnx": (51450104, "1d07920d23b42946fac77aae9f97c8fd8104479d6ee0f5de56ac48facefdda07"),
    "opus-mt-en-ru-meta.json": (146, "df2ee3ad6cfccb404f65548b0932dc57f4d3890dda322eb6bbf57c493139fa0d"),
    "opus-mt-en-ru-source.spm.json": (1131794, "0a546ce75c5c2321ecb581ff3cecff44fd4af1171e9830efc6543087c8803156"),
    "opus-mt-en-ru-vocab.json": (1505035, "90c9931d09df7f1876218b38a42cafc7d6af60493a5682fed2c4fd325862eaad"),
    "opus-mt-ja-ru-decoder.int8.onnx": (92744522, "99d17e6486f3fd008e77d6b8f3d49767ac5511bef4131cc583e736812fea1ed7"),
    "opus-mt-ja-ru-encoder.int8.onnx": (52673272, "303d91f3f5498f90ff905adbf7e3fe40a9386874f6c84c1b6f4e30701ac5d1fa"),
    "opus-mt-ja-ru-meta.json": (146, "eb964bcf67a86a8f978f10f1a128b55f2fc5b2ed89a1871c3ce60597b4bdc865"),
    "opus-mt-ja-ru-source.spm.json": (1168505, "46e7519a1a109917c353df1bc80db3114e141f064a550b82c4ca4b43514eefeb"),
    "opus-mt-ja-ru-vocab.json": (1528415, "c2765c7834775cff15482d15a58f0e9b28e6c5adf3753f9c8b4cb8a90405f626"),
    "opus-mt-zh-en-decoder.int8.onnx": (92841153, "1d0b3f1f3a1a34bcbb28cfeb71eea4e0a320eab920eb66be638dca1f589549fd"),
    "opus-mt-zh-en-encoder.int8.onnx": (52721399, "1377d4b0490665178134e016990e26145aaf949864d617976de3a13a0c56fe51"),
    "opus-mt-zh-en-meta.json": (146, "c23764af27d28eda148e6026501fe88811c412bc3ea99fb5ca21fb37952ad0b0"),
    "opus-mt-zh-en-source.spm.json": (1133349, "1ec4a1efb1b7b3421a653b7b96540746316038afd2b85d685d462c999038bf8d"),
    "opus-mt-zh-en-vocab.json": (1265825, "84600b11567f5859e7b254ef9025252640d3317e5275b273ad581940c8201852"),
    "piper-ru-dmitri-model.onnx": (18579710, "e8b5eb00aba2b96497361c1ac11ad7f6c19e4f92fb25099afd589f1d4ac5ccc6"),
    "piper-ru-dmitri-tokens.txt": (907, "2619c1a9de1bcf928162f40c583caf39368cfd6b2340c7bcad51dc634411ec36"),
    "piper-ru-irina-model.onnx": (18579710, "024e07e0c2d3bacde9ebbb1b0801642662a07fe769b0899471b0a44a62c70bae"),
    "piper-ru-irina-tokens.txt": (899, "da19d3f9a439574f66c072baafced1d1c79f42d8c5981619ea9274a7ab0dbba5"),
    "piper-ru-ruslan-model.onnx": (18579719, "a9f6dffc26a388faef66041fabe08cd203eddd888d6c959637a5002f0e4359cf"),
    "piper-ru-ruslan-tokens.txt": (921, "87c8ef66eae5473ed0cc0366b3964c736ca6c5f676c979522ea31234e47430b9"),
    "punct-ct-transformer.onnx": (75519198, "65a3fb9f5ad7bfb96bf69e0dc4481df97f6ee60513c1d94ce981ba6effd524b1"),
    "silero_vad.onnx": (643854, "9e2449e1087496d8d4caba907f23e0bd3f78d91fa552479bb9c23ac09cbb1fd6"),
    "speaker-campplus-zh-en.onnx": (28281164, "aa3cfc16963a10586a9393f5035d6d6b57e98d358b347f80c2a30bf4f00ceba2"),
    "stream-multi-decoder.onnx": (33837085, "7ebc63f34b21c8efb4a41a5a2eee7fe1448829ce0230ecc5369e67fc14d90d48"),
    "stream-multi-encoder.onnx": (296583597, "f9001ed7a9e46d0294438c1a30cd7c72d1cc4bdd4e7880edbcda36f67081e32e"),
    "stream-multi-joiner.onnx": (8257421, "db88e3172323551abaa99b91b18fb422a27ea4a834fd0db10389f9478816f917"),
    "stream-multi-tokens.txt": (195244, "784f24950f6bcce1b0021035632dd60fd4617ecd8ca0581ab57d7b39d77ba5ab"),
    "stream-zh-en-punct-960-decoder.onnx": (11309084, "a1cbc9eac2d5e3fb6617a218c67ad6daaa7f4e0fd225f08b2c22ab0413c8c257"),
    "stream-zh-en-punct-960-encoder.onnx": (155276576, "017e3cf23097302dbc57ebd72cf4a209cf55c367920669e2d9ce9c0381a96ddd"),
    "stream-zh-en-punct-960-joiner.onnx": (2581422, "aedb7fa697b2ab43f20499826fff7c997eea7d67db77be97769aeeeb726e63b3"),
    "stream-zh-en-punct-960-tokens.txt": (58806, "b818a60878b9aae978cbb8ad594acbd403d76d1af2e31ef4197c84e2dbdba27c"),
    "stream-zh-en-punct-decoder.onnx": (11309084, "a1cbc9eac2d5e3fb6617a218c67ad6daaa7f4e0fd225f08b2c22ab0413c8c257"),
    "stream-zh-en-punct-encoder.onnx": (155278641, "68633dced8b8891be5b9309496cd939bbeba9188f1c1774957196f11a491aa25"),
    "stream-zh-en-punct-joiner.onnx": (2581422, "aedb7fa697b2ab43f20499826fff7c997eea7d67db77be97769aeeeb726e63b3"),
    "stream-zh-en-punct-tokens.txt": (58806, "b818a60878b9aae978cbb8ad594acbd403d76d1af2e31ef4197c84e2dbdba27c"),
    "whisper-small-decoder.int8.onnx": (262226114, "acad50b5c782696e91b55914cc5ab4f756f1532f76e22aa6fc615f39fb69a8ee"),
    "whisper-small-encoder.int8.onnx": (112442483, "4cbe7b22fa9026b843b60a68640c747de05bafb1a11b57edc0e66c232d9f33a9"),
    "whisper-small-tokens.txt": (816730, "b34b360dbb493e781e479794586d661700670d65564001f23024971d1f2fa126"),
    "whisper-tiny-decoder.int8.onnx": (89855401, "d2fece8dd42771f1df975c6c0445770d0c292bf7547c2cae04a6c0cc57540925"),
    "whisper-tiny-encoder.int8.onnx": (12937772, "d24fb083ae3b1041fc24e97971d60e280c9342201fbb67b0ab428a8b4a51a434"),
    "whisper-tiny-tokens.txt": (816730, "b34b360dbb493e781e479794586d661700670d65564001f23024971d1f2fa126"),
}
PREFIX = "TranslatorModels/"
PACKS = {
    "English": "24ab64de336ec2da166461b812533580f7869323135a72f7b084fe95dc6bb27b",
    "Full": "bb15b1f87ae5e82c7f66c995250efd704ec57ed4127f98e238feb74d479af7cb",
    "TinyASR-English": "79af336acd84f7f0b2d7a74ba98cd855abcb37f6295e8634da5ec65d9f3b8fed",
}
TINY = ("opus-mt-en-ru-", "speaker-campplus-")
SETS = {
    "English": sorted(n for n in FILES if n.startswith(TINY + ("stream-zh-en-punct-",))),
    "Full": sorted(FILES),
    "TinyASR-English": sorted(n for n in FILES if n.startswith(TINY)),
}


def metadata(name, full):
    info = zipfile.ZipInfo(PREFIX + name, (1980, 1, 1, 0, 0, 0))
    info.create_system = 3 if full else 0
    info.external_attr = (0o100644 if full else 0o600) << 16
    store = name.endswith(".zip") or name.startswith("speaker-") or (
        name.startswith("stream-") and name.endswith("-decoder.onnx"))
    if not (full and store):
        info.compress_type = zipfile.ZIP_DEFLATED
        info._compresslevel = 1 if full else 2
    return info


def check_stream(stream, name, dest=None):
    digest = hashlib.sha256()
    size = 0
    while block := stream.read(1024 * 1024):
        size += len(block)
        digest.update(block)
        if dest is not None:
            dest.write(block)
    if (size, digest.hexdigest()) != FILES[name]:
        raise ValueError(f"Модель {name} не совпадает с манифестом APK")


def build(pack, source, tmp):
    target = tmp / f"TranslatorModels-{pack}.zip"
    names = SETS[pack]
    with zipfile.ZipFile(target, "x", allowZip64=False) as archive:
        for name in names:
            info = metadata(name, pack == "Full")
            with (source / name).open("rb") as src, archive.open(info, "w") as dst:
                check_stream(src, name, dst)
    with zipfile.ZipFile(target) as archive:
        if archive.namelist() != [PREFIX + name for name in names]:
            raise ValueError(f"Неверный состав архива {target}")
        for name in names:
            with archive.open(PREFIX + name) as member:
                check_stream(member, name)
    with target.open("rb") as stream:
        actual = hashlib.file_digest(stream, "sha256").hexdigest()
    note = "побайтовое совпадение" if actual == PACKS[pack] else (
        f"сжатие отличается от исходного, модели идентичны, zlib {zlib.ZLIB_RUNTIME_VERSION}")
    print(f"{target.name} — {len(names)} файлов, {target.stat().st_size} байт, {note}",
          file=sys.stderr, flush=True)
    return target, actual


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("models", type=Path)
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    for name, (size, _) in FILES.items():
        path = args.models / name
        if not path.is_file() or path.is_symlink() or path.stat().st_size != size:
            raise ValueError(f"Нет файла или неверный размер — {name}")
    args.output.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=args.output) as temp:
        with concurrent.futures.ThreadPoolExecutor(max_workers=3) as pool:
            jobs = [pool.submit(build, pack, args.models, Path(temp)) for pack in PACKS]
            results = [job.result() for job in jobs]
        for target, actual in results:
            target.replace(args.output / target.name)
            print(f"{actual}  {target.name}")


if __name__ == "__main__":
    main()

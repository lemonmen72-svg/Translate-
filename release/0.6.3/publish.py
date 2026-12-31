#!/usr/bin/env python3
"""Разовый выпуск 0.6.3. Файлы APK остаются подписанными локальным ключом.
Части APK передаются через объекты Git этого же репозитория без добавления
установщика в историю исходников. При повторном запуске берём опубликованный
APK с тем же SHA-256. Модели берём из неизменённого выпуска models-v1.
"""
import base64
import concurrent.futures
import hashlib
import json
from pathlib import Path
import re
import subprocess
import sys
import time
import zipfile

from repack063 import FILES, PACKS, SETS

REPO = "lemonmen72-svg/Translate-"
COMMIT = "ce04be66ebc6145f4535920b91e3c0cfeb874b7e"
TAG = "v0.6.3-preview"
TITLE = "Переводчик поверх 0.6.3 Preview · сборка 13"
APK = "Translator-0.6.3-build13.apk"
SHA256 = "e68a87ce2b1a2dc42c59d3b14352c48824fba428c7d73f42223aee8940906378"
BASE = Path(__file__).resolve().parent
OUT = Path("dist")
MODELS = Path("models-063")
NOTES = BASE / "notes.md"
CHECKSUMS = "SHA256SUMS.txt"


def require(ok, message):
    if not ok:
        raise ValueError(message)


def digest(path):
    with path.open("rb") as src:
        return hashlib.file_digest(src, "sha256").hexdigest()


def gh(*args):
    return subprocess.check_output(["gh", *map(str, args)])


def api(path):
    return json.loads(gh("api", f"repos/{REPO}/{path}"))


def retry(task, *args):
    for attempt in range(4):
        try:
            return task(*args)
        except (OSError, ValueError, subprocess.CalledProcessError):
            if attempt == 3:
                raise
            time.sleep(3 * (attempt + 1))


def download_asset(asset, folder, size, expected):
    name = asset["name"]
    dest = folder / name
    require(asset["size"] == size and asset["digest"] == "sha256:" + expected, name)
    # Используем только URL опубликованных файлов этого репозитория.
    url = asset["browser_download_url"]
    require(url.startswith(f"https://github.com/{REPO}/releases/download/"), name)
    subprocess.run(["curl", "-fsSL", "--proto", "=https", "--max-time", "480",
                    "-o", str(dest), url], check=True)
    require(dest.stat().st_size == size and digest(dest) == expected, name)


def part(info):
    sha = info["sha"]
    require(re.fullmatch(r"[a-f0-9]{40}", sha), "Некорректный объект Git")
    obj = api("git/blobs/" + sha)
    require(obj["encoding"] == "base64" and obj["sha"] == sha, sha)
    data = base64.b64decode(obj["content"])
    require(len(data) == info["size"], sha)
    require(hashlib.sha1(b"blob %d\0" % len(data) + data).hexdigest() == sha, sha)
    return data


def check_apk():
    require(digest(OUT / APK) == SHA256, "Неверная контрольная сумма APK по SHA-256")
    with zipfile.ZipFile(OUT / APK) as z:
        require(z.testzip() is None, "Ошибка чтения APK")
        manifest = json.loads(z.read("assets/offline/manifest.json"))["files"].values()
    truth = {row["file"]: (row["size"], row["sha256"]) for row in manifest}
    require(len(FILES) == 44 and all(truth.get(k) == v for k, v in FILES.items()),
            "Модели не совпадают с каталогом APK")


def find_release():
    results = [r for r in api("releases?per_page=100") if r["tag_name"] == TAG or
               (r["draft"] and r["name"] == TITLE and r["target_commitish"] == COMMIT)]
    require(len(results) <= 1, "Обнаружено несколько релизов")
    if results:
        r = results[0]
        print("Проверка релиза", r["id"], r["tag_name"], r["target_commitish"], r["draft"], flush=True)
        require(r["name"] == TITLE and r["target_commitish"] == COMMIT and r["prerelease"],
                "Этот тег уже занят другим выпуском")
        return r


def prepare():
    index = json.loads((BASE / "files.json").read_text(encoding="utf-8"))
    require(index["sha256"] == SHA256 and index["apk"] == APK and
            index["total"] == 125753457 and sum(x["size"] for x in index["blobs"]) == index["total"],
            "Неверная опись APK")
    OUT.mkdir(exist_ok=True)
    MODELS.mkdir(exist_ok=True)
    rel = find_release()
    if rel and not rel["draft"]:
        asset = next(a for a in rel["assets"] if a["name"] == APK)
        retry(download_asset, asset, OUT, index["total"], SHA256)
    else:
        with concurrent.futures.ThreadPoolExecutor(4) as pool, (OUT / APK).open("wb") as target:
            for block in pool.map(lambda info: retry(part, info), index["blobs"]):
                target.write(block)
    check_apk()
    print("Подписанный APK совпал с локальной сборкой", SHA256, flush=True)
    releases = {a["name"]: a for a in api("releases/tags/models-v1")["assets"]}
    with concurrent.futures.ThreadPoolExecutor(4) as pool:
        jobs = [pool.submit(retry, download_asset, releases[name], MODELS, *spec)
                for name, spec in FILES.items()]
        for job in jobs:
            job.result()
    print("Проверены все 44 модели из models-v1", flush=True)
    subprocess.run([sys.executable, BASE / "repack063.py", MODELS, OUT], check=True)
    names = [APK] + [f"TranslatorModels-{x}.zip" for x in PACKS]
    checks = "".join(f"{digest(OUT / name)}  {name}\n" for name in names)
    print(checks, flush=True)
    (OUT / CHECKSUMS).write_text(checks, encoding="utf-8")


def verify(release, assets, complete=False):
    require(release["target_commitish"] == COMMIT and release["tag_name"] == TAG and
            release["prerelease"] and release["name"] == TITLE, "Чужой релиз")
    uploaded = set()
    for item in release["assets"]:
        name = item["name"]
        require(name in assets and item["state"] == "uploaded" and name not in uploaded, name)
        require(item["size"] == (OUT / name).stat().st_size and
                item["digest"] == "sha256:" + assets[name], name)
        uploaded.add(name)
    if complete:
        require(uploaded == set(assets), "Неполный релиз")
    return uploaded


def publish():
    check_apk()
    assets = {APK: SHA256}
    for key in PACKS:
        path = OUT / f"TranslatorModels-{key}.zip"
        with zipfile.ZipFile(path) as archive:
            require(archive.namelist() == ["TranslatorModels/" + name for name in SETS[key]],
                    "Состав набора не совпал")
            for name in SETS[key]:
                with archive.open("TranslatorModels/" + name) as src:
                    require(hashlib.file_digest(src, "sha256").hexdigest() == FILES[name][1], name)
        assets[path.name] = digest(path)
    require((OUT / CHECKSUMS).read_text() == "".join(f"{v}  {k}\n" for k,v in assets.items()),
            "Неверные контрольные суммы")
    assets[CHECKSUMS] = digest(OUT / CHECKSUMS)
    release = find_release()
    # Черновик уже создан. Новый не создаём, даже если индекс GitHub ещё не обновился.
    for pause in (3, 6, 12):
        if release:
            break
        time.sleep(pause)
        release = find_release()
    require(release is not None, "Созданный черновик пока не виден в API")
    endpoint = "releases/" + str(release["id"])
    release = api(endpoint)
    if release["draft"]:
        existing = verify(release, assets)
        for name in assets:
            if name in existing:
                continue
            print("Загрузка", name, flush=True)
            gh("release", "upload", TAG, OUT / name, "-R", REPO)
        def complete():
            verify(api(endpoint), assets, True)
        retry(complete)
        # Зафиксируем ответ публикации напрямую. Не используем потенциально устаревший список.
        final = json.loads(gh("api", "--method", "PATCH", f"repos/{REPO}/{endpoint}",
                             "-F", "draft=false", "-F", "prerelease=true", "-f", "make_latest=false"))
    else:
        final = api(endpoint)
    verify(final, assets, True)
    require(not final["draft"] and retry(api, "git/ref/tags/" + TAG)["object"]["sha"] == COMMIT,
            "Не удалось подтвердить публикацию")
    print(final["html_url"], flush=True)


if __name__ == "__main__":
    {"prepare": prepare, "publish": publish}[sys.argv[1]]()

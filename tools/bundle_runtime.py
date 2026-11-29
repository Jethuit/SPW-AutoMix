"""Assemble the pinned Windows x64 FFmpeg decoder and Beat This! small0 ONNX worker for AutoMix."""

import hashlib
import os
from pathlib import Path
import shutil
import subprocess
import tarfile
import tempfile
from urllib.request import Request, urlopen
import zipfile


FFMPEG_COMMIT = "946fcce07b6dcd0331c8cc609192aeff5e1924f8"
FFMPEG_SHA256 = "0aa2b1de2a5698b20a23e93d539a9a8e82ca0117496c5bdf05d198805f42bb3b"
FFMPEG_SOURCE_URL = f"https://codeload.github.com/FFmpeg/FFmpeg/tar.gz/{FFMPEG_COMMIT}"
FFMPEG_RECIPE = Path(__file__).resolve().with_name("build_ffmpeg.sh")

ORT_VERSION = "1.32.0"
ORT_NUPKG_URL = f"https://api.nuget.org/v3-flatcontainer/microsoft.ml.onnxruntime/{ORT_VERSION}/microsoft.ml.onnxruntime.{ORT_VERSION}.nupkg"
ORT_NUPKG_SHA256 = "a9150bc2992cbbb6722070da9910e1ffa989a8bfc67bdd5bb8e745ca755641db"

BEAT_MODEL_NAME = "beat_this_small0.onnx"
BEAT_MODEL_SHA256 = "262c21e387ea835000812507e5ef0535d3d1a7fa33d6230cbd9055cf3d6542c9"
BEAT_WORKER_SOURCE = Path(__file__).resolve().parent / "beat_worker" / "automix_beat.cpp"
BEAT_LICENSE_FILE = Path(__file__).resolve().parents[1] / "plugin" / "resources" / "META-INF" / "LICENSE-Beat-This"


def sha256(path: Path) -> str:
    with path.open("rb") as source:
        return hashlib.file_digest(source, "sha256").hexdigest()


def download_verified(cache: Path, filename: str, url: str, expected_sha256: str) -> Path:
    dest = cache / filename
    if dest.is_file() and sha256(dest) == expected_sha256:
        return dest
    print(f"Downloading runtime dependency: {dest.name}", flush=True)
    with tempfile.NamedTemporaryFile(dir=cache, prefix=dest.name + "-", suffix=".download", delete=False) as output:
        temp = Path(output.name)
    try:
        request = Request(url, headers={"User-Agent": "SPW-AutoMix-build"})
        with urlopen(request, timeout=120) as source, temp.open("wb") as output:
            shutil.copyfileobj(source, output, length=1024 * 1024)
        if sha256(temp) != expected_sha256:
            raise ValueError(f"SHA-256 mismatch for {dest.name}")
        temp.replace(dest)
    finally:
        temp.unlink(missing_ok=True)
    return dest


def download_source(cache: Path) -> Path:
    return download_verified(cache, f"ffmpeg-{FFMPEG_COMMIT}.tar.gz", FFMPEG_SOURCE_URL, FFMPEG_SHA256)


def download_ort_nupkg(cache: Path) -> Path:
    return download_verified(
        cache,
        f"microsoft.ml.onnxruntime.{ORT_VERSION}.nupkg",
        ORT_NUPKG_URL,
        ORT_NUPKG_SHA256,
    )


def write_entry(archive: zipfile.ZipFile, name: str, source) -> None:
    entry = zipfile.ZipInfo(name)
    entry.compress_type = zipfile.ZIP_DEFLATED
    with archive.open(entry, "w") as output:
        shutil.copyfileobj(source, output, length=1024 * 1024)


def resolve_llvm_bin(cache: Path) -> Path:
    toolchain = cache.parent / "ffmpeg-toolchain"
    return Path(os.environ.get("AUTOMIX_FFMPEG_LLVM_BIN", toolchain / "llvm-mingw-20261117-ucrt-x86_64/bin"))


def build_ffmpeg(cache: Path, source: Path) -> Path:
    build_id = hashlib.sha256(FFMPEG_RECIPE.read_bytes() + FFMPEG_SHA256.encode()).hexdigest()[:16]
    executable = cache / f"ffmpeg-win64-{build_id}.exe"
    if executable.is_file():
        return executable

    toolchain = cache.parent / "ffmpeg-toolchain"
    shell = Path(os.environ.get("AUTOMIX_FFMPEG_BASH", toolchain / "msys64/usr/bin/bash.exe"))
    llvm_bin = resolve_llvm_bin(cache)
    if not shell.is_file() or not (llvm_bin / "x86_64-w64-mingw32-clang.exe").is_file():
        raise SystemExit("FFmpeg build needs MSYS2 with GNU Make and NASM, plus LLVM-MinGW. "
                         "Set AUTOMIX_FFMPEG_BASH and AUTOMIX_FFMPEG_LLVM_BIN (see README).")
    msys_root = shell.resolve().parents[2]
    env = os.environ.copy()
    env["PATH"] = os.pathsep.join(map(str, [llvm_bin.resolve(), shell.resolve().parent,
                                           msys_root / "ucrt64/bin", env.get("PATH", "")]))
    env["LC_ALL"] = "C"
    with tempfile.TemporaryDirectory(prefix="ffmpeg-build-", dir=cache) as work:
        work = Path(work)
        with tarfile.open(source) as archive:
            source_tree = work / archive.firstmember.name
            archive.extractall(work, filter="data")
        subprocess.run([str(shell.resolve()), "--noprofile", "--norc", FFMPEG_RECIPE.as_posix()],
                       cwd=source_tree, env=env, check=True)
        (source_tree / "ffmpeg.exe").replace(executable)
    return executable


def build_beat_worker(cache: Path, ort_nupkg: Path) -> Path:
    src_bytes = BEAT_WORKER_SOURCE.read_bytes().replace(b"\r\n", b"\n")
    build_id = hashlib.sha256(src_bytes + ORT_NUPKG_SHA256.encode()).hexdigest()[:16]
    executable = cache / f"automix-beat-win64-{build_id}.exe"
    if executable.is_file():
        return executable

    llvm_bin = resolve_llvm_bin(cache)
    clangxx = llvm_bin / "x86_64-w64-mingw32-clang++.exe"
    if not clangxx.is_file():
        raise SystemExit("Beat worker build needs LLVM-MinGW clang++. Set AUTOMIX_FFMPEG_LLVM_BIN.")

    with tempfile.TemporaryDirectory(prefix="beat-worker-", dir=cache) as work:
        work = Path(work)
        inc = work / "include"
        inc.mkdir()
        with zipfile.ZipFile(ort_nupkg) as zf:
            for name in zf.namelist():
                if name.startswith("build/native/include/") and name.endswith(".h"):
                    (inc / Path(name).name).write_bytes(zf.read(name))
        out = work / "automix-beat.exe"
        subprocess.run(
            [
                str(clangxx.resolve()), "-O2", "-std=c++17", "-municode",
                f"-I{inc}", str(BEAT_WORKER_SOURCE), "-static", "-o", str(out),
            ],
            check=True,
        )
        out.replace(executable)
    return executable


def ensure_beat_model(cache: Path) -> Path:
    model = cache / BEAT_MODEL_NAME
    if model.is_file() and sha256(model) == BEAT_MODEL_SHA256:
        return model
    eval_model = cache.parent / "beat-eval" / "models" / "beat_this_small0_fp32.onnx"
    if eval_model.is_file() and sha256(eval_model) == BEAT_MODEL_SHA256:
        shutil.copy2(eval_model, model)
        return model
    raise SystemExit(
        f"Missing verified {BEAT_MODEL_NAME} in {cache}. "
        f"Run tools/beat_eval/export_and_verify.py to export small0 from official CPJKU/beat_this."
    )


def build_runtime(cache: Path, output: Path, source_bundle: Path | None = None) -> str:
    cache.mkdir(parents=True, exist_ok=True)
    source = download_source(cache)
    ffmpeg = build_ffmpeg(cache, source)
    ort_nupkg = download_ort_nupkg(cache)
    beat_worker = build_beat_worker(cache, ort_nupkg)
    beat_model = ensure_beat_model(cache)

    configuration = subprocess.check_output([str(ffmpeg.resolve()), "-buildconf"], stderr=subprocess.STDOUT)
    notice = f"""SPW AutoMix runs FFmpeg and the Beat This! beat tracker as separate helper processes.

1. FFmpeg (LGPL v2.1 or later)
   Upstream commit: {FFMPEG_COMMIT}
   Unmodified source: {FFMPEG_SOURCE_URL}
   Source SHA-256: {FFMPEG_SHA256}
   The matching release's FFmpeg source ZIP includes the source tarball and build script.
   Build recipe and configuration: licenses/ffmpeg/

2. ONNX Runtime {ORT_VERSION} (MIT License)
   Package: Microsoft.ML.OnnxRuntime {ORT_VERSION}
   Package SHA-256: {ORT_NUPKG_SHA256}
   Licenses: licenses/onnxruntime/

3. Beat This! small0 (MIT License)
   Upstream: https://github.com/CPJKU/beat_this
   Exported ONNX SHA-256: {BEAT_MODEL_SHA256}
   License: licenses/beat-this/LICENSE
"""
    with zipfile.ZipFile(output, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=9) as bundle:
        with ffmpeg.open("rb") as binary:
            write_entry(bundle, "ffmpeg.exe", binary)
        with beat_worker.open("rb") as binary:
            write_entry(bundle, "automix-beat.exe", binary)
        with beat_model.open("rb") as model_file:
            write_entry(bundle, BEAT_MODEL_NAME, model_file)
        with zipfile.ZipFile(ort_nupkg) as ort_zip:
            with ort_zip.open("runtimes/win-x64/native/onnxruntime.dll") as ort_dll:
                write_entry(bundle, "onnxruntime.dll", ort_dll)
            with ort_zip.open("LICENSE") as ort_lic:
                write_entry(bundle, "licenses/onnxruntime/LICENSE", ort_lic)
            with ort_zip.open("ThirdPartyNotices.txt") as ort_notices:
                write_entry(bundle, "licenses/onnxruntime/ThirdPartyNotices.txt", ort_notices)
        if BEAT_LICENSE_FILE.is_file():
            bundle.write(BEAT_LICENSE_FILE, "licenses/beat-this/LICENSE")
        with tarfile.open(source) as upstream:
            root = upstream.firstmember.name
            for name in ("COPYING.LGPLv2.1", "LICENSE.md"):
                with upstream.extractfile(f"{root}/{name}") as license_file:
                    write_entry(bundle, f"licenses/ffmpeg/{name}", license_file)
        bundle.write(FFMPEG_RECIPE, "licenses/ffmpeg/build_ffmpeg.sh")
        bundle.writestr("licenses/ffmpeg/build-configuration.txt", configuration)
        bundle.writestr("licenses/THIRD_PARTY.txt", notice)
    if source_bundle is not None:
        with zipfile.ZipFile(source_bundle, "w") as bundle:
            bundle.write(source, source.name)
            bundle.write(FFMPEG_RECIPE, FFMPEG_RECIPE.name, compress_type=zipfile.ZIP_DEFLATED)
            bundle.writestr("build-configuration.txt", configuration, compress_type=zipfile.ZIP_DEFLATED)
    return sha256(output)

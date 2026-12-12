"""Assemble the pinned Windows x64 Beat This! small0 ONNX worker for AutoMix."""

import hashlib
from io import BytesIO
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
from urllib.request import Request, urlopen
import zipfile


ORT_VERSION = "1.32.0"
ORT_NUPKG_URL = f"https://api.nuget.org/v3-flatcontainer/microsoft.ml.onnxruntime/{ORT_VERSION}/microsoft.ml.onnxruntime.{ORT_VERSION}.nupkg"
ORT_NUPKG_SHA256 = "a9150bc2992cbbb6722070da9910e1ffa989a8bfc67bdd5bb8e745ca755641db"

BEAT_MODEL_NAME = "beat_this_small0.onnx"
BEAT_PACKED_NAME = "beat_this_small0_fp16_weights.onnx"
BEAT_MODEL_SHA256 = "f03d0667f6f10f5025775bdff0a0de7515f7fc580a0a855088527aecb88cc85b"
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
    default = cache.parent / "beat-toolchain" / "llvm-mingw-20261117-ucrt-x86_64/bin"
    # Existing development checkouts can reuse the compiler from the previous toolchain.
    if not default.is_dir():
        default = cache.parent / "ffmpeg-toolchain" / "llvm-mingw-20261117-ucrt-x86_64/bin"
    return Path(os.environ.get("AUTOMIX_BEAT_LLVM_BIN", default))


def build_beat_worker(cache: Path, ort_nupkg: Path) -> Path:
    src_bytes = BEAT_WORKER_SOURCE.read_bytes().replace(b"\r\n", b"\n")
    build_id = hashlib.sha256(src_bytes + ORT_NUPKG_SHA256.encode()).hexdigest()[:16]
    executable = cache / f"automix-beat-win64-{build_id}.exe"
    if executable.is_file():
        return executable

    llvm_bin = resolve_llvm_bin(cache)
    clangxx = llvm_bin / "x86_64-w64-mingw32-clang++.exe"
    if not clangxx.is_file():
        raise SystemExit("Beat worker build needs LLVM-MinGW clang++. Set AUTOMIX_BEAT_LLVM_BIN.")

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
    model = cache / BEAT_PACKED_NAME
    if model.is_file() and sha256(model) == BEAT_MODEL_SHA256:
        return model
    eval_model = cache.parent / "beat-eval" / "models" / BEAT_PACKED_NAME
    if eval_model.is_file() and sha256(eval_model) == BEAT_MODEL_SHA256:
        shutil.copy2(eval_model, model)
        return model
    raise SystemExit(
        f"Missing verified {BEAT_PACKED_NAME} in {cache}. "
        "Export small0 from CPJKU/beat_this, then run tools/beat_eval/pack_small0_fp16.py."
    )


def build_runtime(cache: Path, output: Path) -> str:
    cache.mkdir(parents=True, exist_ok=True)
    ort_nupkg = download_ort_nupkg(cache)
    beat_worker = build_beat_worker(cache, ort_nupkg)
    beat_model = ensure_beat_model(cache)

    notice = f"""SPW AutoMix runs Beat This! small0 in a separate helper process using SPW's ONNX Runtime.

Beat This! small0 (MIT License)
Upstream: https://github.com/CPJKU/beat_this
Verified ONNX with FP16 weight storage: {BEAT_MODEL_SHA256}
License: licenses/beat-this/LICENSE
"""
    # The ZIP digest identifies the installed runtime, so every entry needs stable metadata.
    with zipfile.ZipFile(output, "w") as bundle:
        with beat_worker.open("rb") as binary:
            write_entry(bundle, "automix-beat.exe", binary)
        with beat_model.open("rb") as model_file:
            write_entry(bundle, BEAT_MODEL_NAME, model_file)
        if BEAT_LICENSE_FILE.is_file():
            with BEAT_LICENSE_FILE.open("rb") as license_file:
                write_entry(bundle, "licenses/beat-this/LICENSE", license_file)
        write_entry(bundle, "licenses/THIRD_PARTY.txt", BytesIO(notice.encode("utf-8")))
    return sha256(output)

"""Compare AutoMix Kotlin DspTempo baseline vs Beat This! small0 (ONNX) on identical FFmpeg-decoded audio.

Usage:
  py -3 tools/beat_eval/compare_tracks.py <audio_file_or_dir> [...] [--limit 20] [--out build/beat-eval/report.md]
"""

from __future__ import annotations

import argparse
import ctypes
from ctypes import wintypes
import json
import math
from pathlib import Path
import subprocess
import tempfile
import time

import numpy as np
import onnxruntime as ort

from export_and_verify import numpy_log_mel


class PROCESS_MEMORY_COUNTERS(ctypes.Structure):
    _fields_ = [
        ("cb", wintypes.DWORD),
        ("PageFaultCount", wintypes.DWORD),
        ("PeakWorkingSetSize", ctypes.c_size_t),
        ("WorkingSetSize", ctypes.c_size_t),
        ("QuotaPeakPagedPoolUsage", ctypes.c_size_t),
        ("QuotaPagedPoolUsage", ctypes.c_size_t),
        ("QuotaPeakNonPagedPoolUsage", ctypes.c_size_t),
        ("QuotaNonPagedPoolUsage", ctypes.c_size_t),
        ("PagefileUsage", ctypes.c_size_t),
        ("PeakPagefileUsage", ctypes.c_size_t),
    ]


def peak_rss_mib() -> float:
    pmc = PROCESS_MEMORY_COUNTERS()
    pmc.cb = ctypes.sizeof(pmc)
    handle = ctypes.windll.kernel32.GetCurrentProcess()
    if ctypes.windll.psapi.GetProcessMemoryInfo(handle, ctypes.byref(pmc), pmc.cb):
        return round(pmc.PeakWorkingSetSize / (1024.0 * 1024.0), 1)
    return 0.0

ROOT = Path(__file__).resolve().parents[2]
DEFAULT_FFMPEG = ROOT / "build" / "runtime-downloads" / "ffmpeg-win64-46326979073d8190.exe"
DEFAULT_MODEL = ROOT / "build" / "beat-eval" / "models" / "beat_this_small0_fp32.onnx"
BASELINE_JAR = ROOT / "build" / "beat-eval" / "baseline.jar"
TOOLCHAIN = ROOT.parent / "spw status" / "build" / "tools"
AUDIO_EXTS = {".mp3", ".flac", ".wav", ".m4a", ".ogg", ".opus", ".aac", ".wma", ".aiff", ".alac"}


def find_java() -> str:
    import shutil
    sys_java = shutil.which("java")
    if sys_java:
        return sys_java
    bundled = next((TOOLCHAIN / "jdk25").glob("*/bin/java.exe"), None)
    if bundled:
        return str(bundled)
    return "java"


def decode_pcm_22050(ffmpeg: Path, audio: Path, max_seconds: int = 15 * 60) -> tuple[np.ndarray, float]:
    t0 = time.perf_counter()
    cmd = [
        str(ffmpeg),
        "-nostdin",
        "-v",
        "error",
        "-i",
        str(audio),
        "-map",
        "0:a:0",
        "-t",
        str(max_seconds),
        "-ac",
        "1",
        "-ar",
        "22050",
        "-f",
        "f32le",
        "pipe:1",
    ]
    proc = subprocess.run(cmd, stdout=subprocess.PIPE, stderr=subprocess.PIPE, check=False)
    if proc.returncode != 0 or not proc.stdout:
        raise RuntimeError(f"FFmpeg decode failed ({proc.returncode}): {proc.stderr.decode('utf-8', 'replace').strip()}")
    samples = np.frombuffer(proc.stdout, dtype="<f4").copy()
    return samples, (time.perf_counter() - t0) * 1000.0


def run_kotlin_baseline(pcm_path: Path) -> dict:
    java = find_java()
    kotlin_stdlib = TOOLCHAIN / "kotlin" / "kotlinc" / "lib" / "kotlin-stdlib.jar"
    cp = f"{BASELINE_JAR};{kotlin_stdlib}"
    out = subprocess.check_output(
        [java, "-cp", cp, "automix.BaselineExportKt", "--pcm", str(pcm_path)],
        text=True,
        encoding="utf-8",
    )
    return json.loads(out)


def split_predict_aggregate_ort(
    spect: np.ndarray,
    sess: ort.InferenceSession,
    chunk_size: int = 1500,
    border_size: int = 6,
) -> tuple[np.ndarray, np.ndarray]:
    """Exact NumPy/ORT port of beat_this.inference.split_predict_aggregate (overlap_mode='keep_first')."""
    n_frames = spect.shape[0]
    step = chunk_size - 2 * border_size
    starts = list(range(-border_size, n_frames - border_size, step))
    if not starts:
        starts = [-border_size]
    if n_frames > step:
        starts[-1] = n_frames - (chunk_size - border_size)

    pred_chunks = []
    for start in starts:
        seg = spect[max(start, 0) : min(start + chunk_size, n_frames)]
        left = max(0, -start)
        right = max(0, min(border_size, start + chunk_size - n_frames))
        if left > 0 or right > 0:
            seg = np.pad(seg, ((left, right), (0, 0)), mode="constant", constant_values=0.0)
        b_logits, d_logits = sess.run(None, {"spect": seg[np.newaxis, :, :].astype(np.float32)})
        pred_chunks.append((b_logits[0], d_logits[0]))

    full_b = np.full((n_frames,), -1000.0, dtype=np.float32)
    full_d = np.full((n_frames,), -1000.0, dtype=np.float32)

    # overlap_mode == "keep_first": write in reverse order so earlier chunks win
    for start, (cb, cd) in zip(reversed(starts), reversed(pred_chunks)):
        if border_size > 0:
            cb = cb[border_size:-border_size]
            cd = cd[border_size:-border_size]
        dst_s = start + border_size
        dst_e = dst_s + len(cb)
        full_b[dst_s:dst_e] = cb
        full_d[dst_s:dst_e] = cd
    return full_b, full_d


def postp_minimal(beat_logits: np.ndarray, downbeat_logits: np.ndarray, fps: float = 50.0) -> tuple[np.ndarray, np.ndarray]:
    """Exact NumPy port of beat_this.model.postprocessor.Postprocessor._postp_minimal_item."""
    def peaks_from_logits(logits: np.ndarray) -> np.ndarray:
        n = len(logits)
        if n == 0:
            return np.zeros(0, dtype=np.float64)
        padded = np.pad(logits, (3, 3), mode="constant", constant_values=-1000.0)
        # sliding max over window 7 (+/- 3 frames = +/- 60ms, matching max_pool1d(7, 1, 3))
        windows = np.lib.stride_tricks.sliding_window_view(padded, 7)
        is_max = (logits == windows.max(axis=1)) & (logits > 0.0)
        # collapse adjacent equal-valued maxima by taking midpoint of contiguous True runs
        idx = np.flatnonzero(is_max)
        if len(idx) == 0:
            return np.zeros(0, dtype=np.float64)
        splits = np.flatnonzero(np.diff(idx) > 1) + 1
        groups = np.split(idx, splits)
        centers = np.array([g.mean() for g in groups], dtype=np.float64)
        return centers / fps

    beats = peaks_from_logits(beat_logits)
    downbeats = peaks_from_logits(downbeat_logits)
    # Match official postprocessor: snap each downbeat to nearest beat if beats exist, deduplicate
    if len(beats) > 0 and len(downbeats) > 0:
        snapped = []
        for db in downbeats:
            nearest = beats[int(np.argmin(np.abs(beats - db)))]
            if not snapped or abs(nearest - snapped[-1]) > 1e-4:
                snapped.append(nearest)
        downbeats = np.array(snapped, dtype=np.float64)
    return beats, downbeats


def compute_onset_flux_5ms(samples: np.ndarray) -> tuple[np.ndarray, float, float]:
    """Match AutoMix DspAnalysis.kt kick+snare onset flux (n_fft=1024, hop=128 at 22050 Hz -> 5.8ms)."""
    sr = 22050
    n_fft = 1024
    hop = 128
    n_frames = max(0, 1 + (len(samples) - n_fft) // hop)
    if n_frames == 0:
        return np.zeros(0, dtype=np.float64), hop / sr, 512.0 / sr
    window = (0.5 - 0.5 * np.cos(2.0 * math.pi * np.arange(n_fft) / n_fft)).astype(np.float32)
    frames = np.lib.stride_tricks.as_strided(
        samples,
        shape=(n_frames, n_fft),
        strides=(samples.strides[0] * hop, samples.strides[0]),
    )
    mag = np.abs(np.fft.rfft(frames * window[np.newaxis, :], axis=1))
    log_mag = np.log1p(12.0 * mag)
    diff = np.maximum(0.0, np.diff(log_mag, axis=0, prepend=log_mag[:1]))
    # 35..170 Hz kick + 170..2600 Hz snare
    k_lo, k_hi = max(1, int(35 * n_fft / sr)), int(170 * n_fft / sr)
    s_lo, s_hi = k_hi + 1, int(2600 * n_fft / sr)
    kick = diff[:, k_lo : k_hi + 1].mean(axis=1)
    snare = diff[:, s_lo : s_hi + 1].mean(axis=1)
    comb = kick + 0.55 * snare
    return comb, hop / sr, 512.0 / sr


def refine_beats_with_transients(
    beats: np.ndarray, downbeats: np.ndarray, flux: np.ndarray, hop_sec: float, first_sec: float, radius_sec: float = 0.024
) -> tuple[np.ndarray, np.ndarray]:
    """Sub-frame snap each 50fps model beat within +/-24ms to strongest local onset peak."""
    if len(beats) == 0 or len(flux) == 0:
        return beats.copy(), downbeats.copy()
    r = max(1, int(round(radius_sec / hop_sec)))
    refined = beats.copy()
    for i, t in enumerate(beats):
        center = int(round((t - first_sec) / hop_sec))
        lo = max(0, center - r)
        hi = min(len(flux) - 1, center + r)
        if lo >= hi:
            continue
        seg = flux[lo : hi + 1]
        best_rel = int(np.argmax(seg))
        # Only snap if there is a clear transient peak above local neighborhood average
        if seg[best_rel] > float(seg.mean()) * 1.35:
            best_idx = lo + best_rel
            # Parabolic interpolation around best_idx
            delta = 0.0
            if 0 < best_idx < len(flux) - 1:
                y0, y1, y2 = flux[best_idx - 1], flux[best_idx], flux[best_idx + 1]
                denom = y0 - 2.0 * y1 + y2
                if abs(denom) > 1e-12:
                    delta = max(-0.5, min(0.5, 0.5 * (y0 - y2) / denom))
            refined[i] = first_sec + (best_idx + delta) * hop_sec
    # Map downbeats to refined beat positions
    ref_db = []
    for db in downbeats:
        idx = int(np.argmin(np.abs(beats - db)))
        ref_db.append(refined[idx])
    return refined, np.array(ref_db, dtype=np.float64)


def derive_tempo_stats(beats: np.ndarray, downbeats: np.ndarray, duration: float) -> dict:
    def local_bpm(arr: np.ndarray) -> float | None:
        if len(arr) < 3:
            return None
        ibis = np.diff(arr)
        valid = ibis[(ibis >= 0.24) & (ibis <= 1.5)]
        if len(valid) < 2:
            return None
        return round(float(60.0 / np.median(valid)), 2)

    all_ibis = np.diff(beats) if len(beats) >= 2 else np.zeros(0)
    valid_ibis = all_ibis[(all_ibis >= 0.24) & (all_ibis <= 1.5)]
    median_bpm = round(float(60.0 / np.median(valid_ibis)), 2) if len(valid_ibis) >= 2 else None
    cv = round(float(np.std(valid_ibis) / np.median(valid_ibis)), 4) if len(valid_ibis) >= 4 else None

    intro_bpm = local_bpm(beats[beats <= 45.0])
    outro_bpm = local_bpm(beats[beats >= max(0.0, duration - 60.0)])

    # Estimate meter (beats per bar) distribution between consecutive downbeats
    bpb_counts: dict[int, int] = {}
    if len(beats) > 0 and len(downbeats) >= 2:
        for d0, d1 in zip(downbeats[:-1], downbeats[1:]):
            n = int(np.sum((beats >= d0 - 0.03) & (beats < d1 - 0.03)))
            if 1 <= n <= 12:
                bpb_counts[n] = bpb_counts.get(n, 0) + 1
    dominant_meter = max(bpb_counts, key=bpb_counts.get) if bpb_counts else None

    return {
        "median_bpm": median_bpm,
        "intro_bpm": intro_bpm,
        "outro_bpm": outro_bpm,
        "ibi_cv": cv,
        "beat_count": int(len(beats)),
        "downbeat_count": int(len(downbeats)),
        "dominant_bpb": dominant_meter,
        "first_beat": round(float(beats[0]), 3) if len(beats) else None,
        "last_beat": round(float(beats[-1]), 3) if len(beats) else None,
    }


def match_metrics(est: np.ndarray, ref: np.ndarray, tol: float) -> dict:
    """Standard 1-to-1 greedy nearest-neighbor F1 & absolute timing error (ms)."""
    if len(ref) == 0 and len(est) == 0:
        return {"f1": 1.0, "p50_ms": 0.0, "p90_ms": 0.0, "matched": 0}
    if len(ref) == 0 or len(est) == 0:
        return {"f1": 0.0, "p50_ms": None, "p90_ms": None, "matched": 0}
    used = np.zeros(len(est), dtype=bool)
    errs = []
    for r in ref:
        diffs = np.abs(est - r)
        diffs[used] = 1e9
        best = int(np.argmin(diffs))
        if diffs[best] <= tol:
            used[best] = True
            errs.append(float(diffs[best] * 1000.0))
    tp = len(errs)
    f1 = (2.0 * tp) / (len(est) + len(ref))
    return {
        "f1": round(f1, 4),
        "p50_ms": round(float(np.percentile(errs, 50)), 1) if errs else None,
        "p90_ms": round(float(np.percentile(errs, 90)), 1) if errs else None,
        "matched": tp,
    }


def collect_tracks(inputs: list[str], limit: int) -> list[Path]:
    tracks: list[Path] = []
    for raw in inputs:
        p = Path(raw)
        if p.is_file() and p.suffix.lower() in AUDIO_EXTS:
            tracks.append(p)
        elif p.is_dir():
            for f in sorted(p.rglob("*")):
                if f.is_file() and f.suffix.lower() in AUDIO_EXTS:
                    tracks.append(f)
    if limit > 0 and len(tracks) > limit:
        # Spread evenly across the sorted list to sample diverse albums/artists
        step = len(tracks) / limit
        tracks = [tracks[int(i * step)] for i in range(limit)]
    return tracks


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("inputs", nargs="+", help="Audio files or directories")
    parser.add_argument("--limit", type=int, default=20, help="Max tracks to sample (0 = all)")
    parser.add_argument("--threads", type=int, default=4, help="ONNX Runtime CPU threads")
    parser.add_argument("--model", type=Path, default=DEFAULT_MODEL)
    parser.add_argument("--ffmpeg", type=Path, default=DEFAULT_FFMPEG)
    parser.add_argument("--out", type=Path, default=ROOT / "build" / "beat-eval" / "comparison.json")
    args = parser.parse_args()

    tracks = collect_tracks(args.inputs, args.limit)
    if not tracks:
        raise SystemExit("No audio tracks found in inputs.")
    print(f"Found {len(tracks)} track(s). Loading ONNX model {args.model.name}...", flush=True)

    so = ort.SessionOptions()
    so.intra_op_num_threads = args.threads
    so.inter_op_num_threads = 1
    t_load0 = time.perf_counter()
    sess = ort.InferenceSession(str(args.model), so, providers=["CPUExecutionProvider"])
    load_ms = (time.perf_counter() - t_load0) * 1000.0
    print(f"ONNX session ready in {load_ms:.1f} ms (threads={args.threads})", flush=True)

    results = []
    with tempfile.TemporaryDirectory(prefix="beat-eval-pcm-") as tmpdir:
        for idx, track in enumerate(tracks, 1):
            print(f"[{idx}/{len(tracks)}] {track.name}", flush=True)
            samples, decode_ms = decode_pcm_22050(args.ffmpeg, track)
            duration = len(samples) / 22050.0
            pcm_path = Path(tmpdir) / "track.f32le"
            pcm_path.write_bytes(samples.astype("<f4").tobytes())

            # 1. Exact Kotlin DspTempo baseline
            kt = run_kotlin_baseline(pcm_path)
            kt_beats = np.array(kt["beats"], dtype=np.float64)
            kt_db = np.array(kt["downbeats"], dtype=np.float64)

            # 2. Beat This! small0 ONNX
            t_mel0 = time.perf_counter()
            spect = numpy_log_mel(samples)
            mel_ms = (time.perf_counter() - t_mel0) * 1000.0

            t_inf0 = time.perf_counter()
            b_logits, d_logits = split_predict_aggregate_ort(spect, sess)
            inf_ms = (time.perf_counter() - t_inf0) * 1000.0

            t_post0 = time.perf_counter()
            bt_beats, bt_db = postp_minimal(b_logits, d_logits)
            flux, hop_sec, first_sec = compute_onset_flux_5ms(samples)
            hyb_beats, hyb_db = refine_beats_with_transients(bt_beats, bt_db, flux, hop_sec, first_sec)
            post_ms = (time.perf_counter() - t_post0) * 1000.0

            bt_stats = derive_tempo_stats(bt_beats, bt_db, duration)
            hyb_stats = derive_tempo_stats(hyb_beats, hyb_db, duration)

            # Check half/double tempo discrepancy between Kotlin DSP and Beat This!
            bpm_ratio = None
            tempo_flag = "uncomparable"
            if bt_stats["median_bpm"] and kt["bpm"] > 0:
                bpm_ratio = round(kt["bpm"] / bt_stats["median_bpm"], 3)
                if abs(bpm_ratio - 1.0) <= 0.03:
                    tempo_flag = "agree"
                elif abs(bpm_ratio - 0.5) <= 0.04:
                    tempo_flag = "kotlin_half_tempo"
                elif abs(bpm_ratio - 2.0) <= 0.08:
                    tempo_flag = "kotlin_double_tempo"
                else:
                    tempo_flag = "tempo_mismatch"

            # Compare Kotlin DSP agreement against Beat This! small0 (full & intro/outro)
            io_mask_bt = (bt_beats <= 45.0) | (bt_beats >= max(0.0, duration - 60.0))
            io_mask_kt = (kt_beats <= 45.0) | (kt_beats >= max(0.0, duration - 60.0))
            io_mask_bt_db = (bt_db <= 45.0) | (bt_db >= max(0.0, duration - 60.0))
            io_mask_kt_db = (kt_db <= 45.0) | (kt_db >= max(0.0, duration - 60.0))

            row = {
                "file": track.name,
                "path": str(track),
                "duration_s": round(duration, 2),
                "timing_ms": {
                    "decode": round(decode_ms, 1),
                    "kotlin_dsp": round(kt["analyzeMs"], 1),
                    "log_mel": round(mel_ms, 1),
                    "ort_small0": round(inf_ms, 1),
                    "post_hybrid": round(post_ms, 1),
                    "total_small0": round(mel_ms + inf_ms + post_ms, 1),
                },
                "kotlin": {
                    "bpm": kt["bpm"],
                    "conf": kt["bpmConfidence"],
                    "beats": len(kt_beats),
                    "downbeats": len(kt_db),
                },
                "small0": bt_stats,
                "hybrid": hyb_stats,
                "tempo_flag": tempo_flag,
                "bpm_ratio_kt_over_bt": bpm_ratio,
                "kt_vs_bt_beat_70ms": match_metrics(kt_beats, bt_beats, 0.070),
                "kt_vs_bt_beat_35ms": match_metrics(kt_beats, bt_beats, 0.035),
                "kt_vs_bt_downbeat_70ms": match_metrics(kt_db, bt_db, 0.070),
                "kt_vs_bt_intro_outro_beat_70ms": match_metrics(kt_beats[io_mask_kt], bt_beats[io_mask_bt], 0.070),
                "kt_vs_bt_intro_outro_db_70ms": match_metrics(kt_db[io_mask_kt_db], bt_db[io_mask_bt_db], 0.070),
                "hybrid_shift_vs_raw_ms": {
                    "p50": round(float(np.percentile(np.abs(hyb_beats - bt_beats) * 1000.0, 50)), 2) if len(bt_beats) else None,
                    "p90": round(float(np.percentile(np.abs(hyb_beats - bt_beats) * 1000.0, 90)), 2) if len(bt_beats) else None,
                },
                "timestamps": {
                    "kt_beats": [round(float(x), 4) for x in kt_beats],
                    "kt_downbeats": [round(float(x), 4) for x in kt_db],
                    "bt_beats": [round(float(x), 4) for x in bt_beats],
                    "bt_downbeats": [round(float(x), 4) for x in bt_db],
                    "hyb_beats": [round(float(x), 4) for x in hyb_beats],
                    "hyb_downbeats": [round(float(x), 4) for x in hyb_db],
                },
            }
            results.append(row)
            print(
                f"   dur={duration:.0f}s | KT={kt['bpm']} (c={kt['bpmConfidence']}) vs small0={bt_stats['median_bpm']} "
                f"(in={bt_stats['intro_bpm']}, out={bt_stats['outro_bpm']}, meter={bt_stats['dominant_bpb']}) "
                f"[{tempo_flag}] | beatF1@70={row['kt_vs_bt_beat_70ms']['f1']} dbF1@70={row['kt_vs_bt_downbeat_70ms']['f1']} "
                f"| ORT={inf_ms:.0f}ms"
            )

    args.out.parent.mkdir(parents=True, exist_ok=True)
    peak_mb = peak_rss_mib()
    args.out.write_text(
        json.dumps({"load_ms": round(load_ms, 1), "peak_rss_mib": peak_mb, "tracks": results}, indent=2, ensure_ascii=False),
        encoding="utf-8",
    )
    print(f"Peak RSS: {peak_mb:.1f} MiB | Wrote comparison JSON -> {args.out}")


if __name__ == "__main__":
    main()

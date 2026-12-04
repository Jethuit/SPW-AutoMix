"""Deep-analyze e_music_comparison.json, cross-check key disputed tracks against final0,
measure real ORT peak RSS, and render short click-track audition WAVs for ear verification."""

from __future__ import annotations

import json
import math
from pathlib import Path
import subprocess
import time
import wave

import numpy as np
import torch

from compare_tracks import DEFAULT_FFMPEG, decode_pcm_22050, match_metrics, postp_minimal
from export_and_verify import numpy_log_mel

ROOT = Path(__file__).resolve().parents[2]
COMP_PATH = ROOT / "build" / "beat-eval" / "e_music_comparison.json"
AUDITION_DIR = ROOT / "build" / "beat-eval" / "audition"


def precise_bpm(beats: list[float], t_lo: float | None = None, t_hi: float | None = None) -> float | None:
    arr = np.array(beats, dtype=np.float64)
    if t_lo is not None:
        arr = arr[arr >= t_lo]
    if t_hi is not None:
        arr = arr[arr <= t_hi]
    if len(arr) < 4:
        return None
    # Use 8-beat (or 4-beat) spans where consecutive beats are continuous (no large unbeated gap)
    ibis = np.diff(arr)
    med_ibi = float(np.median(ibis[(ibis >= 0.24) & (ibis <= 1.5)])) if np.any((ibis >= 0.24) & (ibis <= 1.5)) else None
    if not med_ibi:
        return None
    span = min(8, len(arr) - 1)
    rates = []
    for i in range(len(arr) - span):
        local = ibis[i : i + span]
        if np.all(np.abs(local - med_ibi) <= med_ibi * 0.15):
            rates.append(60.0 * span / (arr[i + span] - arr[i]))
    if not rates:
        valid = ibis[np.abs(ibis - med_ibi) <= med_ibi * 0.15]
        return round(float(60.0 / np.mean(valid)), 2) if len(valid) else None
    return round(float(np.median(rates)), 2)


def make_click(sr: int, freq: float, dur: float, amp: float) -> np.ndarray:
    n = int(sr * dur)
    t = np.arange(n, dtype=np.float32) / sr
    return (np.sin(2.0 * math.pi * freq * t) * np.exp(-t * 55.0) * amp).astype(np.float32)


def render_click_clip(
    samples: np.ndarray,
    beats: list[float],
    downbeats: list[float],
    start_s: float,
    clip_s: float,
    out_wav: Path,
    sr: int = 22050,
) -> None:
    s0 = max(0, int(start_s * sr))
    s1 = min(len(samples), int((start_s + clip_s) * sr))
    seg = samples[s0:s1].astype(np.float32) * 0.65
    hi_click = make_click(sr, 1500.0, 0.045, 0.55)  # Downbeat (beat 1): bright high click
    lo_click = make_click(sr, 820.0, 0.035, 0.32)   # Other beats: softer mid click

    db_arr = np.array(downbeats, dtype=np.float64)
    for b in beats:
        if b < start_s or b >= start_s + clip_s:
            continue
        is_db = len(db_arr) > 0 and float(np.min(np.abs(db_arr - b))) <= 0.04
        click = hi_click if is_db else lo_click
        pos = int(round((b - start_s) * sr))
        end = min(len(seg), pos + len(click))
        if end > pos >= 0:
            seg[pos:end] += click[: end - pos]

    seg = np.clip(seg, -0.98, 0.98)
    pcm16 = (seg * 32767.0).astype("<i2")
    out_wav.parent.mkdir(parents=True, exist_ok=True)
    with wave.open(str(out_wav), "wb") as wf:
        wf.setnchannels(1)
        wf.setsampwidth(2)
        wf.setframerate(sr)
        wf.writeframes(pcm16.tobytes())


def main() -> None:
    data = json.loads(COMP_PATH.read_text(encoding="utf-8"))
    tracks = data["tracks"]

    print("=== SUMMARY ACROSS 20 REAL TRACKS (PRECISE MULTI-BEAT BPM) ===")
    total_dur = 0.0
    total_kt_ms = 0.0
    total_ort_ms = 0.0
    db_fail_count = 0
    beat_disagree_count = 0

    for i, tr in enumerate(tracks, 1):
        ts = tr["timestamps"]
        dur = tr["duration_s"]
        total_dur += dur
        total_kt_ms += tr["timing_ms"]["kotlin_dsp"]
        total_ort_ms += tr["timing_ms"]["ort_small0"]
        bt_bpm = precise_bpm(ts["bt_beats"])
        hyb_bpm = precise_bpm(ts["hyb_beats"])
        in_bpm = precise_bpm(ts["hyb_beats"], 0.0, 45.0)
        out_bpm = precise_bpm(ts["hyb_beats"], max(0.0, dur - 60.0), dur)
        tr["precise_bpm"] = {"small0": bt_bpm, "hybrid": hyb_bpm, "intro": in_bpm, "outro": out_bpm}

        bf1 = tr["kt_vs_bt_beat_70ms"]["f1"]
        dbf1 = tr["kt_vs_bt_downbeat_70ms"]["f1"]
        io_bf1 = tr["kt_vs_bt_intro_outro_beat_70ms"]["f1"]
        io_dbf1 = tr["kt_vs_bt_intro_outro_db_70ms"]["f1"]
        if dbf1 < 0.5:
            db_fail_count += 1
        if bf1 < 0.7:
            beat_disagree_count += 1

        print(
            f"{i:2d}. {tr['file'][:42]:42s} | KT={tr['kotlin']['bpm']:6.2f} vs s0={str(bt_bpm):>6s} "
            f"(in={str(in_bpm):>6s} out={str(out_bpm):>6s}) m={str(tr['small0']['dominant_bpb']):>4s} "
            f"| bF1={bf1:.2f} dbF1={dbf1:.2f} io_bF1={io_bf1:.2f} io_dbF1={io_dbf1:.2f} "
            f"| hybShiftP50={tr['hybrid_shift_vs_raw_ms']['p50']}ms"
        )

    print(
        f"\nTotals: 20 tracks ({total_dur/60:.1f} min) | avg KT={total_kt_ms/20:.0f}ms | avg ORT_small0={total_ort_ms/20:.0f}ms "
        f"| real-time factor={total_dur*1000/total_ort_ms:.1f}x"
    )
    print(f"Disagreements: beatF1<0.70 = {beat_disagree_count}/20, downbeatF1<0.50 = {db_fail_count}/20")

    # Cross-check 6 key disputed tracks with official final0 (78 MB upper-bound model)
    dispute_indices = [3, 5, 7, 8, 11, 15, 19]  # 0-based: Walk Away, 秋風月, Telephone, ワープタイムレター, Glad You Came, 人形裁判, 月都夜想曲
    from beat_this.inference import Spect2Frames

    print("\n=== CROSS-CHECK 7 DISPUTED TRACKS AGAINST OFFICIAL final0 (78 MB) ===", flush=True)
    final_model = Spect2Frames(checkpoint_path="final0", device="cpu", float16=False)

    final_checks = []
    AUDITION_DIR.mkdir(parents=True, exist_ok=True)
    audition_set = {3, 7, 11, 15, 19}  # 5 diverse songs for click-track WAVs

    for idx in dispute_indices:
        tr = tracks[idx]
        samples, _ = decode_pcm_22050(DEFAULT_FFMPEG, Path(tr["path"]))
        spect = torch.from_numpy(numpy_log_mel(samples))
        with torch.no_grad():
            fb_l, fd_l = final_model(spect)
        f_beats, f_db = postp_minimal(fb_l.numpy(), fd_l.numpy())

        ts = tr["timestamps"]
        kt_b, kt_d = np.array(ts["kt_beats"]), np.array(ts["kt_downbeats"])
        s0_b, s0_d = np.array(ts["bt_beats"]), np.array(ts["bt_downbeats"])
        hy_b, hy_d = np.array(ts["hyb_beats"]), np.array(ts["hyb_downbeats"])

        kt_b70 = match_metrics(kt_b, f_beats, 0.070)
        kt_d70 = match_metrics(kt_d, f_db, 0.070)
        s0_b70 = match_metrics(s0_b, f_beats, 0.070)
        s0_b35 = match_metrics(s0_b, f_beats, 0.035)
        s0_d70 = match_metrics(s0_d, f_db, 0.070)
        hy_b35 = match_metrics(hy_b, f_beats, 0.035)
        hy_d70 = match_metrics(hy_d, f_db, 0.070)
        f_bpm = precise_bpm(f_beats.tolist())

        print(
            f"  {tr['file'][:38]:38s} | final0_bpm={f_bpm} | "
            f"KT_vs_f0(b70={kt_b70['f1']:.2f}, d70={kt_d70['f1']:.2f}) | "
            f"s0_vs_f0(b70={s0_b70['f1']:.2f}, b35={s0_b35['f1']:.2f}, d70={s0_d70['f1']:.2f}, p50={s0_b70['p50_ms']}ms) | "
            f"hyb_vs_f0(b35={hy_b35['f1']:.2f}, d70={hy_d70['f1']:.2f}, p50={hy_b35['p50_ms']}ms)"
        )
        final_checks.append({
            "file": tr["file"],
            "final0_bpm": f_bpm,
            "kt_vs_final0": {"beat_70": kt_b70, "downbeat_70": kt_d70},
            "small0_vs_final0": {"beat_70": s0_b70, "beat_35": s0_b35, "downbeat_70": s0_d70},
            "hybrid_vs_final0": {"beat_35": hy_b35, "downbeat_70": hy_d70},
        })

        if idx in audition_set:
            # Pick a 22s clip around 35s (into the groove / outro boundary) so clicks are unmistakable
            clip_start = min(35.0, max(5.0, tr["duration_s"] * 0.2))
            safe_stem = f"{idx + 1:02d}_" + "".join(c if c.isalnum() else "_" for c in Path(tr["file"]).stem)[:28].strip("_")
            render_click_clip(samples, ts["kt_beats"], ts["kt_downbeats"], clip_start, 22.0, AUDITION_DIR / f"{safe_stem}_OLD_kotlin.wav")
            render_click_clip(samples, ts["bt_beats"], ts["bt_downbeats"], clip_start, 22.0, AUDITION_DIR / f"{safe_stem}_NEW_small0.wav")
            render_click_clip(samples, ts["hyb_beats"], ts["hyb_downbeats"], clip_start, 22.0, AUDITION_DIR / f"{safe_stem}_NEW_hybrid.wav")

    # Measure isolated peak RSS of pure ORT inference subprocess (without PyTorch loaded!)
    rss_cmd = [
        str(ROOT / "build" / "beat-eval" / ".venv" / "Scripts" / "python.exe"),
        "-c",
        (
            "import ctypes, numpy as np, onnxruntime as ort; "
            "from ctypes import wintypes\n"
            "class PMC(ctypes.Structure):\n"
            "  _fields_=[('cb',wintypes.DWORD),('pf',wintypes.DWORD),('peak',ctypes.c_size_t),('cur',ctypes.c_size_t),"
            "('a',ctypes.c_size_t),('b',ctypes.c_size_t),('c',ctypes.c_size_t),('d',ctypes.c_size_t),('e',ctypes.c_size_t),('f',ctypes.c_size_t)]\n"
            "so=ort.SessionOptions(); so.intra_op_num_threads=4; so.inter_op_num_threads=1\n"
            "s=ort.InferenceSession('build/beat-eval/models/beat_this_small0_fp32.onnx', so, providers=['CPUExecutionProvider'])\n"
            "x=np.random.default_rng(1).random((1,1500,128),dtype=np.float32)\n"
            "for _ in range(3): s.run(None,{'spect':x})\n"
            "p=PMC(); p.cb=ctypes.sizeof(p); ctypes.windll.psapi.GetProcessMemoryInfo(ctypes.windll.kernel32.GetCurrentProcess(),ctypes.byref(p),p.cb)\n"
            "print(round(p.peak/(1024*1024),1), round(p.cur/(1024*1024),1))"
        ),
    ]
    rss_out = subprocess.check_output(rss_cmd, text=True).strip()
    print(f"\nIsolated ORT-only subprocess memory (Peak MiB / Current MiB): {rss_out}")

    out_summary = ROOT / "build" / "beat-eval" / "final0_crosscheck.json"
    out_summary.write_text(
        json.dumps({"ort_memory_mib": rss_out, "final0_checks": final_checks}, indent=2, ensure_ascii=False),
        encoding="utf-8",
    )
    print(f"Wrote {out_summary} and audition WAVs -> {AUDITION_DIR}")


if __name__ == "__main__":
    main()

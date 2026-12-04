"""Export Beat This! small0 to ONNX, verify Log-Mel & model parity, and benchmark CPU speed/size."""

from __future__ import annotations

import json
import math
from pathlib import Path
import time
import urllib.request
import zipfile

import numpy as np
import onnx
import onnxruntime as ort
import torch
import torch.nn.functional as F
import torchaudio

ROOT = Path(__file__).resolve().parents[2]
OUT_DIR = ROOT / "build" / "beat-eval" / "models"
CKPT_URL = "https://cloud.cp.jku.at/public.php/dav/files/7ik4RrBKTS273gp/small0.ckpt"


def download_ckpt(dest: Path) -> Path:
    dest.parent.mkdir(parents=True, exist_ok=True)
    if dest.is_file() and dest.stat().st_size > 1_000_000:
        return dest
    print(f"Downloading {CKPT_URL} -> {dest}", flush=True)
    req = urllib.request.Request(CKPT_URL, headers={"User-Agent": "SPW-AutoMix-eval"})
    tmp = dest.with_suffix(".ckpt.part")
    with urllib.request.urlopen(req, timeout=120) as resp, tmp.open("wb") as fh:
        while chunk := resp.read(1024 * 1024):
            fh.write(chunk)
    tmp.replace(dest)
    return dest


def numpy_slaney_mel_fb(
    sr: int = 22050, n_fft: int = 1024, n_mels: int = 128, f_min: float = 30.0, f_max: float = 11000.0
) -> np.ndarray:
    """Exact pure-math Slaney Mel filterbank matching torchaudio.functional.melscale_fbanks."""
    f_sp = 200.0 / 3.0
    min_log_hz = 1000.0
    min_log_mel = min_log_hz / f_sp
    logstep = math.log(6.4) / 27.0

    def hz_to_mel(hz: float) -> float:
        if hz >= min_log_hz:
            return min_log_mel + math.log(hz / min_log_hz) / logstep
        return hz / f_sp

    def mel_to_hz(mel: np.ndarray) -> np.ndarray:
        hz = mel * f_sp
        mask = mel >= min_log_mel
        hz[mask] = min_log_hz * np.exp(logstep * (mel[mask] - min_log_mel))
        return hz

    n_freqs = n_fft // 2 + 1
    all_freqs = np.linspace(0.0, sr / 2.0, n_freqs, dtype=np.float64)
    m_pts = np.linspace(hz_to_mel(f_min), hz_to_mel(f_max), n_mels + 2, dtype=np.float64)
    f_pts = mel_to_hz(m_pts)
    f_diff = np.diff(f_pts)
    slopes = f_pts[np.newaxis, :] - all_freqs[:, np.newaxis]

    down_slopes = (-slopes[:, :-2]) / f_diff[:-1]
    up_slopes = slopes[:, 2:] / f_diff[1:]
    fb = np.maximum(0.0, np.minimum(down_slopes, up_slopes))
    # Beat This! uses torchaudio MelSpectrogram(mel_scale="slaney", norm=None): no Slaney area normalization.
    return fb.astype(np.float32)


def numpy_log_mel(samples: np.ndarray) -> np.ndarray:
    """Pure NumPy/Kotlin-portable implementation of Beat This! LogMelSpect."""
    n_fft = 1024
    hop = 441
    pad = n_fft // 2
    # torchaudio MelSpectrogram default: center=True, pad_mode="reflect", periodic Hann window
    x = np.pad(samples.astype(np.float32), (pad, pad), mode="reflect")
    n_frames = 1 + (len(x) - n_fft) // hop
    window = np.hanning(n_fft + 1)[:-1].astype(np.float32)
    frames = np.lib.stride_tricks.as_strided(
        x,
        shape=(n_frames, n_fft),
        strides=(x.strides[0] * hop, x.strides[0]),
    )
    windowed = frames * window[np.newaxis, :]
    spec = np.abs(np.fft.rfft(windowed, axis=1)).astype(np.float32)
    # torchaudio normalized="frame_length" divides magnitude (power=1) by sqrt(n_fft)
    spec /= math.sqrt(n_fft)
    fb = numpy_slaney_mel_fb()
    mel = spec @ fb
    return np.log1p(1000.0 * mel).astype(np.float32)


def verify_log_mel() -> float:
    rng = np.random.default_rng(42)
    wave = rng.standard_normal(22050 * 5).astype(np.float32) * 0.25
    ta_mel = torchaudio.transforms.MelSpectrogram(
        sample_rate=22050,
        n_fft=1024,
        hop_length=441,
        f_min=30,
        f_max=11000,
        n_mels=128,
        mel_scale="slaney",
        normalized="frame_length",
        power=1,
    )
    with torch.no_grad():
        ref = torch.log1p(1000.0 * ta_mel(torch.from_numpy(wave)).T).numpy()
    ours = numpy_log_mel(wave)
    max_diff = float(np.max(np.abs(ref - ours)))
    mean_diff = float(np.mean(np.abs(ref - ours)))
    print(f"LogMel parity: shape ref={ref.shape} ours={ours.shape}, max_diff={max_diff:.6e}, mean_diff={mean_diff:.6e}")
    return max_diff


class BeatThisOnnxWrapper(torch.nn.Module):
    def __init__(self, model: torch.nn.Module):
        super().__init__()
        self.model = model

    def forward(self, spect: torch.Tensor) -> tuple[torch.Tensor, torch.Tensor]:
        out = self.model(spect)
        return out["beat"], out["downbeat"]


def zip_size_bytes(path: Path) -> int:
    zpath = path.with_suffix(path.suffix + ".zip")
    with zipfile.ZipFile(zpath, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=9) as zf:
        zf.write(path, path.name)
    sz = zpath.stat().st_size
    zpath.unlink()
    return sz


def convert_to_fp16(fp32_path: Path, fp16_path: Path) -> None:
    from onnxconverter_common import float16

    model = onnx.load(str(fp32_path))
    model_fp16 = float16.convert_float_to_float16(
        model,
        keep_io_types=True,
        op_block_list=["BatchNormalization", "LayerNormalization", "ReduceMean", "Pow", "Sqrt", "Div", "Add"],
    )
    onnx.save(model_fp16, str(fp16_path))


def main() -> None:
    OUT_DIR.mkdir(parents=True, exist_ok=True)
    mel_diff = verify_log_mel()

    ckpt_path = download_ckpt(OUT_DIR / "small0.ckpt")
    from beat_this.inference import load_model

    print("Loading PyTorch small0 model...", flush=True)
    ckpt = torch.load(ckpt_path, map_location="cpu", weights_only=True)
    hparams = ckpt.get("hyper_parameters", {})
    print("small0 hyper_parameters:", json.dumps({k: v for k, v in hparams.items() if isinstance(v, (int, float, str, bool, dict))}, ensure_ascii=False))

    model = load_model(str(ckpt_path), device="cpu").eval()
    wrapper = BeatThisOnnxWrapper(model).eval()

    fp32_onnx = OUT_DIR / "beat_this_small0_fp32.onnx"
    dummy = torch.randn(1, 1500, 128, dtype=torch.float32)

    print(f"Exporting ONNX FP32 -> {fp32_onnx}...", flush=True)
    with torch.no_grad():
        torch.onnx.export(
            wrapper,
            (dummy,),
            str(fp32_onnx),
            input_names=["spect"],
            output_names=["beat", "downbeat"],
            dynamic_axes={
                "spect": {1: "time"},
                "beat": {1: "time"},
                "downbeat": {1: "time"},
            },
            opset_version=17,
            do_constant_folding=True,
            dynamo=False,
        )

    onnx.checker.check_model(str(fp32_onnx))

    # Inspect unique ops in exported ONNX graph (critical for ORT minimal build / rten feasibility!)
    m_proto = onnx.load(str(fp32_onnx))
    ops = sorted({node.op_type for node in m_proto.graph.node})
    print(f"ONNX FP32 op count={len(m_proto.graph.node)}, unique ops ({len(ops)}): {ops}")

    # Verify numerical parity across TWO different lengths (1500 and 777) to verify dynamic shapes
    sess_opts = ort.SessionOptions()
    sess_opts.intra_op_num_threads = 4
    sess_opts.inter_op_num_threads = 1
    sess = ort.InferenceSession(str(fp32_onnx), sess_opts, providers=["CPUExecutionProvider"])

    parity = {}
    for length in (1500, 777):
        x_np = np.random.default_rng(length).random((1, length, 128), dtype=np.float32) * 5.0
        with torch.no_grad():
            pt_b, pt_d = wrapper(torch.from_numpy(x_np))
            pt_b, pt_d = pt_b.numpy(), pt_d.numpy()
        ort_b, ort_d = sess.run(None, {"spect": x_np})
        diff_b = float(np.max(np.abs(pt_b - ort_b)))
        diff_d = float(np.max(np.abs(pt_d - ort_d)))
        parity[f"T={length}"] = {"beat_max_diff": diff_b, "downbeat_max_diff": diff_d}
        print(f"PyTorch vs ORT FP32 (T={length}): beat_max_diff={diff_b:.3e}, downbeat_max_diff={diff_d:.3e}")

    # Benchmark CPU speed for 1 chunk (30s) and 8 chunks (~4 min track) across thread counts
    x_chunk = np.random.default_rng(1).random((1, 1500, 128), dtype=np.float32) * 5.0
    bench = {}
    for threads in (2, 4, 8):
        so = ort.SessionOptions()
        so.intra_op_num_threads = threads
        so.inter_op_num_threads = 1
        t_load0 = time.perf_counter()
        s = ort.InferenceSession(str(fp32_onnx), so, providers=["CPUExecutionProvider"])
        t_load = (time.perf_counter() - t_load0) * 1000
        # warmup
        s.run(None, {"spect": x_chunk})
        t0 = time.perf_counter()
        for _ in range(8):  # 8 x 30s = 4 min track
            s.run(None, {"spect": x_chunk})
        t_4min = (time.perf_counter() - t0) * 1000
        bench[f"threads_{threads}"] = {
            "load_ms": round(t_load, 1),
            "chunk_30s_ms": round(t_4min / 8.0, 1),
            "track_4min_ms": round(t_4min, 1),
        }
        print(f"ORT CPU (threads={threads}): load={t_load:.1f}ms, 30s_chunk={t_4min/8:.1f}ms, 4min_track={t_4min:.1f}ms")

    # Try dynamic INT8 or FP16 weights compression check
    from onnxruntime.quantization import quantize_dynamic, QuantType

    int8_onnx = OUT_DIR / "beat_this_small0_int8.onnx"
    quantize_dynamic(str(fp32_onnx), str(int8_onnx), weight_type=QuantType.QUInt8)
    s_int8 = ort.InferenceSession(str(int8_onnx), sess_opts, providers=["CPUExecutionProvider"])
    x_test = np.random.default_rng(1500).random((1, 1500, 128), dtype=np.float32) * 5.0
    with torch.no_grad():
        pt_b, pt_d = wrapper(torch.from_numpy(x_test))
        pt_b, pt_d = pt_b.numpy(), pt_d.numpy()
    q_b, q_d = s_int8.run(None, {"spect": x_test})
    int8_diff_b = float(np.max(np.abs(pt_b - q_b)))
    int8_diff_d = float(np.max(np.abs(pt_d - q_d)))
    print(f"PyTorch vs ORT INT8 (T=1500): beat_max_diff={int8_diff_b:.3e}, downbeat_max_diff={int8_diff_d:.3e}")

    sizes = {
        "ckpt_bytes": ckpt_path.stat().st_size,
        "fp32_onnx_bytes": fp32_onnx.stat().st_size,
        "fp32_onnx_zip_bytes": zip_size_bytes(fp32_onnx),
        "int8_onnx_bytes": int8_onnx.stat().st_size,
        "int8_onnx_zip_bytes": zip_size_bytes(int8_onnx),
    }
    for k, v in sizes.items():
        print(f"Size {k}: {v / (1024 * 1024):.2f} MiB ({v} bytes)")

    summary = {
        "log_mel_max_diff": mel_diff,
        "ops": ops,
        "op_count": len(m_proto.graph.node),
        "parity_fp32": parity,
        "parity_int8_T1500": {"beat_max_diff": int8_diff_b, "downbeat_max_diff": int8_diff_d},
        "bench_fp32_cpu": bench,
        "sizes": sizes,
    }
    (OUT_DIR / "export_summary.json").write_text(json.dumps(summary, indent=2), encoding="utf-8")
    print("Saved summary ->", OUT_DIR / "export_summary.json")


if __name__ == "__main__":
    main()

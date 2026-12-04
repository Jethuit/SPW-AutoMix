"""Pack small0 weights as FP16 while retaining the original FP32 compute graph and I/O."""

import argparse
from pathlib import Path

import numpy as np
import onnx
from onnx import TensorProto, helper, numpy_helper
import onnxruntime as ort


def convert(source: Path, destination: Path) -> None:
    model = onnx.load(source)
    casts = []
    # The first two convolutions and normalization/bias vectors are sensitive to rounding.
    inputs = {node.input[1]: node for node in model.graph.node if node.op_type == "Conv"}
    for weight in model.graph.initializer:
        if weight.data_type != TensorProto.FLOAT or len(weight.dims) < 2:
            continue
        if weight.name in inputs and weight.dims[1] <= 32:
            continue
        values = numpy_helper.to_array(weight)
        packed = values.astype(np.float16)
        if not np.isfinite(packed).all():
            continue
        name = weight.name
        packed_name = name + "__fp16_storage"
        weight.CopyFrom(numpy_helper.from_array(packed, packed_name))
        casts.append(helper.make_node("Cast", [packed_name], [name], to=TensorProto.FLOAT))
    nodes = list(model.graph.node)
    del model.graph.node[:]
    model.graph.node.extend(casts + nodes)
    onnx.checker.check_model(model)
    onnx.save(model, destination)


def verify(source: Path, destination: Path, spectrograms: Path | None = None) -> None:
    options = ort.SessionOptions()
    options.intra_op_num_threads = 4
    options.add_free_dimension_override_by_name("time", 750)
    original, packed = [
        ort.InferenceSession(str(path), options, providers=["CPUExecutionProvider"])
        for path in (source, destination)
    ]
    rng = np.random.default_rng(72)
    frames = np.arange(750)[:, None]
    bins = np.arange(128)[None, :]
    def peaks(signal):
        return (signal[3:-3] > 0) & (signal[3:-3] == np.lib.stride_tricks.sliding_window_view(signal, 7).max(axis=1))

    examples = []
    for period in (20, 25, 32, 47):
        phase = (frames % period).astype(np.float32)
        bass = np.maximum(0, 1 - bins / 36)
        kick = np.exp(-phase / 4) * bass * (1 + 0.5 * ((frames // period) % 4 == 0))
        ambient = 0.3 + 0.12 * np.sin(frames / (7 + bins / 32))
        fixture = np.log1p(25 * (kick + ambient + rng.random((750, 128)) * 0.15))
        examples.append(fixture.astype(np.float32))
    if spectrograms is not None:
        examples.extend(np.load(spectrograms, allow_pickle=False))
    maximum = 0.0
    peak_changes = 0
    for fixture in examples:
        spect = fixture[None]
        reference = original.run(None, {"spect": spect})
        candidate = packed.run(None, {"spect": spect})
        for base, quantized in zip(reference, candidate):
            maximum = max(maximum, float(np.max(np.abs(base - quantized))))
            peak_changes += int(np.count_nonzero(peaks(base[0]) != peaks(quantized[0])))
    print(f"FP16 weights: maximum logit deviation {maximum:.6f}; changed peak frames {peak_changes}")
    if not maximum < 0.06 or peak_changes:
        raise ValueError("FP16 storage failed the small0 parity gate")


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source", type=Path)
    parser.add_argument("destination", type=Path)
    parser.add_argument("--spectrograms", type=Path, help="Optional NumPy array of representative 750 x 128 excerpts")
    args = parser.parse_args()
    convert(args.source, args.destination)
    verify(args.source, args.destination, args.spectrograms)


if __name__ == "__main__":
    main()

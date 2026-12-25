#!/usr/bin/env python3
"""
Export Meta HT-Demucs (htdemucs_6s and htdemucs 4-stem) to pure real-valued ONNX
(moving STFT / iSTFT outside the ONNX graph because ONNX opset <= 17 lacks complex STFT),
verify ONNX-vs-PyTorch numerical parity on random noise AND real audio for FP32, FP16,
and Dynamic INT8, and compare FP16 vs Quantized INT8 across >= 5 real audio tracks.

ONNX Graph Contract (matched by Kotlin OnnxDemucsRunner + DemucsSpectrogram):
  Inputs:
    - mix:  float32[1, 2, 343980]        (7.8s @ 44100 Hz stereo PCM)
    - spec: float32[1, 4, 2048, 336]     (cac complex-as-channels normalized STFT, nfft=4096, hop=1024)
  Outputs:
    - out_spec: float32[1, S, 4, 2048, 336]
    - out_time: float32[1, S, 2, 343980]

Dependencies (Python 3.9+):
  pip install torch demucs onnx onnxruntime onnxconverter-common soundfile numpy
"""

import argparse
import hashlib
import json
import math
import subprocess
import tempfile
from pathlib import Path
from typing import Dict, List, Tuple

import numpy as np
import soundfile as sf
import torch
import torch.nn as nn
import torch.nn.functional as F

SEGMENT_SECONDS = 7.8
SAMPLE_RATE = 44100
NFFT = 4096
HOP_LENGTH = 1024
SEGMENT_SAMPLES = int(SEGMENT_SECONDS * SAMPLE_RATE)  # 343980
SPEC_FRAMES = int(math.ceil(SEGMENT_SAMPLES / HOP_LENGTH))  # 336
SPEC_BINS = NFFT // 2  # 2048 (Nyquist dropped)


def compute_demucs_stft(mix: torch.Tensor) -> torch.Tensor:
    """
    Matches HTDemucs._spec(mix) + _magnitude(z) (cac=True) exactly:
      mix: [B, 2, 343980] -> spec: [B, 4, 2048, 336] (L_re, L_im, R_re, R_im channels).
    """
    from demucs.hdemucs import pad1d
    from demucs.spec import spectro

    B = mix.shape[0]
    le = SPEC_FRAMES
    pad = HOP_LENGTH // 2 * 3  # 1536
    x = pad1d(mix, (pad, pad + le * HOP_LENGTH - mix.shape[-1]), mode="reflect")
    z = spectro(x, NFFT, HOP_LENGTH)[..., :-1, :]
    z = z[..., 2: 2 + le]  # [B, 2, 2048, 336] complex
    m = torch.view_as_real(z).permute(0, 1, 4, 2, 3).reshape(B, 4, SPEC_BINS, le)
    return m.contiguous()


def compute_demucs_istft(out_spec: torch.Tensor, length: int = SEGMENT_SAMPLES) -> torch.Tensor:
    """
    Matches HTDemucs._mask(cac=True) + _ispec(zout, length) exactly:
      out_spec: [B, S, 4, 2048, 336] -> wave: [B, S, 2, 343980].
    """
    from demucs.spec import ispectro

    B, S, _, Fq, T = out_spec.shape
    z = out_spec.view(B, S, 2, 2, Fq, T).permute(0, 1, 2, 4, 5, 3).contiguous()
    zc = torch.view_as_complex(z)
    zc = F.pad(zc, (0, 0, 0, 1))  # restore Nyquist bin -> 2049
    zc = F.pad(zc, (2, 2))        # restore centered boundary frames -> 340
    pad = HOP_LENGTH // 2 * 3
    le = HOP_LENGTH * SPEC_FRAMES + 2 * pad
    x = ispectro(zc, HOP_LENGTH, length=le)
    return x[..., pad: pad + length].contiguous()


class HTDemucsCoreOnnx(nn.Module):
    """Pure real-valued neural core of Meta HTDemucs without complex STFT/iSTFT ops."""

    def __init__(self, core_model: nn.Module):
        super().__init__()
        self.m = core_model.eval()
        assert self.m.cac, "Expected cac=True HTDemucs model"

    def forward(self, mix: torch.Tensor, mag: torch.Tensor) -> Tuple[torch.Tensor, torch.Tensor]:
        from einops import rearrange

        B, _, Fq, T = mag.shape
        x = mag
        mean = x.mean(dim=(1, 2, 3), keepdim=True)
        std = x.std(dim=(1, 2, 3), keepdim=True)
        x = (x - mean) / (1e-5 + std)

        xt = mix
        meant = xt.mean(dim=(1, 2), keepdim=True)
        stdt = xt.std(dim=(1, 2), keepdim=True)
        xt = (xt - meant) / (1e-5 + stdt)

        saved = []
        saved_t = []
        lengths = []
        lengths_t = []

        for idx, encode in enumerate(self.m.encoder):
            lengths.append(int(x.shape[-1]))
            inject = None
            if idx < len(self.m.tencoder):
                lengths_t.append(int(xt.shape[-1]))
                tenc = self.m.tencoder[idx]
                xt = tenc(xt)
                if not tenc.empty:
                    saved_t.append(xt)
                else:
                    inject = xt
            x = encode(x, inject)
            if idx == 0 and self.m.freq_emb is not None:
                frs = torch.arange(x.shape[-2], device=x.device)
                emb = self.m.freq_emb(frs).t()[None, :, :, None].expand_as(x)
                x = x + self.m.freq_emb_scale * emb
            saved.append(x)

        if self.m.crosstransformer:
            if self.m.bottom_channels:
                _, _, f, _ = x.shape
                x = rearrange(x, "b c f t-> b c (f t)")
                x = self.m.channel_upsampler(x)
                x = rearrange(x, "b c (f t)-> b c f t", f=f)
                xt = self.m.channel_upsampler_t(xt)
            x, xt = self.m.crosstransformer(x, xt)
            if self.m.bottom_channels:
                _, _, f, _ = x.shape
                x = rearrange(x, "b c f t-> b c (f t)")
                x = self.m.channel_downsampler(x)
                x = rearrange(x, "b c (f t)-> b c f t", f=f)
                xt = self.m.channel_downsampler_t(xt)

        for idx, decode in enumerate(self.m.decoder):
            skip = saved.pop(-1)
            x, pre = decode(x, skip, lengths.pop(-1))
            offset = self.m.depth - len(self.m.tdecoder)
            if idx >= offset:
                tdec = self.m.tdecoder[idx - offset]
                length_t = lengths_t.pop(-1)
                if tdec.empty:
                    pre = pre[:, :, 0]
                    xt, _ = tdec(pre, None, length_t)
                else:
                    skip = saved_t.pop(-1)
                    xt, _ = tdec(xt, skip, length_t)

        S = len(self.m.sources)
        x = x.view(B, S, 4, Fq, T) * std[:, None] + mean[:, None]
        xt = xt.view(B, S, 2, SEGMENT_SAMPLES) * stdt[:, None] + meant[:, None]
        return x, xt


def run_onnx_segment(session, mix_np: np.ndarray) -> np.ndarray:
    """Runs external STFT -> ONNX core -> external iSTFT on [1, 2, 343980] float32 mix."""
    mix_t = torch.from_numpy(mix_np)
    spec_t = compute_demucs_stft(mix_t)
    out_spec, out_time = session.run(None, {"mix": mix_np, "spec": spec_t.numpy()})
    freq_wave = compute_demucs_istft(torch.from_numpy(out_spec), SEGMENT_SAMPLES).numpy()
    return freq_wave + out_time


def load_audio_44k_stereo(path: Path, max_seconds: float = None) -> np.ndarray:
    """Loads MP3/M4A/WAV/FLAC to [2, T] float32 @ 44100 Hz (using macOS afconvert for MP3/M4A)."""
    read_path = path
    tmp_wav = None
    if path.suffix.lower() not in {".wav", ".flac", ".aiff"}:
        tmp_fd, tmp_name = tempfile.mkstemp(suffix=".wav")
        Path(tmp_name).unlink(missing_ok=True)
        tmp_wav = Path(tmp_name)
        subprocess.run(
            ["afconvert", "-f", "WAVE", "-d", f"LEI16@{SAMPLE_RATE}", "-c", "2", str(path), str(tmp_wav)],
            check=True,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
        )
        read_path = tmp_wav

    try:
        wav, sr = sf.read(str(read_path), always_2d=True, dtype="float32")
    finally:
        if tmp_wav is not None:
            tmp_wav.unlink(missing_ok=True)

    if wav.shape[1] == 1:
        wav = np.repeat(wav, 2, axis=1)
    else:
        wav = wav[:, :2]
    if sr != SAMPLE_RATE:
        new_len = int(len(wav) * SAMPLE_RATE / sr)
        x_old = np.linspace(0, 1, len(wav))
        x_new = np.linspace(0, 1, new_len)
        wav = np.column_stack([np.interp(x_new, x_old, wav[:, 0]), np.interp(x_new, x_old, wav[:, 1])]).astype(np.float32)

    if max_seconds is not None:
        wav = wav[: int(max_seconds * SAMPLE_RATE)]
    return wav.T.astype(np.float32)


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        while chunk := f.read(65536):
            h.update(chunk)
    return h.hexdigest()


def verify_parity(core_model: nn.Module, variant_paths: Dict[str, Path], real_audio_path: Path = None) -> Dict[str, dict]:
    import onnxruntime as ort

    rng = np.random.default_rng(42)
    rand_mix = (rng.standard_normal((1, 2, SEGMENT_SAMPLES)).astype(np.float32) * 0.15)
    inputs = [("random", rand_mix)]
    if real_audio_path is not None and real_audio_path.exists():
        real = load_audio_44k_stereo(real_audio_path, max_seconds=SEGMENT_SECONDS)
        padded = np.zeros((1, 2, SEGMENT_SAMPLES), dtype=np.float32)
        n = min(SEGMENT_SAMPLES, real.shape[1])
        padded[0, :, :n] = real[:, :n]
        inputs.append(("real_audio", padded))

    parity = {}
    with torch.no_grad():
        refs = {label: core_model(torch.from_numpy(arr)).numpy() for label, arr in inputs}

    for tier, onnx_path in variant_paths.items():
        sess = ort.InferenceSession(str(onnx_path), providers=["CPUExecutionProvider"])
        tier_res = {}
        for label, arr in inputs:
            est = run_onnx_segment(sess, arr)
            if not np.all(np.isfinite(est)):
                raise RuntimeError(f"Parity check failed: {onnx_path.name} produced NaN/Inf on {label}")
            diff = np.abs(refs[label] - est)
            max_diff = float(np.max(diff))
            rms_diff = float(np.sqrt(np.mean(diff ** 2)))
            tier_res[label] = {"max_abs_diff": max_diff, "rms_diff": rms_diff}
            print(f"    [Parity {onnx_path.name} on {label}] max_abs_diff={max_diff:.6f}  rms_diff={rms_diff:.6f}")
        parity[tier] = tier_res
    return parity


def convert_weights_to_fp16_safe(model_fp32):
    """
    Halves ONNX file size safely without introducing Transformer/LayerNorm FP16 NaN instability:
    stores all float32 weight initializers (>= 256 elements) as FLOAT16 tensors and prepends
    Cast(FLOAT16 -> FLOAT) nodes at the initializer inputs while preserving FP32 graph compute.
    """
    import onnx
    from onnx import TensorProto, helper, numpy_helper

    graph = model_fp32.graph
    cast_nodes = []
    # Also ensure graph inputs aren't shadowed by initializer names
    graph_input_names = {inp.name for inp in graph.input}

    for idx, init in enumerate(list(graph.initializer)):
        if init.data_type != TensorProto.FLOAT or init.name in graph_input_names:
            continue
        arr = numpy_helper.to_array(init)
        if arr.size < 256 or not np.all(np.isfinite(arr)):
            continue
        # Only convert when dynamic range fits safely in float16 without clamping
        max_abs = float(np.max(np.abs(arr))) if arr.size > 0 else 0.0
        if max_abs > 60000.0:
            continue
        arr_f16 = arr.astype(np.float16)
        orig_name = init.name
        f16_name = f"{orig_name}__fp16_weight"
        new_init = numpy_helper.from_array(arr_f16, name=f16_name)
        graph.initializer.remove(init)
        graph.initializer.append(new_init)
        cast_nodes.append(
            helper.make_node(
                "Cast",
                inputs=[f16_name],
                outputs=[orig_name],
                name=f"fp16_weight_cast_{idx}",
                to=TensorProto.FLOAT,
            )
        )

    existing_nodes = list(graph.node)
    del graph.node[:]
    graph.node.extend(cast_nodes)
    graph.node.extend(existing_nodes)
    return model_fp32


def export_model(model_name: str, out_dir: Path, real_audio_path: Path = None, opset: int = 17) -> Dict[str, dict]:
    import onnx
    from demucs.pretrained import get_model
    from onnxruntime.quantization import QuantType, quantize_dynamic

    out_dir.mkdir(parents=True, exist_ok=True)
    bag = get_model(model_name)
    core = bag.models[0] if hasattr(bag, "models") and len(bag.models) >= 1 else bag
    core.eval().cpu()

    wrapper = HTDemucsCoreOnnx(core).eval()
    dummy_mix = torch.zeros(1, 2, SEGMENT_SAMPLES, dtype=torch.float32)
    dummy_spec = compute_demucs_stft(dummy_mix)

    fp32_path = out_dir / f"{model_name}_fp32.onnx"
    fp16_path = out_dir / f"{model_name}_fp16.onnx"
    int8_path = out_dir / f"{model_name}_int8.onnx"

    print(f"[{model_name}] Exporting external-STFT FP32 ONNX -> {fp32_path} ...")
    if not fp32_path.exists():
        torch.onnx.export(
            wrapper,
            (dummy_mix, dummy_spec),
            str(fp32_path),
            input_names=["mix", "spec"],
            output_names=["out_spec", "out_time"],
            opset_version=opset,
            do_constant_folding=True,
        )
    else:
        print(f"  Using existing {fp32_path.name}")

    print(f"[{model_name}] Converting weights safely to FP16 -> {fp16_path} ...")
    model_fp32 = onnx.load(str(fp32_path))
    model_fp16 = convert_weights_to_fp16_safe(model_fp32)
    onnx.save(model_fp16, str(fp16_path))

    print(f"[{model_name}] Quantizing Dynamic INT8 -> {int8_path} ...")
    if not int8_path.exists():
        quantize_dynamic(
            model_input=str(fp32_path),
            model_output=str(int8_path),
            weight_type=QuantType.QUInt8,
            op_types_to_quantize=["MatMul", "Gemm"],
        )
    else:
        print(f"  Using existing {int8_path.name}")

    variants = {"fp32": fp32_path, "fp16": fp16_path, "int8": int8_path}
    parity = verify_parity(core, variants, real_audio_path)

    summary = {}
    for label, p in variants.items():
        summary[label] = {
            "file": p.name,
            "bytes": p.stat().st_size,
            "sha256": sha256_file(p),
            "sources": list(core.sources),
            "parity": parity[label],
        }
        print(f"  {p.name}: {p.stat().st_size / (1024*1024):.2f} MB  sha256={summary[label]['sha256']}")
    return summary


def si_sdr(est: np.ndarray, ref: np.ndarray) -> float:
    ref_z = ref - np.mean(ref)
    est_z = est - np.mean(est)
    ref_energy = np.sum(ref_z ** 2) + 1e-9
    proj = (np.sum(est_z * ref_z) / ref_energy) * ref_z
    noise = est_z - proj
    return float(10.0 * np.log10((np.sum(proj ** 2) + 1e-9) / (np.sum(noise ** 2) + 1e-9)))


def residual_rms_ratio(stems: np.ndarray, mix: np.ndarray) -> float:
    diff = mix - np.sum(stems, axis=0)
    return float(np.sqrt(np.mean(diff ** 2)) / (np.sqrt(np.mean(mix ** 2)) + 1e-9))


def bleed_db(stem_leak_source: np.ndarray, target_stem: np.ndarray) -> float:
    proj = np.abs(np.sum(target_stem * stem_leak_source)) / (np.sum(stem_leak_source ** 2) + 1e-9)
    return float(20.0 * np.log10(max(proj, 1e-6)))


def run_onnx_ola(session, audio_lr: np.ndarray, seg_samples: int = SEGMENT_SAMPLES) -> np.ndarray:
    total_frames = audio_lr.shape[1]
    overlap = int(seg_samples * 0.25)
    stride = seg_samples - overlap
    half = seg_samples // 2
    weight = np.array(
        [(n + 1) / half if n < half else (seg_samples - n) / (seg_samples - half) for n in range(seg_samples)],
        dtype=np.float32,
    )

    out_acc = None
    w_sum = np.zeros(total_frames, dtype=np.float32)

    offset = 0
    while offset < total_frames:
        valid = min(seg_samples, total_frames - offset)
        pad_left = (seg_samples - valid) // 2
        chunk = np.zeros((1, 2, seg_samples), dtype=np.float32)
        chunk[0, :, pad_left:pad_left + valid] = audio_lr[:, offset:offset + valid]
        stems = run_onnx_segment(session, chunk)[0, :, :, pad_left:pad_left + valid]  # center_trim
        if out_acc is None:
            out_acc = np.zeros((stems.shape[0], 2, total_frames), dtype=np.float32)
        for s in range(stems.shape[0]):
            out_acc[s, :, offset:offset + valid] += stems[s, :, :valid] * weight[:valid]
        w_sum[offset:offset + valid] += weight[:valid]
        offset += stride

    out_acc /= np.maximum(w_sum[None, None, :], 1e-6)
    return out_acc


def compare_fp32_fp16_int8(tracks_dir: Path, models_dir: Path, model_name: str = "htdemucs_6s"):
    import onnxruntime as ort
    from demucs.apply import apply_model
    from demucs.pretrained import get_model

    track_files = sorted(
        [p for p in tracks_dir.iterdir() if p.suffix.lower() in {".wav", ".flac", ".mp3", ".m4a"}]
    )
    assert len(track_files) >= 1, f"No tracks in {tracks_dir}"

    bag = get_model(model_name)
    core = bag.models[0] if hasattr(bag, "models") else bag
    core.eval().cpu()
    sources = list(core.sources)

    fp32_sess = ort.InferenceSession(str(models_dir / f"{model_name}_fp32.onnx"), providers=["CPUExecutionProvider"])
    fp16_sess = ort.InferenceSession(str(models_dir / f"{model_name}_fp16.onnx"), providers=["CPUExecutionProvider"])
    int8_sess = ort.InferenceSession(str(models_dir / f"{model_name}_int8.onnx"), providers=["CPUExecutionProvider"])

    voc_i = sources.index("vocals")
    drm_i = sources.index("drums")
    bas_i = sources.index("bass")
    oth_i = sources.index("other")

    print(f"\nBenchmarking {model_name} across {len(track_files)} tracks ({sources}):")
    print("| Track | Tier | Vocals SDR | Drums SDR | Bass SDR | Other SDR | Res RMS | Voc->Oth Bleed |")
    print("|---|---|---:|---:|---:|---:|---:|---:|")

    for tf in track_files:
        mix = load_audio_44k_stereo(tf, max_seconds=20.0)
        with torch.no_grad():
            ref = apply_model(core, torch.from_numpy(mix[None, ...]), shifts=0, overlap=0.25, progress=False)[0].numpy()

        for tier, sess in [("FP32", fp32_sess), ("FP16", fp16_sess), ("INT8", int8_sess)]:
            est = run_onnx_ola(sess, mix)
            v_sdr = si_sdr(est[voc_i], ref[voc_i])
            d_sdr = si_sdr(est[drm_i], ref[drm_i])
            b_sdr = si_sdr(est[bas_i], ref[bas_i])
            o_sdr = si_sdr(est[oth_i], ref[oth_i])
            res = residual_rms_ratio(est, mix) * 100.0
            bleed = bleed_db(ref[voc_i], est[oth_i])
            print(
                f"| {tf.name[:24]} | {tier} | {v_sdr:.2f} dB | {d_sdr:.2f} dB | {b_sdr:.2f} dB | {o_sdr:.2f} dB | {res:.2f}% | {bleed:.2f} dB |"
            )


def separate_full_track(track_path: Path, model_path: Path, model_name: str, out_dir: Path):
    import onnxruntime as ort
    from demucs.pretrained import get_model

    bag = get_model(model_name)
    core = bag.models[0] if hasattr(bag, "models") else bag
    sources = list(core.sources)

    mix = load_audio_44k_stereo(track_path)
    sess = ort.InferenceSession(str(model_path), providers=["CPUExecutionProvider"])
    est = run_onnx_ola(sess, mix)
    raw_res = residual_rms_ratio(est, mix)

    # Fold residual into 'other' if > 2%
    oth_i = sources.index("other")
    folded = raw_res > 0.02
    if folded:
        est[oth_i] += mix - np.sum(est, axis=0)
    post_res = residual_rms_ratio(est, mix)

    out_dir.mkdir(parents=True, exist_ok=True)
    for i, name in enumerate(sources):
        sf.write(str(out_dir / f"{name}.wav"), est[i].T, SAMPLE_RATE, subtype="PCM_16")
    sf.write(str(out_dir / "original_44k.wav"), mix.T, SAMPLE_RATE, subtype="PCM_16")

    print(f"Separated {track_path.name} ({mix.shape[1]/SAMPLE_RATE:.1f}s) -> {out_dir}")
    print(f"  sources={sources}, raw_residual={raw_res*100:.4f}%, folded={folded}, post_residual={post_res*100:.4f}%")


def main():
    parser = argparse.ArgumentParser()
    sub = parser.add_subparsers(dest="cmd", required=True)

    ex = sub.add_parser("export")
    ex.add_argument("--out-dir", type=Path, default=Path("dist/models"))
    ex.add_argument("--sample-track", type=Path, default=None)

    cp = sub.add_parser("compare")
    cp.add_argument("--tracks-dir", type=Path, required=True)
    cp.add_argument("--models-dir", type=Path, default=Path("dist/models"))
    cp.add_argument("--model", default="htdemucs_6s")

    sep = sub.add_parser("separate")
    sep.add_argument("--track", type=Path, required=True)
    sep.add_argument("--model-file", type=Path, required=True)
    sep.add_argument("--model-name", default="htdemucs_6s")
    sep.add_argument("--out-dir", type=Path, required=True)

    args = parser.parse_args()
    if args.cmd == "export":
        manifest = {
            "htdemucs_6s": export_model("htdemucs_6s", args.out_dir, args.sample_track),
            "htdemucs": export_model("htdemucs", args.out_dir, args.sample_track),
        }
        (args.out_dir / "manifest.json").write_text(json.dumps(manifest, indent=2))
        print(f"Wrote checksums + parity manifest -> {args.out_dir / 'manifest.json'}")
    elif args.cmd == "compare":
        compare_fp32_fp16_int8(args.tracks_dir, args.models_dir, args.model)
    elif args.cmd == "separate":
        separate_full_track(args.track, args.model_file, args.model_name, args.out_dir)


if __name__ == "__main__":
    main()

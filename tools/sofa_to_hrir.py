#!/usr/bin/env python3
"""
Convert AES69 SOFA (SimpleFreeFieldHRIR) files (MIT KEMAR, SADIE II D1, etc.) into
compact, swappable Rivara `.hrir` binary packs for runtime partitioned-FFT binaural rendering.

Coordinate normalization inside output `.hrir`:
  - Sample rate: resampled cleanly to 48,000 Hz (48000 / sr via polyphase rational filtering).
  - Taps: 128 or 256 taps (onset-aligned preserving true interaural ITD while stripping idle leading silence).
  - Angles: Rivara convention (`azimuthDeg` in [-180, +180] where 0 = front, +90 = right ear, -90 = left ear,
            +/-180 = rear; `elevationDeg` in [-90, +90] where +90 = zenith/overhead).
  - Gain: Normalized so a 0 deg front, 0 deg elevation source has ~0 dB mono RMS unity gain.

Binary Format ("RHRF" v1, little-endian):
  - char[4] magic = "RHRF"
  - int32   version = 1
  - int32   sampleRate (48000)
  - int32   taps (256 or 128)
  - int32   count (number of spherical positions M)
  - Repeat M times:
      float32 azimuthDeg
      float32 elevationDeg
      float32[taps] irLeft
      float32[taps] irRight

Usage:
  python3 tools/sofa_to_hrir.py dist/sofa/mit_kemar_normal_pinna.sofa core/src/main/resources/hrtf/mit_kemar_256.hrir --taps 256 --sr 48000
  python3 tools/sofa_to_hrir.py dist/sofa/sadie_d1_48k_256tap.sofa core/src/main/resources/hrtf/sadie_d1_256.hrir --taps 256 --sr 48000 --max-points 420
"""

import argparse
import math
import struct
from fractions import Fraction
from pathlib import Path

import h5py
import numpy as np
from scipy.signal import resample_poly


def wrap_az(az: float) -> float:
    a = (az + 180.0) % 360.0 - 180.0
    return a


def normalize_sofa_angles(pos: np.ndarray, ir: np.ndarray) -> np.ndarray:
    """Detect whether +90 in SOFA points left (standard AES69 CCW) and convert to Rivara CW (+90 = right)."""
    # Find position closest to az=+90, el=0
    dist_90 = np.abs(((pos[:, 0] - 90.0 + 180.0) % 360.0) - 180.0) + np.abs(pos[:, 1])
    idx = int(np.argmin(dist_90))
    l_rms = float(np.sqrt(np.mean(ir[idx, 0] ** 2)))
    r_rms = float(np.sqrt(np.mean(ir[idx, 1] ** 2)))
    ccw = l_rms > r_rms  # In CCW AES69, +90 deg is left ear (louder Left channel)
    out = np.empty((len(pos), 2), dtype=np.float32)
    for i in range(len(pos)):
        az = float(pos[i, 0])
        el = float(pos[i, 1])
        out[i, 0] = wrap_az(-az if ccw else az)
        out[i, 1] = max(-90.0, min(90.0, el))
    return out


def resample_and_window_ir(ir: np.ndarray, src_sr: int, dst_sr: int, taps: int) -> np.ndarray:
    # ir shape: [M, 2, T]
    if src_sr != dst_sr:
        frac = Fraction(dst_sr, src_sr).limit_denominator(500)
        ir = resample_poly(ir, frac.numerator, frac.denominator, axis=-1).astype(np.float32)
    else:
        ir = ir.astype(np.float32)

    cur_len = ir.shape[-1]
    # Strip global shared leading silence safely while keeping >= 12 pre-peak samples + full interaural ITD
    abs_max_per_sample = np.max(np.abs(ir), axis=(0, 1))
    peak_global = float(np.max(abs_max_per_sample))
    active_indices = np.where(abs_max_per_sample > peak_global * 0.015)[0]
    first_active = int(active_indices[0]) if len(active_indices) > 0 else 0
    start = max(0, first_active - 12)

    out = np.zeros((ir.shape[0], 2, taps), dtype=np.float32)
    avail = min(taps, cur_len - start)
    out[:, :, :avail] = ir[:, :, start: start + avail]

    # Gentle 16-sample raised-cosine fade-out tail to eliminate end truncation clicks
    tail = min(16, taps // 8)
    fade = 0.5 * (1.0 + np.cos(np.pi * np.arange(tail, dtype=np.float32) / tail))
    out[:, :, -tail:] *= fade[None, None, :]
    return out


def apply_diffuse_field_eq(ir: np.ndarray, reg_eps: float = 0.05) -> np.ndarray:
    """
    Minimum-phase Diffuse-Field Equalization (DFE) for headphone binaural rendering.

    Free-field KEMAR HRIRs include the physical ear-canal/speaker transducer resonance (+7 to +14 dB at
    2-4 kHz vs bass). Dividing by the spherical RMS spectrum (regularized to avoid extreme boosting
    of deep pinna nulls) yields a flat ~0 dB average tonal balance over headphones while preserving
    100% of directional ITD, ILD, and elevation/front-back spectral cues.
    """
    taps = ir.shape[-1]
    nfft = max(2048, taps * 8)
    H = np.fft.rfft(ir, n=nfft, axis=-1)
    # Spherical RMS power spectrum across all directions & both ears
    diffuse_rms = np.sqrt(np.mean(np.abs(H) ** 2, axis=(0, 1)) + 1e-12)
    # Smooth slightly in frequency (3-bin triangular) to remove narrow variance
    smooth = np.convolve(diffuse_rms, np.array([0.25, 0.5, 0.25]), mode="same")
    # Preserve original average energy level and allow full sub-200 Hz transducer rolloff compensation
    ref = float(np.mean(smooth[(len(smooth) // 20):(len(smooth) // 2)]))
    target_inv = ref / np.maximum(smooth, ref * reg_eps)
    target_inv = np.clip(target_inv, 0.25, 8.0)

    # Reconstruct minimum-phase inverse filter via real cepstrum so onset ITD is never shifted earlier
    full_mag = np.concatenate([target_inv, target_inv[-2:0:-1]])
    log_mag = np.log(np.maximum(full_mag, 1e-6))
    cep = np.fft.ifft(log_mag).real
    win = np.zeros_like(cep)
    win[0] = 1.0
    win[1 : nfft // 2] = 2.0
    win[nfft // 2] = 1.0
    min_phase_spec = np.exp(np.fft.fft(cep * win))[: len(target_inv)]

    H_eq = H * min_phase_spec[None, None, :]
    out = np.fft.irfft(H_eq, n=nfft, axis=-1)[:, :, :taps].astype(np.float32)

    tail = min(16, taps // 8)
    fade = 0.5 * (1.0 + np.cos(np.pi * np.arange(tail, dtype=np.float32) / tail))
    out[:, :, -tail:] *= fade[None, None, :]
    return out


def subsample_spherical(angles: np.ndarray, ir: np.ndarray, max_points: int):
    if max_points <= 0 or len(angles) <= max_points:
        return angles, ir
    # Quantize to 15-deg azimuth x 10-deg elevation buckets, keeping representative point closest to bucket center
    buckets = {}
    for i, (az, el) in enumerate(angles):
        baz = round(az / 15.0) * 15.0
        bel = round(el / 10.0) * 10.0
        key = (baz, bel)
        err = (az - baz) ** 2 + (el - bel) ** 2
        if key not in buckets or err < buckets[key][0]:
            buckets[key] = (err, i)
    chosen = sorted([v[1] for v in buckets.values()])
    return angles[chosen], ir[chosen]


def convert_sofa(sofa_path: Path, out_path: Path, target_sr: int, taps: int, max_points: int):
    with h5py.File(str(sofa_path), "r") as f:
        ir = f["Data.IR"][:]
        pos = f["SourcePosition"][:]
        sr_arr = f["Data.SamplingRate"][:]
        src_sr = int(round(float(sr_arr[0])))

    angles = normalize_sofa_angles(pos, ir)
    ir_proc = resample_and_window_ir(ir, src_sr, target_sr, taps)
    ir_proc = apply_diffuse_field_eq(ir_proc)
    angles, ir_proc = subsample_spherical(angles, ir_proc, max_points)

    # Normalize overall dataset gain using point closest to front center (0, 0)
    front_dist = np.abs(angles[:, 0]) + np.abs(angles[:, 1])
    f_idx = int(np.argmin(front_dist))
    front_l_energy = float(np.sum(ir_proc[f_idx, 0] ** 2))
    front_r_energy = float(np.sum(ir_proc[f_idx, 1] ** 2))
    ref_rms = math.sqrt(max(1e-8, 0.5 * (front_l_energy + front_r_energy)))
    ir_proc = (ir_proc / ref_rms).astype(np.float32)

    out_path.parent.mkdir(parents=True, exist_ok=True)
    with out_path.open("wb") as out:
        out.write(b"RHRF")
        out.write(struct.pack("<iiii", 1, target_sr, taps, len(angles)))
        for i in range(len(angles)):
            out.write(struct.pack("<ff", float(angles[i, 0]), float(angles[i, 1])))
            out.write(ir_proc[i, 0].tobytes())
            out.write(ir_proc[i, 1].tobytes())

    print(
        f"Converted {sofa_path.name} ({src_sr}Hz -> {target_sr}Hz, {taps} taps, {len(angles)} positions) "
        f"-> {out_path} ({out_path.stat().st_size / 1024:.1f} KB)"
    )


def main():
    p = argparse.ArgumentParser()
    p.add_argument("sofa", type=Path)
    p.add_argument("output", type=Path)
    p.add_argument("--taps", type=int, default=256)
    p.add_argument("--sr", type=int, default=48000)
    p.add_argument("--max-points", type=int, default=750)
    args = p.parse_args()
    convert_sofa(args.sofa, args.output, args.sr, args.taps, args.max_points)


if __name__ == "__main__":
    main()

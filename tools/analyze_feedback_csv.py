#!/usr/bin/env python3
"""
Summarize Rivara M4 listening-harness CSV markers (`director_feedback_log.csv`) and identify which
PerceptualConfig constants & HRIR conditioning settings correlate with "hurt" feedback.

Usage:
  python3 tools/analyze_feedback_csv.py path/to/director_feedback_log.csv
"""

import argparse
import csv
import json
import math
from collections import defaultdict
from pathlib import Path
from typing import Any, Dict, List


def pearson_r(xs: List[float], ys: List[float]) -> float:
    n = len(xs)
    if n < 3:
        return 0.0
    mx = sum(xs) / n
    my = sum(ys) / n
    num = sum((x - mx) * (y - my) for x, y in zip(xs, ys))
    dx = sum((x - mx) ** 2 for x in xs)
    dy = sum((y - my) ** 2 for y in ys)
    den = math.sqrt(dx * dy)
    return num / den if den > 1e-9 else 0.0


def parse_bool(v: str) -> float:
    return 1.0 if str(v).strip().lower() in {"true", "1", "yes"} else 0.0


def summarize(csv_path: Path):
    rows: List[Dict[str, str]] = []
    with csv_path.open("r", encoding="utf-8", newline="") as f:
        for r in csv.DictReader(f):
            rows.append(r)

    if not rows:
        print(f"No feedback rows found in {csv_path}.")
        return

    hurt_y = [1.0 if r.get("rating", "").strip().lower() == "hurt" else 0.0 for r in rows]
    total_hurt = int(sum(hurt_y))
    print(f"=== Rivara Feedback Summary ({len(rows)} markers: {total_hurt} hurt, {len(rows) - total_hurt} great) ===")

    # Categorical hurt rate breakdown
    for col in ["spatial_mode", "hrtf_pack_id", "itd_clamp_enabled", "hf_phase_align_enabled", "comfort_cap", "section"]:
        groups = defaultdict(list)
        for r, y in zip(rows, hurt_y):
            groups[r.get(col, "?") or "?"].append(y)
        print(f"\nBy {col}:")
        for k, ys in sorted(groups.items()):
            rate = (sum(ys) / len(ys)) * 100.0
            print(f"  {k:24s}: {int(sum(ys)):3d}/{len(ys):3d} hurt ({rate:5.1f}%)")

    # Feature correlations with hurt=1
    feat_vectors: Dict[str, List[float]] = defaultdict(list)
    for r in rows:
        feat_vectors["raw_hrir_mode (unclamped)"].append(
            1.0 if parse_bool(r.get("itd_clamp_enabled", "true")) == 0.0 else 0.0
        )
        feat_vectors["no_hf_phase_align"].append(
            1.0 if parse_bool(r.get("hf_phase_align_enabled", "true")) == 0.0 else 0.0
        )
        feat_vectors["comfort_cap_off"].append(
            1.0 if parse_bool(r.get("comfort_cap", "true")) == 0.0 else 0.0
        )
        feat_vectors["spatial_intensity"].append(float(r.get("intensity", "1.0") or 1.0))

        kfs: Dict[str, Any] = {}
        try:
            kfs = json.loads(r.get("active_keyframes_json", "{}") or "{}")
        except Exception:
            pass
        max_abs_az = max([abs(float(v.get("azimuthDeg", 0.0))) for v in kfs.values()] + [0.0])
        max_abs_el = max([abs(float(v.get("elevationDeg", 0.0))) for v in kfs.values()] + [0.0])
        max_rev = max([float(v.get("reverbSend", 0.0)) for v in kfs.values()] + [0.0])
        max_gain = max([float(v.get("gainTrimDb", 0.0)) for v in kfs.values()] + [0.0])
        feat_vectors["max_abs_azimuth_deg"].append(max_abs_az)
        feat_vectors["max_abs_elevation_deg"].append(max_abs_el)
        feat_vectors["max_reverb_send"].append(max_rev)
        feat_vectors["max_gain_trim_db"].append(max_gain)

    print("\nPoint-Biserial Correlations with 'hurt' (positive => higher hurt risk):")
    corrs = [(name, pearson_r(vals, hurt_y)) for name, vals in feat_vectors.items()]
    for name, c in sorted(corrs, key=lambda x: abs(x[1]), reverse=True):
        print(f"  {name:28s}: r = {c:+.3f}")

    top_risk = [name for name, c in corrs if c > 0.25]
    if top_risk:
        print(f"\nRecommendation: tighten PerceptualConfig bounds related to {', '.join(top_risk)}.")


def main():
    p = argparse.ArgumentParser()
    p.add_argument("csv_file", type=Path)
    args = p.parse_args()
    summarize(args.csv_file)


if __name__ == "__main__":
    main()

#!/usr/bin/env bash
# One-page on-device HT-Demucs 6-stem benchmark helper for Rivara.
# Requires USB debugging (adb) and consent granted + model downloaded in Settings -> 3D Neural Stems.
set -euo pipefail

ADB="${ADB:-$HOME/Library/Android/sdk/platform-tools/adb}"
PKG="com.example.musicapp"

echo "=== Rivara On-Device Neural Stem Benchmark ==="
if ! "$ADB" get-state >/dev/null 2>&1; then
  echo "No Android device detected over adb."
  echo "Option A: Connect your phone with USB Debugging on and re-run this script."
  echo "Option B (no USB): Open Rivara -> Settings -> '3D Neural Stems & Attributions' -> tap 'Run On-Device Sample Benchmark' -> 'Copy Report'."
  exit 1
fi

"$ADB" logcat -c
echo "Device connected: $("$ADB" shell getprop ro.product.model | tr -d '\r') (Android $("$ADB" shell getprop ro.build.version.release | tr -d '\r'))"
echo "Launching Settings deep-link (if available) or tap: Settings -> 3D Neural Stems -> Run On-Device Sample Benchmark"
"$ADB" shell am start -n "$PKG/.MainActivity" >/dev/null 2>&1 || true

echo "Streaming benchmark telemetry & thermal/RAM snapshots (Ctrl+C to stop)..."
while true; do
  TS="$(date '+%H:%M:%S')"
  PID="$("$ADB" shell pidof -s "$PKG" 2>/dev/null | tr -d '\r' || true)"
  THERMAL="$("$ADB" shell dumpsys thermalservice 2>/dev/null | grep -m1 -E "Current thermal|Status:" | tr -d '\r' || echo "thermal:n/a")"
  PSS_KB="n/a"
  if [[ -n "$PID" ]]; then
    PSS_KB="$("$ADB" shell dumpsys meminfo "$PID" 2>/dev/null | awk '/TOTAL PSS:/ {print $3; exit}' | tr -d '\r' || echo "n/a")"
  fi
  echo "[$TS] pid=${PID:-stopped} pss_kb=$PSS_KB | $THERMAL"
  "$ADB" logcat -d -s RivaraStemBench:I StageBinauralBench:I | tail -n 10
  sleep 2
done

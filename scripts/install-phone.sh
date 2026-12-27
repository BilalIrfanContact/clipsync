#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
APK="$ROOT/android/app/build/outputs/apk/debug/app-debug.apk"
CONFIG="$HOME/.config/clipsync/config.json"

if [ ! -f "$APK" ]; then
  echo "APK not found at $APK. Build it first:"
  echo "  cd $ROOT/android && ./gradlew assembleDebug"
  exit 1
fi

if ! adb get-state >/dev/null 2>&1; then
  echo "No Android device detected via adb. Connect your Pixel 7a via USB (or Wireless ADB) and authorize USB debugging."
  exit 1
fi

TS_IP="$(tailscale ip -4 | head -n 1)"
TOKEN="$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["token"])' "$CONFIG")"

echo "==> Installing ClipSync APK to Pixel 7a..."
adb install -r "$APK"

echo "==> Pre-configuring host ($TS_IP:8765) and token on Pixel 7a..."
adb shell am start -n dev.biloo.clipsync/.MainActivity \
  --es host "${TS_IP}:8765" \
  --es token "$TOKEN" \
  --ez autostart true

echo "==> Done! Open ClipSync on your Pixel and tap 'Grant Shizuku Permission'."

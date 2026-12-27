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
  echo "No Android device detected via adb. Connect your phone via USB (or Wireless ADB) and authorize USB debugging."
  exit 1
fi

TS_IP="$(tailscale ip -4 | head -n 1)"
TOKEN="$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["token"])' "$CONFIG")"

echo "==> Installing ClipSync APK to Android..."
adb install -r "$APK"

echo "==> Granting runtime permissions (notifications + screenshots)..."
adb shell pm grant dev.biloo.clipsync android.permission.POST_NOTIFICATIONS 2>/dev/null || true
adb shell pm grant dev.biloo.clipsync android.permission.READ_MEDIA_IMAGES 2>/dev/null || true

echo "==> Pre-configuring host ($TS_IP:8765) and token on Android..."
adb shell am start -W -S -n dev.biloo.clipsync/.MainActivity \
  --es host "${TS_IP}:8765" \
  --es token "$TOKEN" \
  --ez autostart true

echo "==> Done! Open ClipSync on your Android device and tap 'Grant Shizuku Permission'."

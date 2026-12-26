#!/usr/bin/env bash
set -euo pipefail

APK="app/application/build/outputs/apk/debug/application-debug.apk"
if [ ! -f "$APK" ]; then
  echo "ERROR: APK not found at $APK" >&2
  exit 1
fi

adb logcat -c
adb install -r "$APK"
adb shell am start -W -n com.whinechat.app/.MainActivity
sleep 12

CRASHES=$(adb logcat -d -b crash || true)
if echo "$CRASHES" | grep -qE "FATAL EXCEPTION|com\.whinechat\.app"; then
  echo "=== CRASH DETECTED ==="
  echo "$CRASHES"
  exit 1
fi

echo "=== EMULATOR SMOKE: NO CRASHES AFTER 12s ==="
adb shell pidof com.whinechat.app || {
  echo "ERROR: com.whinechat.app is not running!" >&2
  exit 1
}
adb shell dumpsys meminfo com.whinechat.app | head -n 40 || true

#!/usr/bin/env bash
set -euo pipefail

APK="app/application/build/outputs/apk/debug/application-debug.apk"
if [ ! -f "$APK" ]; then
  echo "ERROR: APK not found at $APK" >&2
  exit 1
fi

adb logcat -c
adb install -r "$APK"
adb shell am start -W -n com.whinechat.app/.MainActivity --ez run_self_test true

echo "Waiting up to 45s for on-device NativeCoreSelfTest..."
PASSED=0
for i in $(seq 1 45); do
  LOGS=$(adb logcat -d -s WhineChatSelfTest WhineChatCore || true)
  if echo "$LOGS" | grep -q "WHINECHAT_SELFTEST_FAIL"; then
    echo "=== ON-DEVICE SELFTEST FAILED ==="
    echo "$LOGS"
    exit 1
  fi
  if echo "$LOGS" | grep -q "WHINECHAT_SELFTEST_PASS" && echo "$LOGS" | grep -q "native=true"; then
    echo "$LOGS"
    PASSED=1
    break
  fi
  sleep 1
done

if [ "$PASSED" -ne 1 ]; then
  echo "=== TIMED OUT WAITING FOR SELFTEST PASS / native=true ==="
  echo "--- PID ---"
  adb shell pidof com.whinechat.app || echo "PROCESS DEAD"
  echo "--- SELFTEST & CORE LOGS ---"
  adb logcat -d -s WhineChatSelfTest WhineChatCore AndroidRuntime libc || true
  echo "--- CRASH BUFFER ---"
  adb logcat -d -b crash || true
  exit 1
fi

CRASHES=$(adb logcat -d -b crash || true)
if echo "$CRASHES" | grep -qE "FATAL EXCEPTION|com\.whinechat\.app"; then
  echo "=== CRASH DETECTED ==="
  echo "$CRASHES"
  exit 1
fi

echo "=== EMULATOR SMOKE: SELFTEST PASSED, native=true, waiting 12s for stability ==="
sleep 12
CRASHES=$(adb logcat -d -b crash || true)
if echo "$CRASHES" | grep -qE "FATAL EXCEPTION|OutOfMemoryError|SIGABRT|com\.whinechat\.app"; then
  echo "=== CRASH DETECTED DURING 12s STABILITY WINDOW ==="
  echo "$CRASHES"
  exit 1
fi
echo "=== EMULATOR SMOKE: NO CRASHES AFTER 12s STABILITY WINDOW ==="
adb shell pidof com.whinechat.app || {
  echo "ERROR: com.whinechat.app is not running!" >&2
  exit 1
}
adb shell dumpsys meminfo com.whinechat.app | head -n 40 || true

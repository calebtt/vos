#!/usr/bin/env bash
# Headless Pixel 7 (panther) USB/adb smoke verification for VOS actuator + session APKs.
# Requires no physical screen — only an authorized adb connection over USB.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
ADB="${ADB:-${ANDROID_HOME:-$HOME/Android/Sdk}/platform-tools/adb}"
SERIAL_ARGS=()
if [[ -n "${ANDROID_SERIAL:-}" ]]; then
    SERIAL_ARGS=(-s "$ANDROID_SERIAL")
fi

adb_cmd() {
    "$ADB" "${SERIAL_ARGS[@]}" "$@"
}

echo "==> Checking attached adb device"
DEVICE_LINE="$(adb_cmd devices -l | awk 'NR>1 && $2=="device" {print; exit}')"
if [[ -z "$DEVICE_LINE" ]]; then
    echo "ERROR: No authorized adb device detected. Connect your Pixel 7 over USB and confirm 'adb devices' shows 'device'." >&2
    exit 1
fi
echo "Device: $DEVICE_LINE"
MODEL="$(adb_cmd shell getprop ro.product.model | tr -d '\r')"
CODENAME="$(adb_cmd shell getprop ro.product.device | tr -d '\r')"
SDK="$(adb_cmd shell getprop ro.build.version.sdk | tr -d '\r')"
echo "Model: $MODEL ($CODENAME), API $SDK"

echo "==> Building debug APKs and androidTest APK"
(
    cd "$ROOT"
    ./gradlew :actuator:assembleDebug :session:assembleDebug :actuator:assembleDebugAndroidTest
)

echo "==> Installing session-debug.apk, actuator-debug.apk (two-pass mutual signature grant), and AuthProbe androidTest APK"
# session defines com.vos.permission.ACTUATOR and actuator defines com.vos.permission.SESSION;
# installing session first, then actuator, then refreshing session ensures both mutual signature
# permissions resolve cleanly on a wiped/fresh device.
adb_cmd install -r "$ROOT/session/build/outputs/apk/debug/session-debug.apk"
adb_cmd install -r "$ROOT/actuator/build/outputs/apk/debug/actuator-debug.apk"
adb_cmd install -r "$ROOT/session/build/outputs/apk/debug/session-debug.apk"
adb_cmd install -r "$ROOT/actuator/build/outputs/apk/androidTest/debug/actuator-debug-androidTest.apk"

echo "==> Running M1-AUTH-01 Binder signature probe (AuthProbe) on device"
adb_cmd logcat -c
adb_cmd shell am instrument -w com.vos.actuator.test/com.vos.eval.auth.AuthProbe

echo "==> Running live Android framework adapter probe (ActuatorAdapterProbe)"
ADAPTER_OUT="$(adb_cmd shell am instrument -w -r -e probe adapters com.vos.actuator.test/com.vos.eval.auth.AuthProbe | tr -d '\r')"
echo "$ADAPTER_OUT"
if ! grep -q "INSTRUMENTATION_RESULT: pass=true" <<<"$ADAPTER_OUT"; then
    echo "ERROR: ActuatorAdapterProbe failed!" >&2
    exit 1
fi

echo "==> Verifying zero fatal crashes in actuator/session startup"
if adb_cmd logcat -d | grep -E "FATAL EXCEPTION.*(com\.vos\.actuator|com\.vos\.session)"; then
    echo "ERROR: Fatal exception detected in VOS process!" >&2
    exit 1
fi

echo "==> Checking device thermal & keyguard state (headless-safe diagnostics)"
adb_cmd shell dumpsys thermalservice | head -n 20 || true
adb_cmd shell dumpsys window policy | grep -E "isStatusBarKeyguard|showing=" | head -n 5 || true

echo "==> Checking live actuator JSONL audit file via run-as"
adb_cmd shell "run-as com.vos.actuator ls -la files/ files/audit/ 2>/dev/null || true"
adb_cmd shell "run-as com.vos.actuator tail -n 10 files/audit/audit.jsonl 2>/dev/null || true"

echo "==> Headless Pixel 7 smoke check PASSED."

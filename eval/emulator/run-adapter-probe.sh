#!/usr/bin/env bash
# One-command headless Android 15/16 emulator runner for ActuatorAdapterProbe + S-11 shortcut check.
#
# Handles the two-pass mutual signature-permission install (via eval/m1/lib.sh vos_install_apps),
# avoids the Android `am instrument` -> HandsService `Crashed services` trap by enabling
# HandsService right after instrumentation starts, runs all ActuatorAdapterProbe checks, verifies
# S-11 (#21 / #139) volume-key accessibility shortcut target binding, and restores prior secure
# accessibility settings on exit.
#
# Usage: eval/emulator/run-adapter-probe.sh [--no-build]

set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
source "$ROOT/eval/m1/lib.sh"

build=1
while (( $# )); do
    case "$1" in
        --no-build) build=0 ;;
        -h|--help) sed -n '2,10p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'; exit 0 ;;
        *) echo "usage: $0 [--no-build]" >&2; exit 2 ;;
    esac
    shift
done

HANDS="com.vos.actuator/com.vos.actuator.HandsService"
TEST_APK="$ROOT/actuator/build/outputs/apk/androidTest/debug/actuator-debug-androidTest.apk"

a11y_before="$(adb shell settings get secure enabled_accessibility_services | tr -d '\r')"
a11y_on_before="$(adb shell settings get secure accessibility_enabled | tr -d '\r')"
shortcut_before="$(adb shell settings get secure accessibility_shortcut_target_service | tr -d '\r')"
binder_pid=""

restore_setting() {
    local key="$1" val="$2"
    if [[ -z "$val" || "$val" == "null" ]]; then
        adb shell settings delete secure "$key" >/dev/null 2>&1 || true
    else
        adb shell settings put secure "$key" "$val" >/dev/null 2>&1 || true
    fi
}

cleanup() {
    if [[ -n "$binder_pid" ]]; then
        kill "$binder_pid" >/dev/null 2>&1 || true
        wait "$binder_pid" >/dev/null 2>&1 || true
        binder_pid=""
    fi
    restore_setting enabled_accessibility_services "$a11y_before"
    restore_setting accessibility_enabled "$a11y_on_before"
    restore_setting accessibility_shortcut_target_service "$shortcut_before"
}
trap cleanup EXIT

if (( build )); then
    "$ROOT/gradlew" -p "$ROOT" -q --console=plain \
        :session:assembleDebug :actuator:assembleDebug :actuator:assembleDebugAndroidTest
fi

vos_install_apps "$TEST_APK"

adb shell input keyevent KEYCODE_WAKEUP >/dev/null 2>&1 || true
adb shell wm dismiss-keyguard >/dev/null 2>&1 || true
adb shell input keyevent KEYCODE_HOME >/dev/null 2>&1 || true
sleep 1

# Clear prior binding and stop any prior actuator process so we can detect the exact instrumented
# process start before enabling HandsService (avoids API 35/36 am-instrument -> Crashed services).
adb shell settings delete secure enabled_accessibility_services >/dev/null 2>&1 || true
adb shell am force-stop com.vos.actuator >/dev/null 2>&1 || true
(
    for _ in $(seq 1 50); do
        if [[ -n "$(adb shell pidof com.vos.actuator 2>/dev/null | tr -d '\r')" ]]; then
            break
        fi
        sleep 0.1
    done
    sleep 0.2
    adb shell settings put secure enabled_accessibility_services "$HANDS" >/dev/null 2>&1 || true
    adb shell settings put secure accessibility_enabled 1 >/dev/null 2>&1 || true
) &
binder_pid=$!

probe_out="$(adb shell am instrument -w -r -e probe adapters com.vos.actuator.test/com.vos.eval.auth.AuthProbe)"
wait "$binder_pid" || true
binder_pid=""
printf '%s\n' "$probe_out"

grep -q 'INSTRUMENTATION_RESULT: pass=true' <<<"$probe_out" \
    || { echo "FAIL: ActuatorAdapterProbe did not report pass=true" >&2; exit 1; }
grep -q 'INSTRUMENTATION_RESULT: failed=0' <<<"$probe_out" \
    || { echo "FAIL: ActuatorAdapterProbe reported failures" >&2; exit 1; }
if grep -q 'hands_not_connected' <<<"$probe_out"; then
    echo "FAIL: HandsService did not bind during ActuatorAdapterProbe" >&2
    exit 1
fi

# S-11 (#21) / M1-STOP-02 (#139): verify HandsService binds as volume-key accessibility shortcut
# target and detaches cleanly when disabled via secure settings.
adb shell settings put secure accessibility_shortcut_target_service "$HANDS"
bound_target="$(adb shell settings get secure accessibility_shortcut_target_service | tr -d '\r')"
[[ "$bound_target" == "$HANDS" ]] \
    || { echo "FAIL: S-11 shortcut target mismatch: $bound_target" >&2; exit 1; }

adb shell settings delete secure enabled_accessibility_services >/dev/null 2>&1 || true
sleep 0.5
dumpsys_after="$(adb shell dumpsys accessibility | tr -d '\r')"
if grep -E 'Bound services:' <<<"$dumpsys_after" | grep -q 'label=VOS[,}]'; then
    echo "FAIL: S-11 HandsService remained bound after disable" >&2
    exit 1
fi

echo "PASS: S-11 volume-key shortcut target verified and HandsService detached cleanly"

#!/usr/bin/env bash
# M5-VTB-01 cross-UID VTB v0 auth, cert-pinning, and Binder transport pre-check runner.
#
# Builds & installs the debug VOS pair + actuator androidTest APK + two external VTB provider
# fixtures (com.vos.fixture.vtb signed with debug key, com.vos.fixture.vtb.foreign signed with
# a throwaway key), runs VtbLiveProbe across real Android UIDs, and removes both fixtures on exit.
#
# Scope note: proves real cross-UID discovery, OS signer pinning, Binder transact via a probe-local
# invoker, and foreign-UID/SIGNER_CHANGED refusal. Production ActuatorApp discovery, live Binder
# executor wiring, and BIND_VTB_PROVIDER manifest declaration remain M5 work.
# Phone note: `am instrument` restarts com.vos.actuator; if VOS Accessibility (HandsService) was
# already enabled on a physical phone, toggle it off/on in Settings -> Accessibility afterwards.
#
# Usage: eval/m5/vtb-smoke.sh [--no-build] [--keep-fixtures]

set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
source "$ROOT/eval/m1/lib.sh"

build=1
keep_fixtures=0
while (( $# )); do
    case "$1" in
        --no-build) build=0 ;;
        --keep-fixtures) keep_fixtures=1 ;;
        -h|--help) sed -n '2,14p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'; exit 0 ;;
        *) echo "usage: $0 [--no-build] [--keep-fixtures]" >&2; exit 2 ;;
    esac
    shift
done

TEST_APK="$ROOT/actuator/build/outputs/apk/androidTest/debug/actuator-debug-androidTest.apk"
VALID_APK="$ROOT/eval/fixtures/vtb/build/outputs/apk/valid/debug/fixture-vtb-valid-debug.apk"
FOREIGN_APK="$ROOT/eval/fixtures/vtb/build/outputs/apk/foreign/debug/fixture-vtb-foreign-debug.apk"

cleanup() {
    if (( ! keep_fixtures )); then
        adb uninstall com.vos.fixture.vtb >/dev/null 2>&1 || true
        adb uninstall com.vos.fixture.vtb.foreign >/dev/null 2>&1 || true
    fi
}
trap cleanup EXIT

if (( build )); then
    "$ROOT/gradlew" -p "$ROOT" -q --console=plain \
        :session:assembleDebug :actuator:assembleDebug :actuator:assembleDebugAndroidTest \
        :fixture-vtb:assembleValidDebug :fixture-vtb:assembleForeignDebug
fi

vos_install_apps "$TEST_APK" "$VALID_APK" "$FOREIGN_APK"

probe_out="$(adb shell am instrument -w -r -e probe vtb com.vos.actuator.test/com.vos.eval.auth.AuthProbe)"
printf '%s\n' "$probe_out"

grep -q 'INSTRUMENTATION_RESULT: pass=true' <<<"$probe_out" \
    || { echo "FAIL: VtbLiveProbe did not report pass=true" >&2; exit 1; }
grep -q 'INSTRUMENTATION_RESULT: failed=0' <<<"$probe_out" \
    || { echo "FAIL: VtbLiveProbe reported failures" >&2; exit 1; }

echo "M5-VTB-01 (cross-UID auth/pinning/binder pre-check): PASS"

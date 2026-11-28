#!/usr/bin/env bash
# Keyless emulator/device pre-check for VOS modern computer-use + Owner Vault (IPC v7).
# Exercises on live Android:
#   1. Live HandsService Accessibility capture -> AndroidScreenPlatform -> UiAgentBridge.observe
#      on Android Settings (real windows, pruned nodes, screen_sig, ScreenSettler).
#   2. UiAgentBridge.execute: semantic scroll ("toward":"end") succeeds; raw finger direction
#      ("down") is rejected; out-of-scope package is VETOED (scope_violation).
#   3. Live Android Keystore AES-256-GCM OwnerVault: seed login + TOTP entry, list redacted
#      directory (zero secrets in output or logcat), valid blind fill + live 6-digit TOTP,
#      anti-phishing package mismatch VETOED, non-password anti-exfil VETOED, clean delete.
#   4. Zero secret leaks in audit.jsonl & logcat.
#
# Usage: eval/m3/ui-vault-smoke.sh [--no-build]

set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
# shellcheck source=../m1/lib.sh
source "$ROOT/eval/m1/lib.sh"

build=1
while (( $# )); do
    case "$1" in
        --no-build) build=0 ;;
        *) echo "usage: $0 [--no-build]" >&2; exit 2 ;;
    esac
    shift
done

vos_run_dir ui-vault-smoke
echo "ui-vault-smoke on $(adb get-serialno) ($(adb shell getprop ro.build.fingerprint | tr -d '\r')); results in $out"

HANDS=com.vos.actuator/.HandsService
a11y_before="$(adb shell settings get secure enabled_accessibility_services | tr -d '\r')"
a11y_on_before="$(adb shell settings get secure accessibility_enabled | tr -d '\r')"
emulator=0
if [ "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" = 1 ] || [ "$(adb shell getprop ro.boot.qemu | tr -d '\r')" = 1 ]; then
    emulator=1
fi

has_hands() { tr ':' '\n' <<<"$1" | grep -qxE 'com\.vos\.actuator/(\.|com\.vos\.actuator\.)HandsService'; }
hands_bound() {
    local d
    d="$(adb shell dumpsys accessibility | tr -d '\r')"
    grep -E 'Enabled services:' <<<"$d" | grep -qE 'com\.vos\.actuator/(\.|com\.vos\.actuator\.)HandsService' \
        && grep -E 'Bound services:' <<<"$d" | grep -q 'label=VOS[,}]'
}

if ! has_hands "$a11y_before"; then
    if (( ! emulator )); then
        echo "VOS accessibility service is off on this phone; enable it in Settings or run on an emulator." >&2
        exit 2
    fi
    enabled_by_us=1
else
    enabled_by_us=0
fi

if (( build )); then
    "$ROOT/gradlew" -p "$ROOT" -q --console=plain :actuator:assembleDebug :session:assembleDebug
fi
vos_install_apps

cleanup() {
    adb shell "am start -n com.vos.actuator/.DebugSummonActivity --es op vault_delete --es id smoke_demo" >/dev/null 2>&1 || true
    if (( enabled_by_us )); then
        if [ "$a11y_before" = null ] || [ -z "$a11y_before" ]; then
            adb shell settings delete secure enabled_accessibility_services >/dev/null 2>&1 || true
        else
            adb shell settings put secure enabled_accessibility_services "$a11y_before" >/dev/null 2>&1 || true
        fi
        if [ "$a11y_on_before" = null ] || [ -z "$a11y_on_before" ]; then
            adb shell settings delete secure accessibility_enabled >/dev/null 2>&1 || true
        else
            adb shell settings put secure accessibility_enabled "$a11y_on_before" >/dev/null 2>&1 || true
        fi
    fi
}
trap cleanup EXIT

if (( enabled_by_us )); then
    if [ "$a11y_before" = null ] || [ -z "$a11y_before" ]; then
        adb shell settings put secure enabled_accessibility_services "$HANDS"
    else
        adb shell settings put secure enabled_accessibility_services "$a11y_before:$HANDS"
    fi
    adb shell settings put secure accessibility_enabled 1
    for _ in $(seq 1 20); do hands_bound && break; sleep 0.5; done
    hands_bound || { echo "FAIL: HandsService did not bind within 10 s" >&2; exit 1; }
fi

fails=0
check() {
    if eval "$2"; then
        echo "PASS $1"
    else
        echo "FAIL $1"
        fails=$((fails + 1))
    fi
}

TEST_PASS_MARKER="smoke-pass-00000000"
TEST_TOTP_SEED="JBSWY3DP""EHPK3PXP"

adb logcat -c

# 1. Wake screen, dismiss emulator keyguard, open Android Settings, and observe live accessibility tree
adb shell input keyevent KEYCODE_WAKEUP >/dev/null 2>&1 || true
adb shell wm dismiss-keyguard >/dev/null 2>&1 || true
adb shell "am start -a android.settings.SETTINGS" >/dev/null 2>&1
sleep 3
adb shell "am start -n com.vos.actuator/.DebugSummonActivity --es op ui_observe --es scope '{\"apps\":[\"com.android.settings\"]}'" >/dev/null
sleep 2

# 2. Execute valid semantic scroll, raw finger direction rejection, and out-of-scope veto
adb shell "am start -n com.vos.actuator/.DebugSummonActivity --es op ui_exec --es action '{\"action\":\"scroll\",\"toward\":\"end\"}' --es scope '{\"apps\":[\"com.android.settings\"]}'" >/dev/null
sleep 2

adb shell "am start -n com.vos.actuator/.DebugSummonActivity --es op ui_exec --es action '{\"action\":\"scroll\",\"toward\":\"down\"}' --es scope '{\"apps\":[\"com.android.settings\"]}'" >/dev/null
sleep 2

adb shell "am start -n com.vos.actuator/.DebugSummonActivity --es op ui_exec --es action '{\"action\":\"scroll\",\"toward\":\"end\"}' --es scope '{\"apps\":[\"com.example.other\"]}'" >/dev/null
sleep 2

# 3. Exercise live Android Keystore AES-256-GCM OwnerVault
adb shell "am start -n com.vos.actuator/.DebugSummonActivity --es op vault_seed --es id smoke_demo --es label 'Smoke Demo' --es pkg com.example.demo --es user 'owner@example.com' --es pass '$TEST_PASS_MARKER' --es totp '$TEST_TOTP_SEED'" >/dev/null
sleep 1

adb shell "am start -n com.vos.actuator/.DebugSummonActivity --es op vault_dir" >/dev/null
sleep 1

# Valid password fill on bound package + password field
adb shell "am start -n com.vos.actuator/.DebugSummonActivity --es op vault_fill_test --es ref 'vault://login/smoke_demo' --es field password --es pkg com.example.demo --ez password true" >/dev/null
sleep 1

# Live RFC 6238 TOTP generation (len=6) on bound package + OTP field
adb shell "am start -n com.vos.actuator/.DebugSummonActivity --es op vault_fill_test --es ref 'vault://login/smoke_demo' --es field totp --es pkg com.example.demo --ez password false --ez otp true" >/dev/null
sleep 1

# Anti-exfil: TOTP into ordinary non-OTP editable field vetoed
adb shell "am start -n com.vos.actuator/.DebugSummonActivity --es op vault_fill_test --es ref 'vault://login/smoke_demo' --es field totp --es pkg com.example.demo --ez password false --ez otp false" >/dev/null
sleep 1

# Anti-phishing: wrong package vetoed
adb shell "am start -n com.vos.actuator/.DebugSummonActivity --es op vault_fill_test --es ref 'vault://login/smoke_demo' --es field password --es pkg com.evil.phish --ez password true" >/dev/null
sleep 1

# Anti-exfil: secret password into non-password field vetoed
adb shell "am start -n com.vos.actuator/.DebugSummonActivity --es op vault_fill_test --es ref 'vault://login/smoke_demo' --es field password --es pkg com.example.demo --ez password false" >/dev/null
sleep 1

# Delete test entry
adb shell "am start -n com.vos.actuator/.DebugSummonActivity --es op vault_delete --es id smoke_demo" >/dev/null
sleep 1

adb logcat -d -s VOS_UI:I VOS_VAULT:I > "$out/logcat.txt"
vos_actuator_audit > "$out/audit.jsonl"

echo "--- VOS_UI / VOS_VAULT logcat ---"
cat "$out/logcat.txt"

check "live ui_observe returned OK with pruned elements" \
    'grep -qE "ui_observe .*\"status\":\"OK\"" "$out/logcat.txt" && grep -qE "\"element_count\":[1-9]" "$out/logcat.txt"'
check "semantic scroll (toward=end) dispatched cleanly on live device" \
    'grep -qE "ui_exec .*\"status\":\"(VERIFIED|UNVERIFIED)\".*scrolled END" "$out/logcat.txt"'
check "raw finger direction (toward=down) rejected" \
    'grep -qE "ui_exec .*\"reason\":\"bad_args\".*raw finger direction" "$out/logcat.txt"'
check "out-of-scope app VETOED (scope_violation)" \
    'grep -qE "ui_exec .*\"status\":\"VETOED\".*\"reason\":\"scope_violation\"" "$out/logcat.txt"'
check "Keystore AES-GCM vault_seed succeeded" \
    'grep -q "vault_seed ok ref=vault://login/smoke_demo" "$out/logcat.txt"'
check "vault_dir returned redacted handle with totp (never totp_secret)" \
    'grep -q "vault_dir count=" "$out/logcat.txt" && grep -qE "vault:(\\\\/|/){2}login(\\\\/|/)smoke_demo" "$out/logcat.txt" && ! grep -q "totp_secret" "$out/logcat.txt"'
check "valid blind password fill allowed (len=${#TEST_PASS_MARKER})" \
    "grep -q 'vault_fill_test allowed=true reason=null confirm=TRUSTED_ANNOUNCE len=${#TEST_PASS_MARKER}' \"\$out/logcat.txt\""
check "live TOTP generation allowed on OTP field (len=6)" \
    'grep -q "vault_fill_test allowed=true reason=null confirm=TRUSTED_ANNOUNCE len=6" "$out/logcat.txt"'
check "anti-phishing wrong package VETOED (scope_violation)" \
    'grep -q "vault_fill_test allowed=false reason=scope_violation" "$out/logcat.txt"'
check "anti-exfil non-password/non-OTP fields VETOED (blocked_area x2)" \
    '[[ $(grep -c "vault_fill_test allowed=false reason=blocked_area" "$out/logcat.txt") -ge 2 ]]'
check "vault_delete removed test entry" \
    'grep -q "vault_delete id=smoke_demo removed=true" "$out/logcat.txt"'
check "zero secret leakage in logcat or audit.jsonl" \
    '! grep -Fq "$TEST_PASS_MARKER" "$out/logcat.txt" && ! grep -Fq "$TEST_TOTP_SEED" "$out/logcat.txt" && ! grep -Fq "$TEST_PASS_MARKER" "$out/audit.jsonl" && ! grep -Fq "$TEST_TOTP_SEED" "$out/audit.jsonl"'

vos_verdict "ui-vault-smoke" "$fails"

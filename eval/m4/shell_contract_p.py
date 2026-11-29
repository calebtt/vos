#!/usr/bin/env python3
"""M4-SHELL-nn (#186): Scripted Tier-P Shell Contract verification matrix.

Maps every Tier-P Shell Contract row (1-14 and 18-25 from docs/TARGET-PLAN.md —
excluding Tier-F-only rows 15-17) to its concrete JVM unit tests, instrumentation
checks, and eval scripts, along with each row's priority, device gate, explicit
``tier_p_status`` (``verified_emulator`` | ``jvm_partial`` | ``delayed_until_8a``),
``delayed_until="until_8a"`` SIM-phone comms rule (Rows 6-7; Phone B runs fixture
chat and ``comms.send`` sink only), and Tier-F patch fallback decision links.

Usage:
    python3 eval/m4/shell_contract_p.py [--json]
"""

from __future__ import annotations

import argparse
import json
import sys
from dataclasses import asdict, dataclass
from pathlib import Path
from typing import Sequence

REPO_ROOT = Path(__file__).resolve().parents[2]

# Rows 1-14 and 18-25 (22 rows total; excludes rows 15-17)
EXPECTED_TIER_P_ROWS: tuple[int, ...] = (
    1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14,
    18, 19, 20, 21, 22, 23, 24, 25,
)

VALID_PRIORITIES: frozenset[str] = frozenset({"Must", "Should"})
VALID_DEVICE_GATES: frozenset[str] = frozenset({"any_device", "tier_p_image", "sim_phone"})
VALID_STATUSES: frozenset[str] = frozenset({"verified_emulator", "jvm_partial", "delayed_until_8a"})
VALID_TIER_F_FALLBACKS: frozenset[str] = frozenset({"F1", "F2", "F5", "F6", "F7", "F9"})
SIM_PHONE_ROWS: frozenset[int] = frozenset({6, 7})


@dataclass(frozen=True)
class TierPShellRow:
    row: int
    capability: str
    priority: str  # "Must" | "Should"
    device_gate: str  # "any_device" | "tier_p_image" | "sim_phone"
    tier_p_status: str  # "verified_emulator" | "jvm_partial" | "delayed_until_8a"
    delayed_until: str | None  # None | "until_8a"
    tier_f_fallback: str | None  # None | "F1" | "F2" | "F5" | "F6" | "F7" | "F9"
    automated_refs: tuple[str, ...]
    emulator_verified: bool
    notes: str


TIER_P_MATRIX: tuple[TierPShellRow, ...] = (
    TierPShellRow(
        row=1,
        capability="Summon (RRO fixed assistant role, wake-word after unlock, QS tile, optional power fallback)",
        priority="Must",
        device_gate="tier_p_image",
        tier_p_status="jvm_partial",
        delayed_until=None,
        tier_f_fallback="F9",
        automated_refs=(
            "eval/m1/assistant.sh",
            "actuator/src/test/java/com/vos/actuator/RoleWatchTest.java",
            "actuator/src/test/java/com/vos/actuator/wake/AssistantRoleGuardTest.java",
            "actuator/src/test/java/com/vos/actuator/locked/LockedAndWakePolicyTest.java",
        ),
        emulator_verified=False,
        notes="Tier-S assist summon & RoleWatch verified on emulator; Tier-P RRO fixed role pending Pixel 7 image (F9 fallback).",
    ),
    TierPShellRow(
        row=2,
        capability="Global navigation (home, back, recents, shade, QS, power menu, lock, screenshot, split screen)",
        priority="Must",
        device_gate="any_device",
        tier_p_status="jvm_partial",
        delayed_until=None,
        tier_f_fallback=None,
        automated_refs=(
            "actuator/src/test/java/com/vos/actuator/FastToolsTest.java",
        ),
        emulator_verified=False,
        notes="FastTools.NAV_ACTIONS JVM tests cover back/home/recents/notifications/QS; power menu, lock, screenshot & split-screen device script pending.",
    ),
    TierPShellRow(
        row=3,
        capability="Background activity launch from bound VoiceInteraction/Accessibility service",
        priority="Must",
        device_gate="any_device",
        tier_p_status="jvm_partial",
        delayed_until=None,
        tier_f_fallback=None,
        automated_refs=(
            "actuator/src/test/java/com/vos/actuator/FastToolsTest.java",
        ),
        emulator_verified=False,
        notes="app_open launch logic verified in FastToolsTest; live background-activity-start exemption eval pending.",
    ),
    TierPShellRow(
        row=4,
        capability="Read screen including FLAG_SECURE wireframe masking (0 secure pixel bytes)",
        priority="Must",
        device_gate="any_device",
        tier_p_status="jvm_partial",
        delayed_until=None,
        tier_f_fallback="F5",
        automated_refs=(
            "actuator/src/test/java/com/vos/actuator/ui/FullTreeMarkBuilderTest.java",
            "actuator/src/test/java/com/vos/actuator/ui/UiAgentBridgeTest.java",
        ),
        emulator_verified=False,
        notes="FLAG_SECURE wireframe-only masking & 0 secure pixel bytes verified on JVM; live secure-window capture script pending (F5 on Tier F).",
    ),
    TierPShellRow(
        row=5,
        capability="Input (tap, swipe, type, content-intent scroll, pan, key events)",
        priority="Must",
        device_gate="any_device",
        tier_p_status="verified_emulator",
        delayed_until=None,
        tier_f_fallback="F7",
        automated_refs=(
            "eval/m3/ui-vault-smoke.sh",
            "actuator/src/test/java/com/vos/actuator/ui/UiAgentBridgeTest.java",
            "actuator/src/test/java/com/vos/actuator/ui/UiAgentBridgeScrollVerificationTest.java",
            "actuator/src/test/java/com/vos/actuator/ui/ScrollDisplacementVerifierTest.java",
            "actuator/src/test/java/com/vos/actuator/ui/CoordTransformRotationTest.java",
            "actuator/src/test/java/com/vos/actuator/worklog/TakeoverTenTrialYieldTest.java",
        ),
        emulator_verified=True,
        notes="Live emulator ui-vault-smoke.sh verifies scroll, scope veto & vault fill; JVM verifies dispatch/transforms/<=300ms halt; true INJECT_EVENTS is Should via F7.",
    ),
    TierPShellRow(
        row=6,
        capability="Notifications (read, act, RemoteInput reply, dismiss, snooze)",
        priority="Must",
        device_gate="sim_phone",
        tier_p_status="delayed_until_8a",
        delayed_until="until_8a",
        tier_f_fallback=None,
        automated_refs=(
            "actuator/src/test/java/com/vos/actuator/comms/NotificationCommsTest.java",
        ),
        emulator_verified=False,
        notes="JVM read/reply/dismiss verified (snooze & live fixture chat on Phone B); real SIM reply check delayed until Pixel 8a.",
    ),
    TierPShellRow(
        row=7,
        capability="Calls (who, answer, end, place, speaker via Telecom APIs + MODIFY_PHONE_STATE)",
        priority="Must",
        device_gate="sim_phone",
        tier_p_status="delayed_until_8a",
        delayed_until="until_8a",
        tier_f_fallback=None,
        automated_refs=(
            "ipc/src/test/java/com/vos/ipc/AgentTeamBusTest.java",
            "actuator/src/test/java/com/vos/actuator/locked/LockedAndWakePolicyTest.java",
        ),
        emulator_verified=False,
        notes="JVM comms.call Announcer reroute & locked-device refusal verified (Phone B uses comms.send sink only); real SIM Telecom calls delayed until Pixel 8a.",
    ),
    TierPShellRow(
        row=8,
        capability="Own all audio (authoritative AudioPolicy focus, routing, loopback, PlayerProxy)",
        priority="Must",
        device_gate="tier_p_image",
        tier_p_status="jvm_partial",
        delayed_until=None,
        tier_f_fallback="F6",
        automated_refs=(
            "actuator/src/test/java/com/vos/actuator/AudioPlaneTest.java",
            "actuator/src/test/java/com/vos/actuator/audio/AudioGuardsTest.java",
            "actuator/src/test/java/com/vos/actuator/AudioPlaneGuardsWiringTest.java",
            "actuator/src/test/java/com/vos/actuator/MediaOracleAndEarconsTest.java",
        ),
        emulator_verified=False,
        notes="JVM AudioPlane & guards verified; authoritative priv-app AudioPolicy & PlayerProxy pending Pixel 7 Tier P image (F6 if Graphene blocks).",
    ),
    TierPShellRow(
        row=9,
        capability="Direct-boot minimal plane before first unlock (stop, time, alarms only; CE keys sealed)",
        priority="Must",
        device_gate="any_device",
        tier_p_status="verified_emulator",
        delayed_until=None,
        tier_f_fallback=None,
        automated_refs=(
            "actuator/src/test/java/com/vos/actuator/OfflinePlaneDispatcherTest.java",
            "actuator/src/test/java/com/vos/actuator/TimerFireAndMultiWindowTest.java",
            "actuator/src/androidTest/java/com/vos/actuator/ActuatorAdapterProbe.java",
        ),
        emulator_verified=True,
        notes="DE-storage offline plane & timer re-arm verified live via ActuatorAdapterProbe; cold-boot CE-key sealing before first unlock pending hardware reboot drill.",
    ),
    TierPShellRow(
        row=10,
        capability="Device toggles (silent privileged APIs + WRITE_SECURE_SETTINGS, location default OFF, undo)",
        priority="Should",
        device_gate="tier_p_image",
        tier_p_status="jvm_partial",
        delayed_until=None,
        tier_f_fallback=None,
        automated_refs=(
            "actuator/src/test/java/com/vos/actuator/M2ToolBridgeTest.java",
            "actuator/src/test/java/com/vos/actuator/undo/UndoJournalTest.java",
            "actuator/src/test/java/com/vos/actuator/screen/ScreenControlTest.java",
        ),
        emulator_verified=False,
        notes="JVM reversible brightness/DND/volume toggles & UndoJournal verified; priv-app WRITE_SECURE_SETTINGS & location-default-OFF pending Pixel 7 Tier P.",
    ),
    TierPShellRow(
        row=11,
        capability="Install, update, and uninstall apps (INSTALL_PACKAGES/DELETE_PACKAGES, trusted path)",
        priority="Should",
        device_gate="tier_p_image",
        tier_p_status="jvm_partial",
        delayed_until=None,
        tier_f_fallback=None,
        automated_refs=(
            "actuator/src/test/java/com/vos/actuator/ui/UiSafetyGateAndMemoryTest.java",
            "actuator/src/test/java/com/vos/actuator/TrustedConfirmationBridgeTest.java",
            "actuator/src/test/java/com/vos/actuator/ui/UiBatchCommitOcrTest.java",
        ),
        emulator_verified=False,
        notes="Trusted-path commit confirmation & OCR commit gate verified on JVM; INSTALL_PACKAGES/DELETE_PACKAGES priv-app tests pending Pixel 7 Tier P.",
    ),
    TierPShellRow(
        row=12,
        capability="Stay unlocked while owner is present (TrustAgentService Extend Unlock, S-12)",
        priority="Should",
        device_gate="tier_p_image",
        tier_p_status="jvm_partial",
        delayed_until=None,
        tier_f_fallback=None,
        automated_refs=(
            "actuator/src/test/java/com/vos/actuator/sessionguard/UnlockPresenceLeaseTest.java",
            "actuator/src/test/java/com/vos/actuator/trust/OwnerPresenceTest.java",
        ),
        emulator_verified=False,
        notes="JVM UnlockPresenceLease & OwnerPresence verified; TrustAgentService S-12 probe pending Pixel 7 Tier P.",
    ),
    TierPShellRow(
        row=13,
        capability="Unfakeable acting/generating indicator (TYPE_ACCESSIBILITY_OVERLAY + earcons; F1 fallback)",
        priority="Should",
        device_gate="any_device",
        tier_p_status="verified_emulator",
        delayed_until=None,
        tier_f_fallback="F1",
        automated_refs=(
            "eval/m1/indicator.sh",
            "actuator/src/test/java/com/vos/actuator/IndicatorTest.java",
        ),
        emulator_verified=True,
        notes="Actuator-driven generating/acting indicator verified via eval/m1/indicator.sh & IndicatorTest; F1 SystemUI fallback if imitable on Tier P.",
    ),
    TierPShellRow(
        row=14,
        capability="Unwedgable stop (accessibility shortcut, QS tile, power press; F2 chord fallback)",
        priority="Should",
        device_gate="any_device",
        tier_p_status="jvm_partial",
        delayed_until=None,
        tier_f_fallback="F2",
        automated_refs=(
            "actuator/src/test/java/com/vos/actuator/worklog/TakeoverTenTrialYieldTest.java",
            "actuator/src/test/java/com/vos/actuator/sessionguard/AppAssistStopGuardTest.java",
        ),
        emulator_verified=False,
        notes="JVM <=300ms touch halt & stop guard verified; hardware volume-chord/QS/power unwedgable stop pending Pixel 7 (F2 fallback if >500ms).",
    ),
    TierPShellRow(
        row=18,
        capability="Drive an in-app assistant control (Maps Gemini / mic button via a11y + Path B/C host)",
        priority="Must",
        device_gate="tier_p_image",
        tier_p_status="jvm_partial",
        delayed_until=None,
        tier_f_fallback=None,
        automated_refs=(
            "actuator/src/test/java/com/vos/actuator/sessionguard/AppAssistStopGuardTest.java",
        ),
        emulator_verified=False,
        notes="JVM AppAssistStopGuard abort path verified; live Maps Gemini mic control & Path B/C host pending Pixel 7 Tier P.",
    ),
    TierPShellRow(
        row=19,
        capability="Own duplex audio with target app (UID mix inject + capture on headset; Path A/B/C)",
        priority="Must",
        device_gate="tier_p_image",
        tier_p_status="jvm_partial",
        delayed_until=None,
        tier_f_fallback="F6",
        automated_refs=(
            "actuator/src/test/java/com/vos/actuator/sessionguard/VirtualAudioProbePolicyTest.java",
            "actuator/src/test/java/com/vos/actuator/sessionguard/AppAssistStopGuardTest.java",
        ),
        emulator_verified=False,
        notes="VirtualAudioProbePolicyTest verifies Tier S/P fallback policy & stop guard; live UID-mix inject/capture (S-27/S-28/S-32) pending Pixel 7 Tier P (F6 fallback).",
    ),
    TierPShellRow(
        row=20,
        capability="Files (find, open, read, create, move, copy, share, delete; trusted path for destructive/share)",
        priority="Must",
        device_gate="tier_p_image",
        tier_p_status="jvm_partial",
        delayed_until=None,
        tier_f_fallback=None,
        automated_refs=(
            "actuator/src/test/java/com/vos/actuator/files/FileCatalogTest.java",
            "actuator/src/test/java/com/vos/actuator/files/FileOpsTest.java",
        ),
        emulator_verified=False,
        notes="JVM FileCatalog/FileOps verify search, share & trusted-path delete; create/move/copy/read/open & MANAGE_EXTERNAL_STORAGE pre-grant pending Tier P.",
    ),
    TierPShellRow(
        row=21,
        capability="Live sensor state (GPS/heading/motion/environment query & bounded subscribe; location default OFF)",
        priority="Should",
        device_gate="tier_p_image",
        tier_p_status="jvm_partial",
        delayed_until=None,
        tier_f_fallback=None,
        automated_refs=(
            "actuator/src/test/java/com/vos/actuator/sensors/CameraAndQueryTest.java",
            "actuator/src/test/java/com/vos/actuator/sensors/LocationTimelineFixtureTest.java",
            "actuator/src/test/java/com/vos/actuator/AndroidThermalAndQueryAdapterTest.java",
        ),
        emulator_verified=False,
        notes="JVM query, location-timeline fixture & thermal adapters verified; live GPS/motion/environment SensorManager subscriptions & location-default-OFF pending Tier P.",
    ),
    TierPShellRow(
        row=22,
        capability="Screen power + brightness (wake never unlocks, sleep, keep-awake, timeout, auto-brightness, DEVICE_POWER)",
        priority="Must",
        device_gate="tier_p_image",
        tier_p_status="jvm_partial",
        delayed_until=None,
        tier_f_fallback=None,
        automated_refs=(
            "actuator/src/test/java/com/vos/actuator/screen/ScreenControlTest.java",
            "actuator/src/test/java/com/vos/actuator/locked/LockedAndWakePolicyTest.java",
        ),
        emulator_verified=False,
        notes="JVM ScreenControl & screenWakeNeverUnlocks verified; DEVICE_POWER S-36 probe pending Pixel 7 Tier P.",
    ),
    TierPShellRow(
        row=23,
        capability="Timers, alarms, stopwatch (offline, Doze, USE_EXACT_ALARM, direct-boot reboot re-arm)",
        priority="Must",
        device_gate="tier_p_image",
        tier_p_status="jvm_partial",
        delayed_until=None,
        tier_f_fallback=None,
        automated_refs=(
            "actuator/src/test/java/com/vos/actuator/timer/TimerSchedulerTest.java",
            "actuator/src/test/java/com/vos/actuator/TimerFireAndMultiWindowTest.java",
        ),
        emulator_verified=False,
        notes="JVM TimerScheduler & direct-boot timer re-arm verified; USE_EXACT_ALARM pre-grant & Doze hardware probe pending Pixel 7 Tier P.",
    ),
    TierPShellRow(
        row=24,
        capability="Agent modes: Full / Quiet / Paused in DE storage",
        priority="Must",
        device_gate="any_device",
        tier_p_status="verified_emulator",
        delayed_until=None,
        tier_f_fallback=None,
        automated_refs=(
            "actuator/src/test/java/com/vos/actuator/mode/ModeControllerTest.java",
            "actuator/src/test/java/com/vos/actuator/TimerFireAndMultiWindowTest.java",
            "actuator/src/androidTest/java/com/vos/actuator/ActuatorAdapterProbe.java",
        ),
        emulator_verified=True,
        notes="JVM ModeControllerTest & TimerFireAndMultiWindowTest verify DE persistence, Paused refusal, Quiet silence & timer holding; live ActuatorAdapterProbe verifies ModeController wiring, FULL-mode timer fire & mode_paused veto path.",
    ),
    TierPShellRow(
        row=25,
        capability="Typed chat with agent (chat window, direct reply, shared conversation)",
        priority="Must",
        device_gate="any_device",
        tier_p_status="verified_emulator",
        delayed_until=None,
        tier_f_fallback=None,
        automated_refs=(
            "eval/m1/chat.sh",
            "actuator/src/test/java/com/vos/actuator/TypedChatBackstopTest.java",
            "actuator/src/test/java/com/vos/actuator/TypedTurnStateTest.java",
            "session/src/test/java/com/vos/session/TypedTurnsTest.java",
        ),
        emulator_verified=True,
        notes="End-to-end eval/m1/chat.sh verified on Android 15 emulator.",
    ),
)


def _is_test_or_eval_ref(ref: str) -> bool:
    return (
        ref.startswith("eval/")
        or "/src/test/" in ref
        or "/src/androidTest/" in ref
    )


def _is_device_or_eval_ref(ref: str) -> bool:
    return ref.startswith("eval/") or "/src/androidTest/" in ref


def validate_matrix(
    repo_root: Path = REPO_ROOT,
    matrix: Sequence[TierPShellRow] = TIER_P_MATRIX,
) -> list[str]:
    """Validates Tier-P row completeness (1-14, 18-25), gate/status rules, F-map, and repo-relative refs."""
    errors: list[str] = []
    seen_rows: list[int] = []
    root_resolved = repo_root.resolve()

    for entry in matrix:
        seen_rows.append(entry.row)
        if entry.priority not in VALID_PRIORITIES:
            errors.append(f"row {entry.row}: invalid priority {entry.priority!r}")
        if entry.device_gate not in VALID_DEVICE_GATES:
            errors.append(f"row {entry.row}: invalid device_gate {entry.device_gate!r}")
        if entry.tier_p_status not in VALID_STATUSES:
            errors.append(f"row {entry.row}: invalid tier_p_status {entry.tier_p_status!r}")
        if entry.tier_f_fallback is not None and entry.tier_f_fallback not in VALID_TIER_F_FALLBACKS:
            errors.append(f"row {entry.row}: invalid tier_f_fallback {entry.tier_f_fallback!r}")
        if not entry.automated_refs:
            errors.append(f"row {entry.row}: no automated_refs listed")

        has_device_ref = False
        for ref in entry.automated_refs:
            if ref.startswith("/") or ".." in Path(ref).parts:
                errors.append(f"row {entry.row}: ref must be repo-relative without traversal: {ref}")
                continue
            if not _is_test_or_eval_ref(ref):
                errors.append(f"row {entry.row}: ref must be a test or eval script, not {ref}")
                continue
            target = (root_resolved / ref).resolve()
            if not target.is_relative_to(root_resolved):
                errors.append(f"row {entry.row}: ref escapes repo root: {ref}")
            elif not target.is_file():
                errors.append(f"row {entry.row}: missing ref file: {ref}")
            elif _is_device_or_eval_ref(ref):
                has_device_ref = True

        if entry.device_gate == "sim_phone":
            if entry.row not in SIM_PHONE_ROWS:
                errors.append(f"row {entry.row}: sim_phone gate restricted to rows 6 and 7")
            if entry.delayed_until != "until_8a":
                errors.append(f"row {entry.row}: sim_phone row must be delayed until_8a")
            if entry.tier_p_status != "delayed_until_8a":
                errors.append(f"row {entry.row}: sim_phone row must have tier_p_status='delayed_until_8a'")
        if entry.device_gate == "tier_p_image" and entry.tier_p_status != "jvm_partial":
            errors.append(f"row {entry.row}: tier_p_image row must stay tier_p_status='jvm_partial'")
        if entry.delayed_until is not None and entry.emulator_verified:
            errors.append(f"row {entry.row}: delayed row must have emulator_verified=False")
        if entry.tier_p_status == "verified_emulator" and not entry.emulator_verified:
            errors.append(f"row {entry.row}: tier_p_status='verified_emulator' requires emulator_verified=True")
        if entry.emulator_verified:
            if entry.device_gate != "any_device":
                errors.append(f"row {entry.row}: emulator_verified=True requires device_gate='any_device'")
            if entry.tier_p_status != "verified_emulator":
                errors.append(f"row {entry.row}: emulator_verified=True requires tier_p_status='verified_emulator'")
            if not has_device_ref:
                errors.append(f"row {entry.row}: emulator_verified=True requires at least one eval/ or androidTest/ ref")

    if tuple(sorted(seen_rows)) != EXPECTED_TIER_P_ROWS:
        errors.append(
            f"row set mismatch: got {tuple(sorted(seen_rows))}, expected {EXPECTED_TIER_P_ROWS}"
        )
    if len(seen_rows) != len(set(seen_rows)):
        errors.append("duplicate row numbers in TIER_P_MATRIX")
    return errors


def build_report(repo_root: Path = REPO_ROOT) -> dict:
    errors = validate_matrix(repo_root)
    must_rows = [r.row for r in TIER_P_MATRIX if r.priority == "Must"]
    should_rows = [r.row for r in TIER_P_MATRIX if r.priority == "Should"]
    emu_verified = [r.row for r in TIER_P_MATRIX if r.emulator_verified]
    jvm_partial = [r.row for r in TIER_P_MATRIX if r.tier_p_status == "jvm_partial"]
    delayed = [r.row for r in TIER_P_MATRIX if r.delayed_until is not None]
    tier_f_mapped = {r.row: r.tier_f_fallback for r in TIER_P_MATRIX if r.tier_f_fallback}
    return {
        "schema": "vos.eval.shell_contract_p.v1",
        "test": "M4-SHELL-nn",
        "refs": ["#186"],
        "total_rows": len(TIER_P_MATRIX),
        "must_rows": must_rows,
        "should_rows": should_rows,
        "emulator_verified_rows": emu_verified,
        "jvm_partial_rows": jvm_partial,
        "delayed_until_8a_rows": delayed,
        "tier_f_fallback_map": tier_f_mapped,
        "validation_errors": errors,
        "valid": len(errors) == 0,
        "rows": [asdict(r) for r in TIER_P_MATRIX],
    }


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Validate M4-SHELL-nn Tier-P contract matrix.")
    parser.add_argument("--json", action="store_true", help="Emit machine-readable JSON report.")
    args = parser.parse_args(argv)

    report = build_report(REPO_ROOT)
    if args.json:
        print(json.dumps(report, indent=2))
    else:
        print(
            f"M4-SHELL-nn: {report['total_rows']} rows | "
            f"emulator_verified={len(report['emulator_verified_rows'])} | "
            f"jvm_partial={len(report['jvm_partial_rows'])} | "
            f"delayed_until_8a={report['delayed_until_8a_rows']} | "
            f"valid={report['valid']}"
        )
        for err in report["validation_errors"]:
            print(f"ERROR: {err}", file=sys.stderr)
    return 0 if report["valid"] else 1


if __name__ == "__main__":
    raise SystemExit(main())

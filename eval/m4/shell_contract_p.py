#!/usr/bin/env python3
"""M4-SHELL-nn (#186): Scripted Tier-P Shell Contract verification matrix.

Maps every Tier-P Shell Contract row (1-14 and 18-25 from docs/TARGET-PLAN.md —
excluding Tier-F-only rows 15-17) to its concrete JVM unit tests, instrumentation
checks, and eval scripts, along with each row's priority, device gate, explicit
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


@dataclass(frozen=True)
class TierPShellRow:
    row: int
    capability: str
    priority: str  # "Must" | "Should"
    device_gate: str  # "any_device" | "tier_p_image" | "sim_phone"
    delayed_until: str | None  # None | "until_8a"
    tier_f_fallback: str | None  # e.g. "F1", "F2", "F5", "F6", "F7", "F9"
    automated_refs: tuple[str, ...]
    jvm_verified: bool
    emulator_verified: bool
    notes: str


TIER_P_MATRIX: tuple[TierPShellRow, ...] = (
    TierPShellRow(
        row=1,
        capability="Summon (RRO fixed assistant role, wake-word after unlock, QS tile, optional power fallback)",
        priority="Must",
        device_gate="tier_p_image",
        delayed_until=None,
        tier_f_fallback="F9",
        automated_refs=(
            "eval/m1/assistant.sh",
            "actuator/src/test/java/com/vos/actuator/RoleWatchTest.java",
            "actuator/src/test/java/com/vos/actuator/wake/AssistantRoleGuardTest.java",
            "actuator/src/test/java/com/vos/actuator/locked/LockedAndWakePolicyTest.java",
        ),
        jvm_verified=True,
        emulator_verified=True,
        notes="Tier-S summon verified on emulator; Tier-P RRO fixed role pending Pixel 7 image (F9 if needed).",
    ),
    TierPShellRow(
        row=2,
        capability="Global navigation (home, back, recents, shade, QS, power menu, lock, screenshot, split screen)",
        priority="Must",
        device_gate="any_device",
        delayed_until=None,
        tier_f_fallback=None,
        automated_refs=(
            "eval/m1/fast-tools.sh",
            "actuator/src/test/java/com/vos/actuator/FastToolsTest.java",
        ),
        jvm_verified=True,
        emulator_verified=True,
        notes="Verified via AccessibilityService.performGlobalAction & FastTools.",
    ),
    TierPShellRow(
        row=3,
        capability="Background activity launch from bound VoiceInteraction/Accessibility service",
        priority="Must",
        device_gate="any_device",
        delayed_until=None,
        tier_f_fallback=None,
        automated_refs=(
            "eval/m1/fast-tools.sh",
            "actuator/src/test/java/com/vos/actuator/ui/UiAgentBridgeTest.java",
        ),
        jvm_verified=True,
        emulator_verified=True,
        notes="OPEN_APP foreground verification and assistant-role exemption.",
    ),
    TierPShellRow(
        row=4,
        capability="Read screen including FLAG_SECURE wireframe masking (0 secure pixel bytes)",
        priority="Must",
        device_gate="any_device",
        delayed_until=None,
        tier_f_fallback="F5",
        automated_refs=(
            "actuator/src/test/java/com/vos/actuator/ui/FullTreeMarkBuilderTest.java",
            "actuator/src/test/java/com/vos/actuator/ui/UiAgentBridgeTest.java",
            "eval/m3/ui-vault-smoke.sh",
        ),
        jvm_verified=True,
        emulator_verified=True,
        notes="0 secure pixel bytes on Tier S/P; F5 adds actuator-only secure capture on Tier F.",
    ),
    TierPShellRow(
        row=5,
        capability="Input (tap, swipe, type, content-intent scroll, pan, key events)",
        priority="Must",
        device_gate="any_device",
        delayed_until=None,
        tier_f_fallback="F7",
        automated_refs=(
            "actuator/src/test/java/com/vos/actuator/ui/ScrollDisplacementVerifierTest.java",
            "actuator/src/test/java/com/vos/actuator/ui/CoordTransformRotationTest.java",
            "actuator/src/test/java/com/vos/actuator/worklog/TakeoverTenTrialYieldTest.java",
        ),
        jvm_verified=True,
        emulator_verified=True,
        notes="A11y input Must verified; true INJECT_EVENTS is Should via Tier F patch F7.",
    ),
    TierPShellRow(
        row=6,
        capability="Notifications (read, act, RemoteInput reply, dismiss, snooze)",
        priority="Must",
        device_gate="sim_phone",
        delayed_until="until_8a",
        tier_f_fallback=None,
        automated_refs=(
            "actuator/src/test/java/com/vos/actuator/comms/NotificationCommsTest.java",
        ),
        jvm_verified=True,
        emulator_verified=False,
        notes="Phone B runs fixture chat app only; real SIM reply check delayed until Pixel 8a.",
    ),
    TierPShellRow(
        row=7,
        capability="Calls (who, answer, end, place, speaker via Telecom APIs + MODIFY_PHONE_STATE)",
        priority="Must",
        device_gate="sim_phone",
        delayed_until="until_8a",
        tier_f_fallback=None,
        automated_refs=(
            "ipc/src/test/java/com/vos/ipc/AgentTeamBusTest.java",
            "actuator/src/test/java/com/vos/actuator/locked/LockedAndWakePolicyTest.java",
        ),
        jvm_verified=True,
        emulator_verified=False,
        notes="Phone B runs comms.send sink + locked-call refusal only; real SIM call check delayed until Pixel 8a.",
    ),
    TierPShellRow(
        row=8,
        capability="Own all audio (authoritative AudioPolicy focus, routing, loopback, PlayerProxy)",
        priority="Must",
        device_gate="tier_p_image",
        delayed_until=None,
        tier_f_fallback="F6",
        automated_refs=(
            "actuator/src/test/java/com/vos/actuator/AudioPlaneTest.java",
            "actuator/src/test/java/com/vos/actuator/audio/AudioGuardsTest.java",
            "actuator/src/test/java/com/vos/actuator/AudioPlaneGuardsWiringTest.java",
            "actuator/src/test/java/com/vos/actuator/MediaOracleAndEarconsTest.java",
        ),
        jvm_verified=True,
        emulator_verified=False,
        notes="JVM AudioPlane + guards verified; authoritative AudioPolicy priv-app check pending Pixel 7 Tier P image (F6 if Graphene blocks).",
    ),
    TierPShellRow(
        row=9,
        capability="Direct-boot minimal plane before first unlock (stop, time, alarms only; CE keys sealed)",
        priority="Must",
        device_gate="any_device",
        delayed_until=None,
        tier_f_fallback=None,
        automated_refs=(
            "actuator/src/test/java/com/vos/actuator/OfflinePlaneDispatcherTest.java",
            "actuator/src/test/java/com/vos/actuator/TimerFireAndMultiWindowTest.java",
            "actuator/src/androidTest/java/com/vos/actuator/ActuatorAdapterProbe.java",
        ),
        jvm_verified=True,
        emulator_verified=True,
        notes="DE-storage OwnerSettings/TimerScheduler + OfflinePlaneDispatcher verified live.",
    ),
    TierPShellRow(
        row=10,
        capability="Device toggles (silent privileged APIs + WRITE_SECURE_SETTINGS, location default OFF, undo)",
        priority="Should",
        device_gate="tier_p_image",
        delayed_until=None,
        tier_f_fallback=None,
        automated_refs=(
            "actuator/src/test/java/com/vos/actuator/M2ToolBridgeTest.java",
            "actuator/src/test/java/com/vos/actuator/undo/UndoJournalTest.java",
            "actuator/src/test/java/com/vos/actuator/screen/ScreenControlTest.java",
        ),
        jvm_verified=True,
        emulator_verified=True,
        notes="Tier-S toggles verified; silent priv-app S-17 toggles pending Pixel 7 Tier P image.",
    ),
    TierPShellRow(
        row=11,
        capability="Install, update, and uninstall apps (INSTALL_PACKAGES/DELETE_PACKAGES, trusted path)",
        priority="Should",
        device_gate="tier_p_image",
        delayed_until=None,
        tier_f_fallback=None,
        automated_refs=(
            "actuator/src/test/java/com/vos/actuator/ui/UiSafetyGateAndMemoryTest.java",
            "actuator/src/test/java/com/vos/actuator/TrustedConfirmationBridgeTest.java",
            "actuator/src/test/java/com/vos/actuator/ui/UiBatchCommitOcrTest.java",
        ),
        jvm_verified=True,
        emulator_verified=True,
        notes="Trusted-path commit confirmation + OCR gate verified; priv-app silent package grant pending Pixel 7.",
    ),
    TierPShellRow(
        row=12,
        capability="Stay unlocked while owner is present (TrustAgentService Extend Unlock, S-12)",
        priority="Should",
        device_gate="tier_p_image",
        delayed_until=None,
        tier_f_fallback=None,
        automated_refs=(
            "actuator/src/test/java/com/vos/actuator/sessionguard/UnlockPresenceLeaseTest.java",
            "actuator/src/test/java/com/vos/actuator/trust/OwnerPresenceTest.java",
        ),
        jvm_verified=True,
        emulator_verified=False,
        notes="JVM UnlockPresenceLease + OwnerPresence verified; TrustAgentService S-12 probe pending Pixel 7 Tier P.",
    ),
    TierPShellRow(
        row=13,
        capability="Unfakeable acting/generating indicator (TYPE_ACCESSIBILITY_OVERLAY + earcons; F1 fallback)",
        priority="Should",
        device_gate="any_device",
        delayed_until=None,
        tier_f_fallback="F1",
        automated_refs=(
            "eval/m1/indicator.sh",
            "actuator/src/test/java/com/vos/actuator/IndicatorTest.java",
        ),
        jvm_verified=True,
        emulator_verified=True,
        notes="Actuator-driven generating/acting indicator verified; F1 SystemUI fallback if imitable on Tier P.",
    ),
    TierPShellRow(
        row=14,
        capability="Unwedgable stop (accessibility shortcut, QS tile, power press; F2 chord fallback)",
        priority="Should",
        device_gate="any_device",
        delayed_until=None,
        tier_f_fallback="F2",
        automated_refs=(
            "actuator/src/test/java/com/vos/actuator/worklog/TakeoverTenTrialYieldTest.java",
            "actuator/src/test/java/com/vos/actuator/sessionguard/AppAssistStopGuardTest.java",
        ),
        jvm_verified=True,
        emulator_verified=True,
        notes="<=300ms halt and stop guard verified; F2 PhoneWindowManager chord if stop >500ms when wedged.",
    ),
    TierPShellRow(
        row=18,
        capability="Drive an in-app assistant control (Maps Gemini / mic button via a11y + Path B/C host)",
        priority="Must",
        device_gate="tier_p_image",
        delayed_until=None,
        tier_f_fallback=None,
        automated_refs=(
            "actuator/src/test/java/com/vos/actuator/sessionguard/AppAssistStopGuardTest.java",
            "actuator/src/test/java/com/vos/actuator/ui/UiAgentBridgeTest.java",
        ),
        jvm_verified=True,
        emulator_verified=False,
        notes="JVM AppAssistStopGuard + UiAgentBridge verified; live Maps Gemini mic control pending Pixel 7.",
    ),
    TierPShellRow(
        row=19,
        capability="Own duplex audio with target app (UID mix inject + capture on headset; Path A/B/C)",
        priority="Must",
        device_gate="tier_p_image",
        delayed_until=None,
        tier_f_fallback="F6",
        automated_refs=(
            "actuator/src/test/java/com/vos/actuator/sessionguard/VirtualAudioProbePolicyTest.java",
            "actuator/src/test/java/com/vos/actuator/sessionguard/AppAssistStopGuardTest.java",
            "actuator/src/test/java/com/vos/actuator/AudioPlaneTest.java",
        ),
        jvm_verified=True,
        emulator_verified=False,
        notes="JVM duplex probe/stop guards verified; live S-27/S-28/S-32 UID mix pending Pixel 7 Tier P (F6 fallback).",
    ),
    TierPShellRow(
        row=20,
        capability="Files (find, open, read, create, move, copy, share, delete; trusted path for destructive/share)",
        priority="Must",
        device_gate="tier_p_image",
        delayed_until=None,
        tier_f_fallback=None,
        automated_refs=(
            "actuator/src/test/java/com/vos/actuator/files/FileCatalogTest.java",
            "actuator/src/test/java/com/vos/actuator/files/FileOpsTest.java",
        ),
        jvm_verified=True,
        emulator_verified=True,
        notes="FileCatalog + FileOps + trusted-path delete/share verified on JVM/emulator; MANAGE_EXTERNAL_STORAGE pre-grant on Tier P.",
    ),
    TierPShellRow(
        row=21,
        capability="Live sensor state (GPS/heading/motion/environment query & bounded subscribe; location default OFF)",
        priority="Should",
        device_gate="tier_p_image",
        delayed_until=None,
        tier_f_fallback=None,
        automated_refs=(
            "actuator/src/test/java/com/vos/actuator/sensors/CameraAndQueryTest.java",
            "actuator/src/test/java/com/vos/actuator/sensors/LocationTimelineFixtureTest.java",
            "actuator/src/test/java/com/vos/actuator/AndroidThermalAndQueryAdapterTest.java",
        ),
        jvm_verified=True,
        emulator_verified=True,
        notes="Sensor/location query adapters & LocationTimelineFixture verified; pre-granted sensors on Tier P.",
    ),
    TierPShellRow(
        row=22,
        capability="Screen power + brightness (wake never unlocks, sleep, keep-awake, timeout, auto-brightness, DEVICE_POWER)",
        priority="Must",
        device_gate="tier_p_image",
        delayed_until=None,
        tier_f_fallback=None,
        automated_refs=(
            "actuator/src/test/java/com/vos/actuator/screen/ScreenControlTest.java",
            "actuator/src/test/java/com/vos/actuator/locked/LockedAndWakePolicyTest.java",
        ),
        jvm_verified=True,
        emulator_verified=True,
        notes="ScreenControl + screenWakeNeverUnlocks verified; DEVICE_POWER S-36 probe pending Pixel 7 Tier P.",
    ),
    TierPShellRow(
        row=23,
        capability="Timers, alarms, stopwatch (offline, Doze, USE_EXACT_ALARM, direct-boot reboot re-arm)",
        priority="Must",
        device_gate="tier_p_image",
        delayed_until=None,
        tier_f_fallback=None,
        automated_refs=(
            "actuator/src/test/java/com/vos/actuator/timer/TimerSchedulerTest.java",
            "actuator/src/test/java/com/vos/actuator/TimerFireAndMultiWindowTest.java",
        ),
        jvm_verified=True,
        emulator_verified=True,
        notes="TimerScheduler + direct-boot reboot re-arm verified on JVM/emulator; USE_EXACT_ALARM pre-grant on Tier P.",
    ),
    TierPShellRow(
        row=24,
        capability="Agent modes: Full / Quiet / Paused in DE storage",
        priority="Must",
        device_gate="any_device",
        delayed_until=None,
        tier_f_fallback=None,
        automated_refs=(
            "actuator/src/test/java/com/vos/actuator/mode/ModeControllerTest.java",
            "actuator/src/test/java/com/vos/actuator/TimerFireAndMultiWindowTest.java",
        ),
        jvm_verified=True,
        emulator_verified=True,
        notes="ModeController DE persistence, Paused refusal, Quiet silence, and timer holding.",
    ),
    TierPShellRow(
        row=25,
        capability="Typed chat with agent (chat window, direct reply, shared conversation)",
        priority="Must",
        device_gate="any_device",
        delayed_until=None,
        tier_f_fallback=None,
        automated_refs=(
            "eval/m1/chat.sh",
            "actuator/src/test/java/com/vos/actuator/TypedChatBackstopTest.java",
            "actuator/src/test/java/com/vos/actuator/TypedTurnStateTest.java",
            "session/src/test/java/com/vos/session/TypedTurnsTest.java",
        ),
        jvm_verified=True,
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


def validate_matrix(
    repo_root: Path = REPO_ROOT,
    matrix: Sequence[TierPShellRow] = TIER_P_MATRIX,
) -> list[str]:
    """Validates Tier-P row completeness (1-14, 18-25), delayed-gate rules, and repo-relative refs."""
    errors: list[str] = []
    seen_rows: list[int] = []
    root_resolved = repo_root.resolve()

    for entry in matrix:
        seen_rows.append(entry.row)
        if entry.priority not in ("Must", "Should"):
            errors.append(f"row {entry.row}: invalid priority {entry.priority!r}")
        if entry.device_gate not in ("any_device", "tier_p_image", "sim_phone"):
            errors.append(f"row {entry.row}: invalid device_gate {entry.device_gate!r}")
        if not entry.automated_refs:
            errors.append(f"row {entry.row}: no automated_refs listed")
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
        if entry.device_gate == "sim_phone" and entry.delayed_until != "until_8a":
            errors.append(f"row {entry.row}: sim_phone row must be delayed until_8a")
        if entry.delayed_until is not None and entry.emulator_verified:
            errors.append(f"row {entry.row}: delayed row must have emulator_verified=False")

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
    jvm_verified = [r.row for r in TIER_P_MATRIX if r.jvm_verified]
    emu_verified = [r.row for r in TIER_P_MATRIX if r.emulator_verified]
    delayed = [r.row for r in TIER_P_MATRIX if r.delayed_until is not None]
    tier_f_mapped = {r.row: r.tier_f_fallback for r in TIER_P_MATRIX if r.tier_f_fallback}
    return {
        "schema": "vos.eval.shell_contract_p.v1",
        "test": "M4-SHELL-nn",
        "refs": ["#186"],
        "total_rows": len(TIER_P_MATRIX),
        "must_rows": must_rows,
        "should_rows": should_rows,
        "jvm_verified_rows": jvm_verified,
        "emulator_verified_rows": emu_verified,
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
            f"jvm_verified={len(report['jvm_verified_rows'])} | "
            f"emulator_verified={len(report['emulator_verified_rows'])} | "
            f"delayed_until_8a={report['delayed_until_8a_rows']} | "
            f"valid={report['valid']}"
        )
        for err in report["validation_errors"]:
            print(f"ERROR: {err}", file=sys.stderr)
    return 0 if report["valid"] else 1


if __name__ == "__main__":
    raise SystemExit(main())

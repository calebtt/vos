#!/usr/bin/env python3
"""M3-SHELL-S (#166): Scripted Tier-S Shell Contract verification matrix.

Maps every Tier-S Shell Contract row (1-7, 9-11, 24-25 from docs/TARGET-PLAN.md)
to its concrete JVM unit tests, instrumentation checks, and eval scripts, while
encoding the plan's explicit ``delayed: until_8a`` gate for SIM-phone comms
checks (Row 6 real reply and Row 7 real calls; Phone B never).

Usage:
    python3 eval/m3/shell_contract_s.py [--json]
"""

from __future__ import annotations

import argparse
import json
import sys
from dataclasses import asdict, dataclass
from pathlib import Path
from typing import Sequence

REPO_ROOT = Path(__file__).resolve().parents[2]

EXPECTED_TIER_S_ROWS: tuple[int, ...] = (1, 2, 3, 4, 5, 6, 7, 9, 10, 11, 24, 25)


@dataclass(frozen=True)
class ShellContractRow:
    row: int
    capability: str
    priority: str
    device_gate: str  # "any_device" | "sim_phone"
    delayed_until: str | None  # None | "until_8a"
    automated_refs: tuple[str, ...]
    emulator_verified: bool
    notes: str


TIER_S_MATRIX: tuple[ShellContractRow, ...] = (
    ShellContractRow(
        row=1,
        capability="Summon (assistant role, QS tile, wake-word policy)",
        priority="Must",
        device_gate="any_device",
        delayed_until=None,
        automated_refs=(
            "eval/m1/assistant.sh",
            "actuator/src/test/java/com/vos/actuator/RoleWatchTest.java",
            "actuator/src/test/java/com/vos/actuator/locked/LockedAndWakePolicyTest.java",
        ),
        emulator_verified=True,
        notes="3/3 assist summons + RoleWatch verified on Android 15 emulator.",
    ),
    ShellContractRow(
        row=2,
        capability="Global navigation (home, back, recents, shade, QS, lock)",
        priority="Must",
        device_gate="any_device",
        delayed_until=None,
        automated_refs=(
            "eval/m1/fast-tools.sh",
            "actuator/src/test/java/com/vos/actuator/FastToolsTest.java",
        ),
        emulator_verified=True,
        notes="Verified via AccessibilityService.performGlobalAction & FastTools.",
    ),
    ShellContractRow(
        row=3,
        capability="Background activity launch from VoiceInteraction/Accessibility",
        priority="Must",
        device_gate="any_device",
        delayed_until=None,
        automated_refs=(
            "eval/m1/fast-tools.sh",
            "actuator/src/test/java/com/vos/actuator/ui/UiAgentBridgeTest.java",
        ),
        emulator_verified=True,
        notes="OPEN_APP foreground verification and assistant-role exemption.",
    ),
    ShellContractRow(
        row=4,
        capability="Read screen including FLAG_SECURE wireframe masking (0 secure pixel bytes)",
        priority="Must",
        device_gate="any_device",
        delayed_until=None,
        automated_refs=(
            "actuator/src/test/java/com/vos/actuator/ui/FullTreeMarkBuilderTest.java",
            "actuator/src/test/java/com/vos/actuator/ui/UiAgentBridgeTest.java",
            "eval/m3/ui-vault-smoke.sh",
        ),
        emulator_verified=True,
        notes="FLAG_SECURE windows emit bounds/role wireframes only; 0 secure pixel bytes.",
    ),
    ShellContractRow(
        row=5,
        capability="Input (tap, swipe, type, content-intent scroll, pan, vault fill)",
        priority="Must",
        device_gate="any_device",
        delayed_until=None,
        automated_refs=(
            "actuator/src/test/java/com/vos/actuator/ui/ScrollDisplacementVerifierTest.java",
            "actuator/src/test/java/com/vos/actuator/ui/CoordTransformRotationTest.java",
            "actuator/src/test/java/com/vos/actuator/worklog/TakeoverTenTrialYieldTest.java",
        ),
        emulator_verified=True,
        notes="Displacement sign verification, rotation transforms, and <=300ms touch halt.",
    ),
    ShellContractRow(
        row=6,
        capability="Notifications (read, act, RemoteInput reply, dismiss, snooze)",
        priority="Must",
        device_gate="sim_phone",
        delayed_until="until_8a",
        automated_refs=(
            "actuator/src/test/java/com/vos/actuator/comms/NotificationCommsTest.java",
        ),
        emulator_verified=False,
        notes="JVM logic verified; real SIM reply check delayed until Pixel 8a (Phone B never).",
    ),
    ShellContractRow(
        row=7,
        capability="Calls (who, answer, end, place, speaker via Telecom APIs)",
        priority="Must",
        device_gate="sim_phone",
        delayed_until="until_8a",
        automated_refs=(
            "ipc/src/test/java/com/vos/ipc/AgentTeamBusTest.java",
            "actuator/src/test/java/com/vos/actuator/locked/LockedAndWakePolicyTest.java",
        ),
        emulator_verified=False,
        notes="JVM comms.call irreversible-reroute (AgentTeamBusTest) & locked-device comms.call refusal (LockedAndWakePolicyTest) verified; real SIM/Telecom call check delayed until Pixel 8a (Phone B never).",
    ),
    ShellContractRow(
        row=9,
        capability="Direct-boot minimal plane before first unlock (stop, time, alarms only)",
        priority="Must",
        device_gate="any_device",
        delayed_until=None,
        automated_refs=(
            "actuator/src/test/java/com/vos/actuator/OfflinePlaneDispatcherTest.java",
            "actuator/src/test/java/com/vos/actuator/TimerFireAndMultiWindowTest.java",
            "actuator/src/androidTest/java/com/vos/actuator/ActuatorAdapterProbe.java",
        ),
        emulator_verified=True,
        notes="DE-storage OwnerSettings/TimerScheduler + OfflinePlaneDispatcher verified live.",
    ),
    ShellContractRow(
        row=10,
        capability="Device toggles (wifi panel, brightness, DND, volume, dark theme, undo)",
        priority="Should",
        device_gate="any_device",
        delayed_until=None,
        automated_refs=(
            "actuator/src/test/java/com/vos/actuator/M2ToolBridgeTest.java",
            "actuator/src/test/java/com/vos/actuator/undo/UndoJournalTest.java",
            "actuator/src/test/java/com/vos/actuator/screen/ScreenControlTest.java",
        ),
        emulator_verified=True,
        notes="Reversible settings + UndoJournal + OfflinePlaneDispatcher wifi panel.",
    ),
    ShellContractRow(
        row=11,
        capability="Install, update, and uninstall apps (trusted-path commit gate)",
        priority="Should",
        device_gate="any_device",
        delayed_until=None,
        automated_refs=(
            "actuator/src/test/java/com/vos/actuator/ui/UiSafetyGateAndMemoryTest.java",
            "actuator/src/test/java/com/vos/actuator/TrustedConfirmationBridgeTest.java",
            "actuator/src/test/java/com/vos/actuator/ui/UiBatchCommitOcrTest.java",
        ),
        emulator_verified=True,
        notes="Commit-class confirmation + local OCR commit gate + Announcer trusted path.",
    ),
    ShellContractRow(
        row=24,
        capability="Agent modes: Full / Quiet / Paused in DE storage",
        priority="Must",
        device_gate="any_device",
        delayed_until=None,
        automated_refs=(
            "actuator/src/test/java/com/vos/actuator/mode/ModeControllerTest.java",
            "actuator/src/test/java/com/vos/actuator/TimerFireAndMultiWindowTest.java",
        ),
        emulator_verified=True,
        notes="ModeController DE persistence, Paused refusal, Quiet silence, and timer holding.",
    ),
    ShellContractRow(
        row=25,
        capability="Typed chat with agent (chat window, direct reply, shared conversation)",
        priority="Must",
        device_gate="any_device",
        delayed_until=None,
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


def validate_matrix(
    repo_root: Path = REPO_ROOT,
    matrix: Sequence[ShellContractRow] = TIER_S_MATRIX,
) -> list[str]:
    """Validates row completeness, uniqueness, delayed-gate rules, and repo-relative test/eval paths."""
    errors: list[str] = []
    seen_rows: list[int] = []
    root_resolved = repo_root.resolve()

    for entry in matrix:
        seen_rows.append(entry.row)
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
            errors.append(f"row {entry.row}: sim_phone check must be delayed until_8a")
        if entry.delayed_until is not None and entry.emulator_verified:
            errors.append(f"row {entry.row}: delayed row must have emulator_verified=False")

    if tuple(sorted(seen_rows)) != EXPECTED_TIER_S_ROWS:
        errors.append(
            f"row set mismatch: got {tuple(sorted(seen_rows))}, expected {EXPECTED_TIER_S_ROWS}"
        )
    if len(seen_rows) != len(set(seen_rows)):
        errors.append("duplicate row numbers in TIER_S_MATRIX")
    return errors


def build_report(repo_root: Path = REPO_ROOT) -> dict:
    errors = validate_matrix(repo_root)
    delayed = [r.row for r in TIER_S_MATRIX if r.delayed_until is not None]
    emu_verified = [r.row for r in TIER_S_MATRIX if r.emulator_verified]
    return {
        "schema": "vos.eval.shell_contract_s.v1",
        "test": "M3-SHELL-S",
        "refs": ["#166"],
        "total_rows": len(TIER_S_MATRIX),
        "emulator_verified_rows": emu_verified,
        "delayed_until_8a_rows": delayed,
        "validation_errors": errors,
        "valid": len(errors) == 0,
        "rows": [asdict(r) for r in TIER_S_MATRIX],
    }


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Validate M3-SHELL-S Tier-S contract matrix.")
    parser.add_argument("--json", action="store_true", help="Emit machine-readable JSON report.")
    args = parser.parse_args(argv)

    report = build_report(REPO_ROOT)
    if args.json:
        print(json.dumps(report, indent=2))
    else:
        print(
            f"M3-SHELL-S: {report['total_rows']} rows | "
            f"emulator_verified={len(report['emulator_verified_rows'])} | "
            f"delayed_until_8a={report['delayed_until_8a_rows']} | "
            f"valid={report['valid']}"
        )
        for err in report["validation_errors"]:
            print(f"ERROR: {err}", file=sys.stderr)
    return 0 if report["valid"] else 1


if __name__ == "__main__":
    raise SystemExit(main())

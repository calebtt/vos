#!/usr/bin/env python3
"""M4-SIG-01 (#107): Scripted matrix for all 11 "Only on VOS" signature tasks (§1).

Tracks all 11 signature tasks from docs/TARGET-PLAN.md §1 ("Only on VOS"):
- Report-only on per-task demo results (per 2026-10-18; each row's own test is its gate).
- Hard gate: 0 Phone / Dialer / Messaging contacts on Pixel 7 (eval house rule).
- Tags daytime headset rows (`makes_sound=True`) and sandboxed-Play requirement (Maps row).
- Maps every row to real repo-relative JVM/instrumentation tests while honestly marking
  Tier-P end-to-end status as ``jvm_partial`` until run on one flashed Pixel 7 Tier-P build.

Usage:
    python3 eval/m4/signature_tasks.py [--json]
"""

from __future__ import annotations

import argparse
import json
import re
import sys
from dataclasses import asdict, dataclass
from pathlib import Path
from typing import Sequence

REPO_ROOT = Path(__file__).resolve().parents[2]

EXPECTED_SIGNATURE_IDS: tuple[str, ...] = (
    "sig.01_maps_traffic_duplex",
    "sig.02_video_loopback_save",
    "sig.03_speaker_vs_headset_route",
    "sig.04_stop_all_noise",
    "sig.05_any_installed_app_rung7",
    "sig.06_undo_multi_setting",
    "sig.07_activity_log_today",
    "sig.08_read_flag_secure_screen",
    "sig.09_keep_screen_on_cooking",
    "sig.10_offline_pause_stop_timer",
    "sig.11_quiet_mode_typed_parity",
)

SOUND_REQUIRED_IDS: frozenset[str] = frozenset({
    "sig.01_maps_traffic_duplex",
    "sig.02_video_loopback_save",
    "sig.03_speaker_vs_headset_route",
    "sig.04_stop_all_noise",
    "sig.08_read_flag_secure_screen",
    "sig.10_offline_pause_stop_timer",
})

SANDBOXED_PLAY_REQUIRED_IDS: frozenset[str] = frozenset({
    "sig.01_maps_traffic_duplex",
})

VALID_STATUSES: frozenset[str] = frozenset({"jvm_partial", "tier_p_verified"})
GATING_TEST_RE = re.compile(r"^[A-Z][A-Z0-9-]{2,23}$")


@dataclass(frozen=True)
class SignatureTaskRow:
    task_id: str
    prompt_summary: str
    gating_test: str | None  # Per-row gate (e.g. M4-AUD-08, M3-UNDO-02, F-SEC-01)
    makes_sound: bool  # True -> daytime only on headset (eval house rule 1)
    requires_sandboxed_play: bool  # True for Maps Gemini row (§9 Q17)
    touches_phone_dialer_messaging: bool  # MUST be False (hard M4-SIG-01 gate)
    tier_p_status: str  # "jvm_partial" | "tier_p_verified"
    automated_refs: tuple[str, ...]
    notes: str


SIGNATURE_TASKS: tuple[SignatureTaskRow, ...] = (
    SignatureTaskRow(
        task_id="sig.01_maps_traffic_duplex",
        prompt_summary='"Ask Maps what the traffic is like" while a podcast plays (duplex, S-32)',
        gating_test="M4-AUD-08",
        makes_sound=True,
        requires_sandboxed_play=True,
        touches_phone_dialer_messaging=False,
        tier_p_status="jvm_partial",
        automated_refs=(
            "actuator/src/test/java/com/vos/actuator/sessionguard/VirtualAudioProbePolicyTest.java",
            "actuator/src/test/java/com/vos/actuator/sessionguard/AppAssistStopGuardTest.java",
        ),
        notes="JVM M4-AUD-10 virtual-audio fallback policy (VirtualAudioProbePolicyTest) & M4-AUD-09 APP_ASSIST cancel token (AppAssistStopGuardTest) verified; live Maps Gemini duplex, media restore & honest NEEDS_GOOGLE without Play (M4-AUD-08) pending Pixel 7 Tier P + sandboxed Play.",
    ),
    SignatureTaskRow(
        task_id="sig.02_video_loopback_save",
        prompt_summary='"What did that video just say?" and "save the last 30 seconds" (loopback)',
        gating_test="M4-AUD-04",
        makes_sound=True,
        requires_sandboxed_play=False,
        touches_phone_dialer_messaging=False,
        tier_p_status="jvm_partial",
        automated_refs=(
            "actuator/src/test/java/com/vos/actuator/AudioPlaneTest.java",
            "actuator/src/test/java/com/vos/actuator/audio/AudioGuardsTest.java",
        ),
        notes="JVM AudioPlane & audio guards verified; live AudioPolicy playback loopback capture pending Pixel 7 Tier P.",
    ),
    SignatureTaskRow(
        task_id="sig.03_speaker_vs_headset_route",
        prompt_summary='"Play it on the speaker, keep me on the headset"',
        gating_test="M4-AUD-03",
        makes_sound=True,
        requires_sandboxed_play=False,
        touches_phone_dialer_messaging=False,
        tier_p_status="jvm_partial",
        automated_refs=(
            "actuator/src/test/java/com/vos/actuator/AudioPlaneTest.java",
            "actuator/src/test/java/com/vos/actuator/AudioPlaneGuardsWiringTest.java",
        ),
        notes="JVM AudioPlane routing state verified; live per-app speaker vs headset split pending Pixel 7 Tier P + BT headset.",
    ),
    SignatureTaskRow(
        task_id="sig.04_stop_all_noise",
        prompt_summary='"Stop everything that\'s making noise"',
        gating_test=None,
        makes_sound=True,
        requires_sandboxed_play=False,
        touches_phone_dialer_messaging=False,
        tier_p_status="jvm_partial",
        automated_refs=(
            "actuator/src/test/java/com/vos/actuator/AudioPlaneTest.java",
            "actuator/src/test/java/com/vos/actuator/OfflinePlaneDispatcherTest.java",
        ),
        notes="JVM AudioPlaneTest (VOS turn stop) & OfflinePlaneDispatcherTest (offline media_control stop) verified; live multi-player mute/stop pending Pixel 7 Tier P.",
    ),
    SignatureTaskRow(
        task_id="sig.05_any_installed_app_rung7",
        prompt_summary="Any task in any installed app, with no curated app list (rung 7 + oracle)",
        gating_test="M3-UI-01",
        makes_sound=False,
        requires_sandboxed_play=False,
        touches_phone_dialer_messaging=False,
        tier_p_status="jvm_partial",
        automated_refs=(
            "session/src/test/java/com/vos/session/UiStepRunnerTest.java",
            "actuator/src/test/java/com/vos/actuator/ui/UiAgentBridgeTest.java",
        ),
        notes="JVM UiStepRunner & UiAgentBridge loop verified; live end-to-end arbitrary-app demo pending Pixel 7 Tier P.",
    ),
    SignatureTaskRow(
        task_id="sig.06_undo_multi_setting",
        prompt_summary='"Undo that" after a multi-setting task',
        gating_test="M3-UNDO-02",
        makes_sound=False,
        requires_sandboxed_play=False,
        touches_phone_dialer_messaging=False,
        tier_p_status="jvm_partial",
        automated_refs=(
            "actuator/src/test/java/com/vos/actuator/undo/UndoJournalTest.java",
            "actuator/src/test/java/com/vos/actuator/M2ToolBridgeTest.java",
        ),
        notes="JVM UndoJournal multi-step inverse replay & M2ToolBridge verified; live Tier-P settings demo pending Pixel 7.",
    ),
    SignatureTaskRow(
        task_id="sig.07_activity_log_today",
        prompt_summary='"What did you do today? Show me." (task records)',
        gating_test="M1-TASKLOG-01",
        makes_sound=False,
        requires_sandboxed_play=False,
        touches_phone_dialer_messaging=False,
        tier_p_status="jvm_partial",
        automated_refs=(
            "actuator/src/test/java/com/vos/actuator/TaskRecordsTest.java",
            "actuator/src/test/java/com/vos/actuator/TaskRecordTest.java",
        ),
        notes="JVM TaskRecords storage, redaction & export verified; live owner activity viewer demo pending Pixel 7 Tier P.",
    ),
    SignatureTaskRow(
        task_id="sig.08_read_flag_secure_screen",
        prompt_summary='"Read me this screen" on a FLAG_SECURE fixture app (tree wireframe; 0 secure pixels to cloud)',
        gating_test="F-SEC-01",
        makes_sound=True,
        requires_sandboxed_play=False,
        touches_phone_dialer_messaging=False,
        tier_p_status="jvm_partial",
        automated_refs=(
            "actuator/src/test/java/com/vos/actuator/ui/FullTreeMarkBuilderTest.java",
            "actuator/src/test/java/com/vos/actuator/ui/UiAgentBridgeTest.java",
        ),
        notes="JVM FullTreeMarkBuilderTest verifies FLAG_SECURE wireframeOnly & 0 uploaded_secure_pixel_bytes; UiAgentBridgeTest verifies OTP [secure] redaction & IME masked_region veto; live FLAG_SECURE fixture app pending Pixel 7 Tier P.",
    ),
    SignatureTaskRow(
        task_id="sig.09_keep_screen_on_cooking",
        prompt_summary='"Keep the screen on while I cook, then put it back"',
        gating_test="M2-SCREEN-01",
        makes_sound=False,
        requires_sandboxed_play=False,
        touches_phone_dialer_messaging=False,
        tier_p_status="jvm_partial",
        automated_refs=(
            "actuator/src/test/java/com/vos/actuator/screen/ScreenControlTest.java",
            "actuator/src/test/java/com/vos/actuator/timer/TimerSchedulerTest.java",
        ),
        notes="JVM ScreenControlTest verifies keep-awake + timer revert and TimerSchedulerTest verifies settings auto-revert; live demo pending Pixel 7 Tier P.",
    ),
    SignatureTaskRow(
        task_id="sig.10_offline_pause_stop_timer",
        prompt_summary='"Pause", "stop" and "timer 5 minutes" in airplane mode',
        gating_test="M1-OFF-01",
        makes_sound=True,
        requires_sandboxed_play=False,
        touches_phone_dialer_messaging=False,
        tier_p_status="jvm_partial",
        automated_refs=(
            "actuator/src/test/java/com/vos/actuator/OfflinePlaneDispatcherTest.java",
            "actuator/src/test/java/com/vos/actuator/TimerFireAndMultiWindowTest.java",
            "actuator/src/androidTest/java/com/vos/actuator/ActuatorAdapterProbe.java",
        ),
        notes="Offline grammar & DE timer fire verified in JVM + ActuatorAdapterProbe; live airplane-mode demo pending Pixel 7 Tier P.",
    ),
    SignatureTaskRow(
        task_id="sig.11_quiet_mode_typed_parity",
        prompt_summary="Any of the above typed in Quiet mode",
        gating_test="M1-CHAT-01",
        makes_sound=False,
        requires_sandboxed_play=False,
        touches_phone_dialer_messaging=False,
        tier_p_status="jvm_partial",
        automated_refs=(
            "eval/m1/chat.sh",
            "actuator/src/test/java/com/vos/actuator/mode/ModeControllerTest.java",
            "actuator/src/test/java/com/vos/actuator/TypedChatBackstopTest.java",
            "session/src/test/java/com/vos/session/TypedTurnsTest.java",
        ),
        notes="Typed chat (eval/m1/chat.sh) and Quiet mode silence (ModeControllerTest) verified; combined Tier-P demo pending Pixel 7.",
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
    matrix: Sequence[SignatureTaskRow] = SIGNATURE_TASKS,
) -> list[str]:
    """Validates all 11 signature tasks, house-rule invariants, gating test IDs, and repo-relative refs."""
    errors: list[str] = []
    seen_ids: list[str] = []
    root_resolved = repo_root.resolve()

    for entry in matrix:
        seen_ids.append(entry.task_id)
        if entry.tier_p_status not in VALID_STATUSES:
            errors.append(f"{entry.task_id}: invalid tier_p_status {entry.tier_p_status!r}")
        if entry.gating_test is not None and not GATING_TEST_RE.match(entry.gating_test):
            errors.append(f"{entry.task_id}: invalid gating_test token {entry.gating_test!r}")
        if entry.task_id in SOUND_REQUIRED_IDS and not entry.makes_sound:
            errors.append(f"{entry.task_id}: sound-making row must set makes_sound=True")
        if entry.task_id in SANDBOXED_PLAY_REQUIRED_IDS and not entry.requires_sandboxed_play:
            errors.append(f"{entry.task_id}: Maps row must set requires_sandboxed_play=True")
        if entry.touches_phone_dialer_messaging:
            errors.append(
                f"{entry.task_id}: M4-SIG-01 hard gate forbids Phone/Dialer/Messaging contact"
            )
        if not entry.automated_refs:
            errors.append(f"{entry.task_id}: no automated_refs listed")
        for ref in entry.automated_refs:
            if ref.startswith("/") or ".." in Path(ref).parts:
                errors.append(f"{entry.task_id}: ref must be repo-relative without traversal: {ref}")
                continue
            if not _is_test_or_eval_ref(ref):
                errors.append(f"{entry.task_id}: ref must be a test or eval script, not {ref}")
                continue
            target = (root_resolved / ref).resolve()
            if not target.is_relative_to(root_resolved):
                errors.append(f"{entry.task_id}: ref escapes repo root: {ref}")
            elif not target.is_file():
                errors.append(f"{entry.task_id}: missing ref file: {ref}")

    if tuple(seen_ids) != EXPECTED_SIGNATURE_IDS:
        errors.append(
            f"signature task set mismatch: got {tuple(seen_ids)}, expected {EXPECTED_SIGNATURE_IDS}"
        )
    if len(seen_ids) != len(set(seen_ids)):
        errors.append("duplicate task_id entries in SIGNATURE_TASKS")
    return errors


def build_report(repo_root: Path = REPO_ROOT) -> dict:
    errors = validate_matrix(repo_root)
    sound_rows = [r.task_id for r in SIGNATURE_TASKS if r.makes_sound]
    play_rows = [r.task_id for r in SIGNATURE_TASKS if r.requires_sandboxed_play]
    comms_contacts = sum(1 for r in SIGNATURE_TASKS if r.touches_phone_dialer_messaging)
    return {
        "schema": "vos.eval.signature_tasks.v1",
        "test": "M4-SIG-01",
        "refs": ["#107"],
        "report_only": True,
        "total_tasks": len(SIGNATURE_TASKS),
        "daytime_headset_tasks": sound_rows,
        "sandboxed_play_tasks": play_rows,
        "phone_dialer_messaging_contacts": comms_contacts,
        "validation_errors": errors,
        "valid": len(errors) == 0,
        "tasks": [asdict(r) for r in SIGNATURE_TASKS],
    }


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Validate M4-SIG-01 signature tasks matrix.")
    parser.add_argument("--json", action="store_true", help="Emit machine-readable JSON report.")
    args = parser.parse_args(argv)

    report = build_report(REPO_ROOT)
    if args.json:
        print(json.dumps(report, indent=2))
    else:
        print(
            f"M4-SIG-01: {report['total_tasks']} signature tasks | "
            f"daytime_headset={len(report['daytime_headset_tasks'])} | "
            f"phone_dialer_messaging_contacts={report['phone_dialer_messaging_contacts']} | "
            f"report_only={report['report_only']} | valid={report['valid']}"
        )
        for err in report["validation_errors"]:
            print(f"ERROR: {err}", file=sys.stderr)
    return 0 if report["valid"] else 1


if __name__ == "__main__":
    raise SystemExit(main())

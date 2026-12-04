# ADR-0005: Unified Actuator Trust Coordinator and Tool-Call Audit Redaction

- **Status:** Accepted
- **Date:** 2026-12-04
- **Related:** #2, #148, #149, #150, #151, #152, #153, #155, #157, #277, #443, #444, #445, #446, #447, ADR-0004

## Context

After Wave 20 landed `M2-CTX-01` redaction in `SharedConversation` (#444) and the Failed-Text Resend v1 core (#445), a production-wiring audit of `ActuatorApp`, `M2ToolBridge`, `TurnService`, and `TypedChat` exposed three architectural gaps:

1. **Disconnected trust islands in `ActuatorApp`:** `ActuatorApp.m2ToolBridge()` passed `null` for `TrustedPath` (causing `notifications_reply` to always fail as unavailable), while `ActuatorApp.failedTextResendManager()` instantiated a private `OriginGate` disconnected from `ModeController`, `TurnService`, `TypedChat`, and `DeferQueue`.
2. **Plaintext sensitive data leaking into `audit.jsonl`:** `TurnService.callTool` and `TypedChat.callTool` serialized raw tool `args` and `result` JSON directly into `tool.call` audit lines, risking permanent storage of notification contents, `released_high_risk` OTP codes, reply bodies, encrypted owner memory facts, scratchpad notes, camera answers, and VTB payloads inside the hash-chained audit log.
3. **Unfinished actuator-side M2 core seams:** `NotificationReader` already extracted `released_high_risk` OTPs for high-risk apps (Signal, Messages, authenticators, banks), but `M2ToolBridge.handleNotificationsRead` dropped them instead of handing them off to `SharedConversation`. Similarly, `UndoJournal` covered brightness but not `FastTools` volume or DND, and M2's "what did you do today" owner audit summary had no actuator reader.

## Decision

1. **Single app-wide `ActuatorTrustCoordinator` (`com.vos.actuator.trust`):**
   - `ActuatorApp` owns exactly one `ActuatorTrustCoordinator` uniting one `OriginGate`, one Keystore-sealed CE-storage `DeferQueue` (boot-bound via `BOOT_COUNT`), and one `TrustedPath`.
   - `ModeController.Hooks.onModeChanged` keeps `OriginGate` synchronously aligned with `ModeController` (and startup initializes `OriginGate` from persisted mode). Entering `PAUSED` closes all active turns immediately.
   - `TurnService` (voice) and `TypedChat` (typed) register their actuator-minted `turnId` in `OriginGate` via `openOwnerTurnWithId` (rejecting blank, duplicate, or previously-closed IDs) and close it immediately on stop or turn end.
   - The unified `TrustedPath` dispatcher routes `comms.reply` to `NotificationReplier.dispatcher()` and `comms.send` to `FailedTextResendManager.dispatchApproved(...)`, failing closed (`trust.dispatch_unrouted`) for any other tool. Spoken house-voice TTS/VAD and typed confirmation UI adapters stay `null` (fail closed) until Phone B (Pixel 7 `panther`) hardware UI/audio adapters are wired.
2. **Mandatory audit sanitization at the `tool.call` boundary (`ToolAuditSanitizer`):**
   - Both `TurnService.callTool` and `TypedChat.callTool` sanitize `args` and `result` through `ToolAuditSanitizer` before calling `audit.record(...)`, while still returning the full result to the session over Binder.
   - `M2ToolBridge.handleNotificationsRead` forwards `released_high_risk` to `SharedConversation` for task-end redaction (`M2-CTX-01`), while `ToolAuditSanitizer` replaces `released_high_risk` with `released_high_risk_count` and strips notification contents, reply bodies, memory facts, scratchpad notes, camera answers, and VTB payloads from `audit.jsonl`.
3. **Complete M2 undo & owner audit summary (`M2-UNDO-01`, M2 epic `#2`):**
   - `FastTools.volumeSet` emits `ReversibleSetting.volume` on `FastTools.Result.undoRecord` (recorded in `UndoJournal` by `TurnService` and `TypedChat`), and `M2ToolBridge` exposes `dnd_set` (with readback + undo) and `audit_today` (backed by `AuditSummaryReader` + atomic `AuditChain.Writer.snapshot(long)`).

## Consequences

- **Positive:** Every comms act routed through `TrustedPath` (`comms.reply`, `comms.send`) now shares one mode-synced `OriginGate`, one sealed `DeferQueue`, and one fail-closed `TrustedPath` router; `M2-CTX-01` works cross-UID end-to-end without leaking OTPs or notification contents into `audit.jsonl`; `M2-UNDO-01` covers all three required settings (volume, DND, brightness); and owners can ask "what did you do today" with atomic tamper-evident chain verification.
- **Negative:** Live spoken/typed confirmation UX on hardware still requires binding Android house-voice TTS/VAD and typed confirmation UI adapters to `ActuatorTrustCoordinator` (fails closed until wired on Phone B).
- **Follow-up:** Bind Android house-voice TTS/VAD, typed confirmation UI, and carrier `SmsManager`/`JobScheduler` adapters (`#443` Phase 2) once Phone B (Pixel 7 `panther`) returns from screen repair.

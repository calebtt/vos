# ADR-0004: Failed-Text Resend v1 Architecture (#348)

- **Status:** Accepted
- **Date:** 2026-12-04
- **Related:** #2, #148, #154, #340, #348, `docs/design/failed-text-resend.md`

## Context

`docs/design/failed-text-resend.md` (#348) defines VOS's flagship M2 phone-control and trust workflow: detecting a text message that failed to send, asking the owner in an `owner_turn`, arming a persisted one-time resend job, double-checking for duplicates when cellular service returns, dispatching once through the §5.5 trusted path, and writing a fail-closed hash-chained audit trail (#154, #340).

Implementation was blocked on eight open design questions in `docs/design/failed-text-resend.md` §8 (expiry, scope, default SMS role, dispatch timing vs presence, queued/outbox hold-off, proactive ask behavior, mutating original provider rows, and multipart/MMS handling).

## Decision

Resolve all eight open questions for **v1** with security-first, zero-new-dependency defaults that preserve TARGET-PLAN §5.5 (trusted path), §5.6 (origin), and §5.7 (owner presence):

1. **Expiry:** `24 hours` from owner approval. On expiry, remove the job, audit `resend.expired`, and notify the owner.
2. **Scope:**
   - **Resendable in v1:** SMS (including multipart SMS via `SmsManager.divideMessage` / `sendMultipartTextMessage`) backed by either VOS's own `sentIntent` send record or a verified `Telephony.Sms` provider row.
   - **Notify-only in v1:** RCS, third-party messaging apps (Signal/WhatsApp/etc.), and MMS attachments. When only a "Not sent" notification is observed without a matching SMS provider row, VOS may inform the owner that the app reported a failure, but MUST NOT offer or execute a resend (notification text is untrusted input under P4 / M2-INJ-01 and must never become `comms.send` arguments).
3. **Default SMS role & restricted SMS permissions:** **Observe-only in v1** (VOS does NOT claim `ROLE_SMS`, avoiding carrier/backup/spam ownership on a pre-1.0 phone and mitigating the cross-app retry race via §5's two-point dedupe check).
   - Real carrier detection and resend require Android hard-restricted `READ_SMS` + `SEND_SMS` permissions: on **Tier P**, these are pre-granted via `/product/etc/default-permissions/vos.xml` (`TARGET-PLAN.md` §4.4); on **Tier S dev installs**, `adb install` allowlists restricted permissions; on **ordinary Tier S sideloads** without those grants, the feature degrades cleanly to notify-only.
   - Phase 1 implementation (core state machine, durable store, dedupe engine, TrustedPath/Audit integration, and fixture `comms.send` sink) adds **zero** manifest permissions to `actuator` (keeping Tier S release at 7 permissions). Adding `READ_SMS` + `SEND_SMS` for real carrier SMS is deferred to the carrier-wiring PR (`device: sim_phone`, `delayed: until_8a`) and will update the actuator permission allowlist and README counts explicitly.
4. **Dispatch timing (owner presence):** **DEFERRED until next owner-present turn after service returns.** Preserves §5.5 step 5 and §5.6: a scheduled job (`schedule:<id>`) never dispatches an irreversible `comms.send` unattended in the owner's pocket. Any future unattended pre-authorized resend requires a dedicated superseding ADR.
5. **Queued/outbox hold-off:** `2 minutes` with no cellular service (or explicit `MESSAGE_TYPE_FAILED` immediately) before offering a resend for a `QUEUED` / `OUTBOX` row, avoiding races with the default app's own immediate retries.
6. **Proactive ask behavior:**
   - In `Full` mode: surface a quiet actuator notification/card that the owner can open into an `owner_turn`.
   - In `Quiet` or `Paused` mode: hold silently and surface at the next owner turn (or on resume from `Paused`).
7. **Original failed provider row:** **Leave untouched.** VOS does not delete or mutate another app's SMS provider rows after a successful resend.
8. **Implementation constraints:**
   - Use platform APIs only (`JobScheduler` with persistence, `TelephonyCallback` for cellular service-state fast path, `ContentObserver` on `Telephony.Sms`, `SmsManager`) — **zero external Gradle dependencies** in `:actuator`.
   - Fail closed on `JsonlAudit.writable()`: if the intent audit line cannot be written, neither job arming nor resend dispatch executes.
   - All automated tests (JVM, emulator, and Phone B) use a fixture `comms.send` sink; real carrier SMS stays `device: sim_phone` (`delayed: until_8a`).

## Consequences

- **Positive:** Unblocks immediate Phase 1 M2 core/fixture-sink implementation without expanding `:actuator` dependencies, taking `ROLE_SMS`, changing Tier S's 7 release permissions yet, or weakening §5.5–§5.7 security invariants.
- **Negative:** Leaves a narrow sub-second duplicate-send window if another SMS app retries between VOS's final pre-dispatch provider read and `SmsManager` dispatch; resends wait until the owner is present after reconnect; ordinary Tier S sideloads without restricted SMS grants are notify-only; later carrier SMS wiring will increase `actuator`'s release permission count by 2 (`READ_SMS`, `SEND_SMS`).
- **Follow-up:** Open an M2 implementation issue linked to #348 and #148, and implement the actuator-side `FailedTextResendManager` + `ResendStore` + `ResendJobScheduler` + fixture-sink test suite.

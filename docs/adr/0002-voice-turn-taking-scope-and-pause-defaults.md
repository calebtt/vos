# ADR-0002: Voice Turn-Taking Scope and Pause-Policy Defaults

- **Status:** Accepted
- **Date:** 2026-12-04
- **Related:** #80, #82, #247, #265, Decision 31, Decision 48

## Context

VOS currently uses xAI's realtime voice endpoint (`grok-voice-3.0`) with vendor-side `server_vad`. VOS does not run its own endpointer; it only configures `silence_duration_ms` and `prefix_padding_ms` per owner patience tier (`standard`, `long`, `extra_long`) in `session/src/main/res/raw/model_policy.json`.

A 21-trial pause sweep on Pixel 8a (Android 17, 2026-12-04, synthetic TTS in a closed cabinet, one trial per cell) showed:
- Speech-end to first audio stayed flat at 0.43–0.66 s (median 0.52 s) across patience settings.
- `standard` (600 ms) held a 0.5 s mid-sentence pause and cut off at 0.8 s.
- `long` at the previous default (1200 ms) held 0.8 s and 1.2 s pauses but cut off at 1.5 s; `long` at 1500 ms held 0.8 s, 1.2 s, and 1.5 s cleanly.
- `extra_long` (2000 ms) was clean across tested pauses.

On echo / barge-in, platform AEC + NS produced **0/10 false barge-ins** on both Phone B (2026-11-02, #308) and Pixel 8a (2026-12-04, #265, 6.5 dB residual at 60% volume in a cabinet, though cold-start convergence took 6 turns and the raw-mic control was invalid due to cabinet noise).

Continuing to tune vendor `server_vad` silence timers on synthetic TTS has reached sharply diminishing returns and diverts engineering from VOS's core differentiators: phone control, strict two-UID permissions, trusted path, and verifiable audit.

## Decision

1. **Update `long` patience default to `1500 ms` while keeping `"provisional": true`:**
   - Set `turn_detection.long.silence_duration_ms` from `1200` to `1500` in `session/src/main/res/raw/model_policy.json` (keeping `standard` at `600 / 300 ms` and `extra_long` at `2000 / 400 ms`). Implemented in companion PR #442.
   - Retain `"provisional": true` because the 2026-12-04 sweep was a single-pass synthetic cabinet run rather than a full Phone B real-speech sweep.
2. **Stop further silence-timer tuning sweeps in M1:**
   - Do not run additional synthetic silence-length sweeps, and do not run the unapproved paid Android 16 emulator turn-detection sweep.
   - Revisit silence defaults only if real daily-use telemetry surfaces concrete cut-off or lag failures.
3. **Defer actuator-side VAD out of M1 and keep `#265` non-blocking:**
   - Do not build a custom actuator-side VAD in M1 while platform AEC holds 0/10 false barge-ins against Decision 31's <=2% target.
   - Keep a single narrow, non-blocking hardware validation open on `#265`: one quiet open-room 10-turn rerun (including a valid quiet-room raw-mic control) during a future daytime hardware session.
4. **Pivot active engineering to phone control and trust (M2):**
   - Prioritize failed-text resend (ADR-0004 / #348), M2 trusted-path / comms wiring, and M2-CTX-01 end-of-task high-risk string redaction (#277).

## Consequences

- **Positive:** Eliminates the observed 1.5 s pause cut-off on `long`, halts low-leverage paid API spend on vendor VAD timers, and focuses implementation capacity on VOS-unique phone control and security capabilities.
- **Negative:** Cold-start AEC convergence (#265) remains an open observation until an open-room rerun; `model_policy.json` turn-detection values stay marked provisional until real-speech confirmation.
- **Follow-up:** Merge companion PR #442 (`1200 -> 1500 ms` in `model_policy.json` + `ModelPolicyTest.java`), and update issues #82, #247, and #265.

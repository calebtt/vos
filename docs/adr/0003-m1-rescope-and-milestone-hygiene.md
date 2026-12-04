# ADR-0003: M1 Re-Scope (M1a/M1b) and Milestone Hygiene

- **Status:** Accepted
- **Date:** 2026-12-04
- **Related:** #69, #72, #73, #80, #82, #118, #146, #259, #277, #308, #338, Decision 40

## Context

`docs/TRACKING.md` (#338) documented five M1 acceptance rows that cannot pass as written in M1 because specific legs depend on later milestones:
- `M1-CHAT-01` (#69): Quiet/Paused legs require M2 agent modes (`M2-MODE-01`).
- `M1-TEAM-03` (#72): Paused/presence vetoes and Planner/Vision conflicts require M2/M3.
- `M1-IND-01` (#118): `ui_step` and escalation legs require M3.
- `M1-TASKLOG-01` (#73): Inbound VTB task and masked screen frames require M3/M5.
- `M1-TEAM-02` (#146): Concurrent Planner/Vision/Operator load requires M2–M4.

Meanwhile, M1's original provisional target date passed while Phone B (`panther`) has been out for screen repair. As of 2026-12-04, GitHub holds 199 open issues (111 labeled `status:implemented-jvm`), and report-only turn-taking items (#80, #82, #265) still appear to block M1 closure even after ADR-0002 pivoted focus to M2 phone control and trust.

## Decision

1. **Split M1 exit criteria cleanly into M1a and M1b:**
   - **M1a (Tier S core):** Core Tier S voice, Binder auth, hash-chained audit, fast tools, typed chat, indicator, context budget, and egress (`auth-01`, `aud-02`, `turn-pipes`, `voice-roundtrip`, `fast-tools`, `key-01`, `model-02`, `chat`, `indicator`, `context-budget`). Evidence is tracked honestly by tier: keyless suites passed as emulator pre-checks (API 35/36), `turn-pipes`/`voice-roundtrip`/`fast-tools`/`chat` passed as non-destructive stock Android 17 Pixel 8a pre-checks (2026-12-04, not GrapheneOS acceptance), earlier partial runs passed on Phone B (#308, 2026-11-02), and full GrapheneOS Phone B acceptance (`M1-NOGOOG-01`) remains pending Phone B's return.
   - **M1b (deferred cross-milestone legs):** Move the five blocked legs from `docs/TRACKING.md` out of M1a exit and track them under the milestones that own their dependencies (Quiet/Paused & presence vetoes -> M2; `ui_step`/escalation & frame redaction -> M3; inbound VTB task -> M5).
   - **Report-only turn-taking (#80, #82, #265):** Explicitly non-blocking for M1a exit per ADR-0002.
2. **Reconcile `#259` (Assistant Role):**
   - Honor the owner's 2026-10-21 waiver of manual Settings-tap / long-press / gesture-navigation legs (mechanical checks already passed on Phone B via `assistant.sh`).
   - Keep only leg (d) — VOS operating cleanly through the QS tile and typed chat when it does *not* hold `ROLE_ASSISTANT` — as the remaining check to close `#259`.
3. **Preserve high-value security invariants and hardware discipline:**
   - **Keep M2-CTX-01 (#277):** High-risk strings (such as one-time codes) released during a task MUST become placeholders in kept conversation/summary context when the task ends.
   - **Hold Decision 40 on spare hardware:** Do not order a spare phone (Phone C remains deferred) unless Phone B's repair is indefinitely delayed.
   - **Keep the nightly emulator routine paused** until active device-side regressions warrant re-enabling it.
4. **GitHub issue hygiene:**
   - Reconcile stale/misaligned issues (`#247`, `#308`, `#82`, `#259`) with accurate links to ADR-0002/0003 and open a dedicated M2 implementation issue for failed-text resend (#348 / ADR-0004).

## Consequences

- **Positive:** Restores an honest, achievable M1a exit bar without misclassifying stock-OS or emulator pre-checks as GrapheneOS acceptance; removes phantom blockers caused by M2/M3/M5 dependencies.
- **Negative:** M1b deferred legs must remain explicitly tracked in M2/M3/M5 so no coverage is silently dropped.
- **Follow-up:** Update `docs/DEVICES.md` (recording stock Android 17 sideload testing separately from GrapheneOS Phone A/B targets) and perform the GitHub issue hygiene pass.

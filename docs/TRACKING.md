# Tracking

## Source of truth

**GitHub `calebtt/vos` is the source of truth** for the plan (`docs/`), issues, milestones, and decisions. Every other copy — the desktop clone (`~/vos`), the copy on the data disk (`vos/`), and agent box copies under `/workspace/vos` — is a cache. Edit by committing to `main` (git push or the GitHub API), then pull the caches. If a cache and GitHub disagree, GitHub wins; never hand-merge a stale cache back over `main`.

Work is tracked with GitHub issues, labels, parent/child (sub-issue) links, and **native GitHub Milestones M0–M7** (every issue is attached to one, so the Milestone filter works). The `milestone:Mn` labels are kept as secondary tags.

## Structure

- **Milestones = epic issues.** One parent issue per milestone M0–M7 (`M0 — Ground` … `M7 — Sandboxed skills`). The body holds the goal/scope and the acceptance-test table from `TARGET-PLAN.md` §6. An epic closes when every acceptance test passes.
- **Spikes = child issues.** One issue per spike in the register (`TARGET-PLAN.md` §6.0, S-01 … S-44, plus S-03b, S-UI-TREE and S-UI-LAT), attached as a sub-issue of the milestone epic that needs it; post-1.0-lane and backlog spikes (S-39, S-UI-TREE, S-UI-LAT, S-44) attach to a "Post-1.0 lane" or "Backlog" issue instead. **Open item of 2026-10-18, corrected 2026-11-10:** spikes S-40–S-44 have issues: S-40 #113, S-41 #114, S-42 #115, S-43 #116, S-44 #117 (the spike register, `TARGET-PLAN.md` §6.0). The tests added on 2026-10-17/18 (decisions 30–37, M5-QUERY-01, M3-UI-05a/b, M3-ESC-01b) carry issue numbers in the plan's test tables too (M5-QUERY-01 #110, M3-UI-05a #103, M3-UI-05b #104, M3-ESC-01b #89). Each spike body has Claim, Pass criteria, Fallback, and Needed by. A spike closes with a report in `docs/spikes/S-nn.md` saying pass, or which fallback was taken.
- **Work items** are opened as further child issues of an epic once the spike that gates them has landed.
- **Day 0** has its own issue (`day-0`) for the pre-M0 cleanup and ordering (§8).
- Big fork choices get a short ADR entry in `docs/DECISIONS.md`.

## Landed ahead of its milestone (2026-11-10, #338; updated 2026-12-04)

- **Audit hash chain, owner summary, and undo journal (M2 scope "Audit v2", #154, #155, #2).** `AuditChain` and `JsonlAudit` in `ipc` chain every audit line to `prev`; `AuditChain.Writer.snapshot(long)` + `AuditSummaryReader` (`audit_today`) deliver "what did you do today" with atomic tamper verification (#446); `UndoJournal` covers volume (`FastTools`), DND (`dnd_set`), and brightness (`screen_brightness`) (#446). Remaining: audit rotation, export, and Phone B hardware runs.
- **High-risk redactor & cross-UID hand-off (M2-CTX-01, #276, #277).** `SharedConversation.afterTurn` synchronously redacts explicit `released_high_risk` and labeled OTPs before compaction and next-turn seeding (#444); `M2ToolBridge.handleNotificationsRead` forwards actuator-extracted `released_high_risk` while `ToolAuditSanitizer` scrubs sensitive tool payloads from `audit.jsonl` (#447). Remaining: on-device Phone B eval verification.
- **Unified actuator trust coordinator & Failed-Text Resend v1 core (#148–#153, #157, #348, #443, ADR-0004, ADR-0005).** `ActuatorTrustCoordinator` unifies app-wide `OriginGate`, Keystore-sealed `DeferQueue`, and `TrustedPath` across `M2ToolBridge` (`notifications_reply`), `FailedTextResendManager` (`comms.send`), `ModeController`, `TurnService`, and `TypedChat` (fail-closed until Android TTS/VAD/UI and carrier adapters are bound on Phone B / SIM hardware).

## M1 tests with legs that need later milestones (2026-11-10, #338)

Five rows of the M1 acceptance table (`TARGET-PLAN.md` §6, M1) cannot pass in M1 as written. Each has legs M1 can test and legs that need work the plan puts in a later milestone, or roles that are stubs in M1. Splitting these rows into an M1 part and a later part is the owner's decision and is not made here. No test text and no date is changed.

| Test | Leg that cannot run in M1 | What the plan says it needs |
|---|---|---|
| M1-CHAT-01 (#69) | "repeat in Quiet; try in Paused" | Agent modes Full / Quiet / Paused are M2 scope (decision 20, M2-MODE-01) |
| M1-TEAM-03 (#72) | The Paused veto, and the veto for an irreversible class without owner presence; also "Planner and Vision propose conflicting next steps" | Agent modes and presence (§5.7) are M2 scope; Planner and Vision are stubs in M1 (§3.7 "v0 shape", §9 Q21) |
| M1-IND-01 (#118) | "a `ui_step` call, an escalation" | The cloud `ui_step` and its bounded escalation are M3 scope (decisions 26 and 30). M1 scope's agent team line does list "escalation through ModelRouter", but §3.2.1's M1 line names `chat_voice` and `offline_grammar`, and it defines escalation for `vision_step` and `ui_step` |
| M1-TASKLOG-01 (#73) | "one inbound VTB/app-agent task"; the stored frames of the fixture screen (IME masked, notification contents stripped, secure regions as wireframe) | Inbound `IVosAgent` and `agent.goal` are M5 scope; screenshot capture and redaction are listed in M3 scope, and M1 scope lists no screen capture |
| M1-TEAM-02 (#146) | "with Planner, Vision, and Operator busy" | Planner and Vision are stubs or thin wrappers in M1 and grow in M2–M4 (§3.7 "v0 shape") |

## Labels

| Label | Meaning |
|---|---|
| `spike` | A device claim that must be proven before anything depends on it |
| `gate` | Blocks a milestone decision (e.g. the M0 platform/audio decisions, M4 exit) |
| `day-0` | Pre-M0 cleanup and ordering |
| `audio` | AudioPlane, mic, routing, duplex |
| `platform` | Image, OTA, signing, Graphene/Android platform behavior |
| `security` | Keys, auth, egress, trusted path |
| `milestone:M0` … `milestone:M7` | Which milestone the issue belongs to |

Source of truth for claims and pass criteria is `docs/TARGET-PLAN.md`; if an issue and the plan disagree, fix the plan first, then the issue.

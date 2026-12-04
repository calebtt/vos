# VOS Architectural Decision Records (ADRs)

This directory is the version-controlled Architectural Decision Record for VOS. Every significant architectural, security, governance, or milestone-scope decision is recorded here as an immutable numbered document (`NNNN-kebab-case.md`).

M0 platform and audio spike gates (`D-M0-04`, `D-M0-05`) remain tracked in [`docs/DECISIONS.md`](../DECISIONS.md) until their Phone B spikes run; all project-wide architectural and process decisions live here and are validated on every PR by `ci/policy_check.py`.

## Index

| ID | Title | Status | Date | File |
|---|---|---|---|---|
| ADR-0001 | Development Governance, Mandatory Cross-Model PR Review, and ADR Lifecycle | Accepted | 2026-12-04 | [0001-governance-cross-model-review-and-adr.md](0001-governance-cross-model-review-and-adr.md) |
| ADR-0002 | Voice Turn-Taking Scope and Pause-Policy Defaults | Accepted | 2026-12-04 | [0002-voice-turn-taking-scope-and-pause-defaults.md](0002-voice-turn-taking-scope-and-pause-defaults.md) |
| ADR-0003 | M1 Re-Scope (M1a/M1b) and Milestone Hygiene | Accepted | 2026-12-04 | [0003-m1-rescope-and-milestone-hygiene.md](0003-m1-rescope-and-milestone-hygiene.md) |
| ADR-0004 | Failed-Text Resend v1 Architecture (#348) | Accepted | 2026-12-04 | [0004-failed-text-resend-v1-architecture.md](0004-failed-text-resend-v1-architecture.md) |
| ADR-0005 | Unified Actuator Trust Coordinator and Tool-Call Audit Redaction | Accepted | 2026-12-04 | [0005-unified-actuator-trust-and-audit-redaction.md](0005-unified-actuator-trust-and-audit-redaction.md) |

## Automated CI Validation (`ci/policy_check.py` `check_adrs`)

Every push and PR automatically enforces:

1. **Clean directory & sequential numbering:** Every entry in `docs/adr/` other than `README.md` must be a top-level file matching `NNNN-kebab-case.md`, numbered sequentially `0001..N` with no gaps, duplicates, stray files, or subdirectories.
2. **Required header metadata:**
   - First non-empty line is `# ADR-NNNN: <Title>` matching the file's number.
   - `- **Status:** Proposed | Accepted | Superseded | Deprecated`
   - `- **Date:** YYYY-MM-DD` (valid calendar date)
   - `- **Superseded-by:** ADR-MMMM` is required (and must reference an existing non-self ADR) when `Status` is `Superseded`, and forbidden otherwise.
3. **Required sections:** `## Context`, `## Decision`, and `## Consequences`.
4. **Index parity:** Every ADR file under `docs/adr/` must appear once in the index table above with matching ID, title, status, date, and filename, with no stale rows.

## Process Policy (Enforced by Review)

- **Immutability:** Once `Accepted`, an ADR is not silently rewritten to reverse its decision; supersede it with a new numbered ADR and mark the older record `Superseded` with `- **Superseded-by:** ADR-MMMM`.

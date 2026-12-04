# VOS Architectural Decision Records (ADRs)

This directory is the version-controlled Architectural Decision Record for VOS. Every significant architectural, security, governance, or milestone-scope decision is recorded here as an immutable numbered document (`NNNN-kebab-case.md`).

M0 hardware spike gates (`D-M0-04` platform, `D-M0-05` audio) remain tracked in [`docs/DECISIONS.md`](../DECISIONS.md) until their Phone B spikes run; all project-wide architectural and process decisions live here and are validated on every PR by `ci/policy_check.py`.

## Index

| ID | Title | Status | Date | File |
|---|---|---|---|---|
| ADR-0001 | Development Governance, Mandatory Cross-Model PR Review, and ADR Lifecycle | Accepted | 2026-12-04 | [0001-governance-cross-model-review-and-adr.md](0001-governance-cross-model-review-and-adr.md) |
| ADR-0002 | Voice Turn-Taking Scope and Pause-Policy Defaults | Accepted | 2026-12-04 | [0002-voice-turn-taking-scope-and-pause-defaults.md](0002-voice-turn-taking-scope-and-pause-defaults.md) |
| ADR-0003 | M1 Re-Scope (M1a/M1b) and Milestone Hygiene | Accepted | 2026-12-04 | [0003-m1-rescope-and-milestone-hygiene.md](0003-m1-rescope-and-milestone-hygiene.md) |
| ADR-0004 | Failed-Text Resend v1 Architecture (#348) | Accepted | 2026-12-04 | [0004-failed-text-resend-v1-architecture.md](0004-failed-text-resend-v1-architecture.md) |

## Lifecycle & Validation Rules

`ci/policy_check.py` (`check_adrs`) enforces on every build and PR:

1. **Sequential numbering:** ADR files match `NNNN-kebab-case.md` starting at `0001` with no gaps or duplicate numbers.
2. **Required header metadata:**
   - H1 title: `# ADR-NNNN: <Title>` matching the file's number.
   - `- **Status:** Proposed | Accepted | Superseded | Deprecated`
   - `- **Date:** YYYY-MM-DD`
   - When `Status` is `Superseded`, `- **Superseded-by:** ADR-MMMM` must reference an existing ADR.
3. **Required sections:** `## Context`, `## Decision`, and `## Consequences`.
4. **Index parity:** Every ADR file under `docs/adr/` must appear in the index table above with matching ID, status, and filename, and no stale entries may remain.
5. **Immutability:** Once `Accepted`, an ADR is not silently rewritten to reverse its decision; supersede it with a new numbered ADR and mark the older record `Superseded`.

# ADR-0001: Development Governance, Mandatory Cross-Model PR Review, and ADR Lifecycle

- **Status:** Accepted
- **Date:** 2026-12-04
- **Owners:** Caleb (project owner), AI Lead Architect

## Context

VOS is a security-sensitive Android OS session layer with strict two-UID separation (`com.vos.actuator` with zero `INTERNET` and zero external Gradle dependencies; `com.vos.session` with cloud egress and zero sensor/actuation privileges). As day-to-day planning, implementation, and PR delivery shift primarily to AI-assisted engineering, two risks increase sharply:

1. **Single-model blind spots:** When the same model writes and self-reviews a PR, subtle security boundary, policy, or Android platform assumptions can pass unnoticed (as demonstrated in Wave 19, where independent cross-model review caught Tier P privapp allowlist vs APK manifest drift and Android SDK protection-level mismatches).
2. **Architectural drift across sessions:** Without a single version-controlled, CI-checked Architectural Decision Record, strategic decisions scattered across issues, handoff notes, and PR descriptions become stale or contradictory.

## Decision

1. **Mandatory cross-model PR review for AI-authored PRs:** Every AI-authored pull request for VOS MUST be reviewed by a **different AI model family** from the model family that authored it (for example, PRs authored by Gemini are reviewed by Grok and/or Claude; owner-authored PRs may request review at the owner's discretion) before merging.
   - Review verdicts (`VERDICT: LGTM` or `VERDICT: REQUEST_CHANGES`) and reviewer model attribution MUST be posted as PR comments on GitHub.
   - Every blocking finding MUST be resolved and re-verified before squash-merging on green CI.
2. **Version-controlled, CI-validated ADRs:** All project-wide architectural, security, governance, and milestone-scope decisions are recorded under `docs/adr/NNNN-*.md` and indexed in `docs/adr/README.md`.
   - `ci/policy_check.py` validates ADR numbering, status values, required sections, supersession links, and index parity on every push and PR.
   - M0 platform and audio spike gates (`D-M0-04`, `D-M0-05`) remain in `docs/DECISIONS.md` and link to `docs/adr/`.
3. **Standing operational guardrails (non-negotiable across all tooling):**
   - Never commit secrets, API keys, hostnames, home paths, device serials, or personal data to the public repository.
   - AI agents never flash, unlock, relock, or wipe any phone. All destructive steps on Phone B (`panther`), and any future Tier P flash of Phone A (`akita`) after Phone B's soak passes (Decisions 40–41), require the owner's own hands.
   - Paid cloud voice evals (`GROK_API_KEY`) run only when voice code changes and with explicit owner approval.
   - Sound-producing tests run only 08:00–22:00 local time unless explicitly waived by the owner.

## Consequences

- **Positive:** Catches cross-layer policy/platform regressions before merge; gives any human or AI contributor an authoritative, CI-verified decision history.
- **Negative:** Adds 2–5 minutes of review latency per PR wave and requires maintaining `docs/adr/` whenever architectural direction changes.
- **Follow-up:** Update `CONTRIBUTING.md`, `docs/DECISIONS.md`, and `README.md` to reference `docs/adr/` and the cross-model review rule.

# Contributing

VOS is pre-1.0 and follows [`docs/TARGET-PLAN.md`](docs/TARGET-PLAN.md) and the version-controlled Architectural Decision Records in [`docs/adr/`](docs/adr/README.md). Bug reports and ideas via issues are welcome. Pull requests are not being accepted from outside contributors yet except by prior agreement in an issue. Contributions are licensed under Apache-2.0.

## Mandatory Engineering & Review Rules (ADR-0001)

- **Cross-model PR review:** Every AI-authored PR MUST be reviewed by a **different AI model family** than the model family that authored it, with the review verdict (`VERDICT: LGTM` / `VERDICT: REQUEST_CHANGES`) and reviewer attribution posted on the PR before merging on green CI.
- **Architectural Decision Records:** Any architectural, security, governance, or milestone-scope change MUST add or supersede an ADR in [`docs/adr/`](docs/adr/README.md). `ci/policy_check.py` enforces ADR schema, numbering, supersession links, and index parity on every push/PR.
- **Public-repo hygiene:** Never include secrets, API keys, hostnames, home paths, device serials, or personal data in issues, PRs, logs, or test fixtures.
- **Hardware & spend safety:** AI agents never flash, unlock, relock, or wipe any phone; destructive steps on Phone B (`panther`), and any future Tier P flash of Phone A (`akita`) after Phone B's soak passes, require the owner's own hands. Paid cloud voice evals run only when voice code changes and with explicit owner approval.

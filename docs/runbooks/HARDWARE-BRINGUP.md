# Pixel 7 (`panther`) / Pixel 8a (`akita`) Hardware Bring-Up Runbook

> **Canonical Day-1 runbook:** [`docs/runbooks/phone-arrival.md`](phone-arrival.md) (`#345`) is the single ordered bring-up procedure for Phone B (`panther`) — covering host pre-flight, build/unlock-ability checks (`M0-06`), backups, the M0 gate spikes (`S-01`, `S-03`, `S-27a`), Play removal (`M1-NOGOOG-01`), Tier S keyless & release-signed pair checks, live keyed/daytime M1 voice runs, pause sweep (`#247`), and Tier P `vos-tier-p` promotion (`:actuator:assembleTierP`, `M4-PRIV-01`, `M4-IMG-01/02`).
>
> Follow [`DAY0.md`](DAY0.md) first for workstation keys, data disk, and device enrollment (`docs/DEVICES.md`). Phone A (`akita`) waits until Phone B's Tier P soak passes (`docs/DEVICES.md`).

This file is kept as a stable link redirect so older docs and GitHub issue references continue to resolve to [`phone-arrival.md`](phone-arrival.md).

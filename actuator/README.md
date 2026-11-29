# actuator — `com.vos.actuator`

Trusted computing base for sensors, audio, UI actuation, local tools, and encrypted owner secrets ([TARGET-PLAN.md](../docs/TARGET-PLAN.md) §3.1, §5.2).

## Trust Boundary & Invariants (enforced by `:policyCheck`)

- **No network:** `android.permission.INTERNET` is stripped from the merged manifest (`tools:node="remove"`).
- **Zero external Gradle dependencies:** depends only on `:ipc`, `:vtb-sdk`, and the Android SDK.
- **Strict Binder auth:** `ActuatorService` (`IVosActuator`) checks `com.vos.permission.SESSION`, exact caller package, matching signing certificate, and `BinderGuard` grants before reading arguments; refusals are hash-chain audited to `files/audit/audit.jsonl`.
- **Fail-closed audit & mode gates:** state-changing actions refuse when the audit log is unwritable or when `ModeController` is `PAUSED`; `mode_set` is never exposed to the networked session.
- **Release APK surface:** pinned in [ci/README.md](../ci/README.md) (7 permissions, 8 exported components).

## Entrypoints & Package Map

- **Composition root & Android adapters** (`com.vos.actuator`): `ActuatorApp`, `ActuatorService`, `TurnService`, `TypedChat`, `AudioPlane`, `FastTools`, `M2ToolBridge`, `VtbRuntimeBridge`, `RoleWatch`, `BootCheck`, `NotificationsService`, `SummonTile`, `Indicator`, and `Android*` platform adapters.
- **Subpackages** (`src/main/java/com/vos/actuator/`):
  - `audio/`, `wake/` — audio focus, playback capture ring buffer, app-assist stop guard, wake-word AEC/settings.
  - `ui/`, `flow/`, `vision/`, `worklog/`, `teach/`, `a11y/` — Accessibility observation/execution, multi-window codec, taint tracking, work log, owner takeover, thermal guard, teach-by-demonstration, screen-reader coexistence.
  - `vault/`, `memory/`, `trust/`, `mode/`, `locked/`, `sessionguard/` — Keystore AES-GCM `OwnerVault` & `OwnerMemory`, `OwnerPresence`, `ModeController`, locked-screen allowlist, unlock presence lease.
  - `screen/`, `timer/`, `comms/`, `files/`, `sensors/`, `tools/`, `undo/`, `recovery/`, `update/` — screen power/brightness, offline DE timers, notification read/reply, files, typed device queries, camera look, scratchpad, undo journal, OTA channel policy.

## Source of Truth & Verification

- **Authoritative spec:** [docs/TARGET-PLAN.md](../docs/TARGET-PLAN.md)
- **Manifest & policy lists:** [src/main/AndroidManifest.xml](src/main/AndroidManifest.xml), [ci/](../ci/README.md)
- **Tests:**
  ```bash
  ./gradlew :actuator:testDebugUnitTest policyCheck
  ```
- **Live emulator/device smoke:** see [eval/README.md](../eval/README.md) (`eval/pixel7-smoke.sh`, `eval/m1/auth-01.sh`, `eval/m3/ui-vault-smoke.sh`).

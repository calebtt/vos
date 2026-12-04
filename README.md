# VOS

> **Status: pre-1.0, experimental.** VOS is under active development. Interfaces, plans and build steps change without notice, and it is not yet safe for daily use. Do not flash it onto a phone you depend on. Issues are welcome; see [CONTRIBUTING.md](CONTRIBUTING.md) before sending a PR. Report security problems privately per [SECURITY.md](SECURITY.md).

VOS is an AI-operated Android session layer on GrapheneOS, with the Pixel 7 (`panther`) as the main dev and flash device and the Pixel 8a (`akita`) as the second, first-class target. You talk, and the agent runs the phone: apps, media, settings, messages, and the audio itself, including driving in-app assistants (for example the assistant button in Google Maps) over its own duplex audio channel. When you ask, that same agent also helps harden privacy — review permissions in the Settings UI, inspect VOS's declared egress, and set another app's Network/Sensors toggles and scopes (catastrophic "yes") or whether sandboxed Play is installed in the Owner profile — using the privileges the plan already gives it.

- **Strict UID split:** `com.vos.session` (voice session, cloud planner, model routing, egress; 3 permissions, 0 sensor/actuation privileges) and `com.vos.actuator` (privileged actuator: mic, audio plane, accessibility, tools, encrypted vault; **0 `INTERNET` permission**, **0 external Gradle dependencies**, 7 release permissions, 8 exported release components). `com.vos.sandbox` arrives at M7.
- **Tool bus:** VOS Tool Bus (VTB v0) in `:vtb-sdk` (0 external Gradle dependencies).
- **Tiers:** **S** (two apps on an unmodified phone), **P** (VOS Image: GrapheneOS OTA + VOS layer, re-signed with the owner's keys), **F** (VOS Fork: GrapheneOS from source with a short patch queue, only when needed).

## Status

Canonical per-test acceptance status lives in [docs/TESTS.md](docs/TESTS.md).

- **JVM & static policy gates (CI on every push/PR):** `1,200+` JVM unit tests passing across `:ipc`, `:vtb-sdk`, `:actuator`, and `:session`, plus `policyCheck` (Tier S `release`/`debug` + Tier P `tierP` APK permission/component/dependency/model-policy/privapp-map/Tier-P-manifest-parity/retired-name checks), `policyCheckTests` (95+ tests), `evalContractPythonTests`, offline eval `--self-test`s, pinned ShellCheck (`ci/fetch-shellcheck.sh`), and pinned `gitleaks` (`ci/fetch-gitleaks.sh`).
- **Headless emulator pre-checks (not in CI; pre-checks, not Phone B acceptance — see [eval/README.md](eval/README.md)):**
  - Keyless suites verified on **Android 15 (`vos_emu_lane_api35`) and Android 16 (`vos_emu_lane_api36`)**: `eval/pixel7-smoke.sh`, `eval/m1/auth-01.sh`, `eval/m1/aud-02.sh --control` (genuine virtual mic recording on API 36), `eval/m1/turn-pipes.sh`, `eval/m2/audit-01.sh --device`, `eval/m3/ui-vault-smoke.sh`, `eval/emulator/run-adapter-probe.sh` (16/16 + S-11), and `eval/m5/vtb-smoke.sh` (3/3 cross-UID auth/pinning/binder pre-check on API 36).
  - Workstation-local keyed runs (`voice-roundtrip`, `fast-tools`, `key-01`, `model-02`, `indicator`, `chat`, `context-budget`) previously passed locally on `vos_emu_lane_api35` (`eval/runs/` is gitignored and not reproduced in CI); live API re-validation against `session/src/main/res/raw/model_policy.json` is part of Day-1 bring-up.
- **Implemented Tier S core & partial M3–M6 seams:**
  - **M1–M2 (`:actuator`, `:session`, `:ipc`):** Bidirectional Binder auth (`BinderGuard`), hash-chained JSONL audit (`AuditFile`/`AuditChain`), `AudioPlane` (focus/announce/app-assist stop/wake route/AEC guards), `RoleWatch` + `AssistantRoleGuard`, `ModeController` (Full/Quiet/Paused), `OwnerPresence` (with off-looper panel touch forwarding), `ScreenControl` + main-looper `AndroidRevertScheduler`, `UndoJournal`, `TimerScheduler` (DE storage + `AndroidAlarmScheduler`), `OwnerMemory`, `NotificationReader`/`NotificationReplier`, `TypedChat`, `ContextBudget` compaction, live `SessionConductorWiring`, live `TurnTimingEvaluator` pause/cut-in telemetry in `XaiRealtimeBackend`, and 34 synced model-callable tools in `session/src/main/res/raw/fast_tools.json` (`mode_set` strictly excluded). Several M2 acceptance rows remain `partial`/`planned` pending Phone B hardware or fixture runs (see [docs/TESTS.md](docs/TESTS.md)).
  - **M3 (`:actuator`, `:session`, `eval/m3/`):** `UiAgentBridge` + `AndroidScreenPlatform` + `UiSafetyGate` + `OwnerVault` (Keystore AES-GCM + blind TOTP/password fill), live `TreeBlindnessAnalyzer` (including post-action `STALE_TREE` transition detection) and `HandsService` S-10 screenshot cooldown pacer, `FlowTaintEngine`, `WorkLog`, `TakeoverController`, `ThermalGuard` + `AndroidThermalReader`, `AppMemory`, `SkillLibrary`/`DemonstrationRecorder` (teach by demonstration), `AppInteropLadder`, `MapLookAroundPlanner`, `ColdUiAndHybridEvaluator`, `ScreenReaderSmokeEvaluator`, `UiStepRunner` with `UiObservationSanitizer` (`CloudMinimizer` + `HighRiskRedactor`), `HonestBarrierDetector`, `StepBudgetTracker`, bounded stuck-signal escalation (`M3-ESC-01`), and desktop `M3-IMG-01` compression sweep harness (`eval/m3/img_compression_sweep.py`). Third-party Top-N app runs remain hardware/Play-blocked.
  - **M4–M6 (contracts, policies, and partial seams — hardware & M5 integration pending):** `LockedCommandGate`, `WakeRoutePolicy`, `UnlockPresenceLease`, `PlaybackCaptureRingBuffer`, `OtaChannelPolicy`, `TypedDataQueryEngine` + `AndroidTypedDataQueryPlatform`, `CameraLookController`, `ScreenReaderCoexistencePolicy`, `DataFlowPageGenerator` (generated from `EgressAllowlist.hosts()`), `FleetAuditVerifier`, M4 Tier P Shell Contract (`eval/m4/shell_contract_p.py`) and Signature Task (`eval/m4/signature_tasks.py`) evaluators, the Tier P VOS Image builder (`image/build.sh`) + `vos-tier-p` overlay matched bidirectionally against `:actuator:assembleTierP`, and VTB v0 SDK/auth components (`:vtb-sdk`, `VtbRuntimeBridge`, `AndroidVtbCallerResolver`, and `eval/m5/vtb-smoke.sh` cross-UID auth/pinning pre-check — production `ActuatorApp` provider discovery, `BIND_VTB_PROVIDER` manifest declaration, and live Binder executor wiring remain M5 work).
- **Remaining:** On-device Android 17 / GrapheneOS hardware runs (StrongBox, real mic/AEC, radio/BT/audio-HAL, Tier P flash/relock, daytime live-mic), live `GROK_API_KEY` re-validation, M5 end-to-end VTB runtime wiring, and post-M4 Tier F decision (tracked with `status:needs-hardware` on GitHub issues; see [docs/runbooks/phone-arrival.md](docs/runbooks/phone-arrival.md)).

## Layout

| Path | What |
|---|---|
| [actuator/](actuator/README.md) | `com.vos.actuator` app: sensors, AudioPlane, Accessibility, tools, vault; 0 `INTERNET`, 0 external deps |
| [session/](session/README.md) | `com.vos.session` app: voice, planner, UI loop, egress allowlist; no sensors or actuation |
| [ipc/](ipc/README.md) | Shared AIDL contracts, `BinderGuard`, `PeerLink`, `AgentMsg`, hash-chained `AuditFile`; 0 external deps |
| [vtb-sdk/](vtb-sdk/README.md) | `com.vos.vtb` library for VTB v0 tool providers, conformance kit, and peer delegation; 0 external deps |
| [eval/](eval/README.md) | Headless Android emulator lane (`eval/emulator/`) and M1–M3 device/emulator acceptance harnesses |
| [ci/](ci/README.md) | Static policy check (M0-02), its allowlists, and negative tests |
| [image/](image/README.md) | VOS Image (Tier P) builder, owner-key script, overlays, Graphene OTA pins |

## Build & Verify

Needs JDK 21 and an Android SDK with `platforms;android-35` and `build-tools;35.0.0`. Point Gradle at the SDK with `ANDROID_HOME` or an ignored `local.properties` (`sdk.dir=/path/to/Android/Sdk`). Python 3 runs the policy check.

```bash
ci/fetch-gitleaks.sh        # optional locally: pinned, checksum-verified gitleaks into .tools/
ci/fetch-shellcheck.sh      # optional locally: pinned, checksum-verified ShellCheck into .tools/
./gradlew check :actuator:assembleRelease :session:assembleRelease
```

`check` runs unit tests, lint, the policy check over the built APKs (`policyCheck`), and its negative tests (`policyCheckTests`). Release APKs build unsigned unless a release key is supplied through `VOS_RELEASE_STORE_FILE`, `VOS_RELEASE_STORE_PASSWORD`, `VOS_RELEASE_KEY_ALIAS`, `VOS_RELEASE_KEY_PASSWORD` or an ignored `keystore.properties`; debug builds use the per-machine debug key, so the two certs always differ. Never commit a keystore. CI ([.github/workflows/ci.yml](.github/workflows/ci.yml)) runs the same command on every push and pull request with a throwaway release key and gitleaks required. Details: [ci/README.md](ci/README.md).

### Live Headless Emulator / Device Smoke

```bash
# Start a headless Android 15 emulator (created via eval/emulator/create-avd.sh):
eval/emulator/start-avd.sh 35
export ANDROID_SERIAL=emulator-5584

# Run core smoke & acceptance suites (works on emulator or USB-attached Pixel 7):
eval/pixel7-smoke.sh
eval/emulator/run-adapter-probe.sh
eval/m1/auth-01.sh
eval/m2/audit-01.sh --device
eval/m3/ui-vault-smoke.sh
```

## Docs

- [docs/TARGET-PLAN.md](docs/TARGET-PLAN.md) — the target plan (architecture, platform, security, milestones, spike register).
- [docs/AUDIO-DUPLEX-RESEARCH.md](docs/AUDIO-DUPLEX-RESEARCH.md) — research behind the AudioPlane and app-assistant duplex.
- [docs/TRACKING.md](docs/TRACKING.md) — how milestones, spikes, and labels map onto GitHub issues.
- [docs/DECISIONS.md](docs/DECISIONS.md) — M0 platform and audio spike gates (pending spikes).
- [docs/adr/README.md](docs/adr/README.md) — Version-controlled Architectural Decision Records (ADR-0001+, CI-validated).
- [docs/DEVICES.md](docs/DEVICES.md) — device enrollment (M0-06).
- [docs/spikes/](docs/spikes/) — spike report templates (S-01, S-02, S-03, S-07, S-08, S-27a).
- [docs/runbooks/DAY0.md](docs/runbooks/DAY0.md) — Day 0 setup runbook.
- [docs/runbooks/phone-arrival.md](docs/runbooks/phone-arrival.md) — Canonical Pixel 7 / 8a Day-1 hardware bring-up runbook.
- [docs/TESTS.md](docs/TESTS.md) — Canonical acceptance test and spike status registry.

## License

Apache-2.0: see [LICENSE](LICENSE) and [NOTICE](NOTICE). Report security problems as [SECURITY.md](SECURITY.md) describes; contributions follow [CONTRIBUTING.md](CONTRIBUTING.md).

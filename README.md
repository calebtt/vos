# VOS

> **Status: pre-1.0, experimental.** VOS is under active development. Interfaces, plans and build steps change without notice, and it is not yet safe for daily use. Do not flash it onto a phone you depend on. Issues are welcome; see [CONTRIBUTING.md](CONTRIBUTING.md) before sending a PR. Report security problems privately per [SECURITY.md](SECURITY.md).

VOS is an AI-operated Android session layer on GrapheneOS, with the Pixel 7 (`panther`) as the main dev and flash device and the Pixel 8a (`akita`) as the second, first-class target. You talk, and the agent runs the phone: apps, media, settings, messages, and the audio itself, including driving in-app assistants (for example the assistant button in Google Maps) over its own duplex audio channel. When you ask, that same agent also helps harden privacy — review permissions in the Settings UI, inspect VOS's declared egress, and set another app's Network/Sensors toggles and scopes (catastrophic "yes") or whether sandboxed Play is installed in the Owner profile — using the privileges the plan already gives it.

- **Strict UID split:** `com.vos.session` (voice session, cloud planner, model routing, egress; 3 permissions, 0 sensor/actuation privileges) and `com.vos.actuator` (privileged actuator: mic, audio plane, accessibility, tools, encrypted vault; **0 `INTERNET` permission**, **0 external Gradle dependencies**, 7 release permissions, 8 exported release components). `com.vos.sandbox` arrives at M7.
- **Tool bus:** VOS Tool Bus (VTB v0) in `:vtb-sdk` (0 external Gradle dependencies).
- **Tiers:** **S** (two apps on an unmodified phone), **P** (VOS Image: GrapheneOS OTA + VOS layer, re-signed with the owner's keys), **F** (VOS Fork: GrapheneOS from source with a short patch queue, only when needed).

## Status

- **JVM & static policy gates (CI on every push/PR):** `1,200+` JVM unit tests passing across `:ipc`, `:vtb-sdk`, `:actuator`, and `:session`, plus `policyCheck` (APK permission/component/dependency/model-policy/privapp-map/retired-name checks), `policyCheckTests` (91 tests), pinned ShellCheck (`ci/fetch-shellcheck.sh`), and pinned `gitleaks` (`ci/fetch-gitleaks.sh`).
- **Live Android 15 emulator verification (`vos_emu_lane_api35`):** 12/12 non-daytime end-to-end eval suites passing (`eval/pixel7-smoke.sh`, `M1-AUTH-01`, `M1-AUD-02`, `M1-KEY-01`, `M1-MODEL-02`, `M1-IND-01`, `M1-CHAT-01`, `M1-CTX-01`, `S-08` turn pipes, `fast-tools`, `M2-AUDIT-01`, `eval/m3/ui-vault-smoke.sh`) plus the one-command `ActuatorAdapterProbe` + S-11 runner (`eval/emulator/run-adapter-probe.sh`: live cross-UID `CONDUCTOR` `DELIVERED(veto)`, S-09/S-10 rate-limit & `FLAG_SECURE` probes, multi-app `TreeBlindnessAnalyzer` + `STALE_TREE` verification).
- **Implemented & wired into live runtime seams (M1–M6):**
  - **M1–M2 (`:actuator`, `:session`, `:ipc`):** Bidirectional Binder auth (`BinderGuard`), hash-chained JSONL audit (`AuditFile`/`AuditChain`), `AudioPlane` (focus/announce/app-assist stop/wake route/AEC guards), `RoleWatch` + `AssistantRoleGuard`, `ModeController` (Full/Quiet/Paused), `OwnerPresence` (with off-looper panel touch forwarding), `ScreenControl` + main-looper `AndroidRevertScheduler`, `UndoJournal`, `TimerScheduler` (DE storage + `AndroidAlarmScheduler`), `OwnerMemory`, `NotificationReader`/`NotificationReplier`, `TypedChat`, `ContextBudget` compaction, live `SessionConductorWiring`, live `TurnTimingEvaluator` pause/cut-in telemetry in `XaiRealtimeBackend`, and 34 synced model-callable tools in `session/src/main/res/raw/fast_tools.json` (`mode_set` strictly excluded).
  - **M3 (`:actuator`, `:session`, `eval/m3/`):** `UiAgentBridge` + `AndroidScreenPlatform` + `UiSafetyGate` + `OwnerVault` (Keystore AES-GCM + blind TOTP/password fill), live `TreeBlindnessAnalyzer` (including post-action `STALE_TREE` transition detection) and `HandsService` S-10 screenshot cooldown pacer, `FlowTaintEngine`, `WorkLog`, `TakeoverController`, `ThermalGuard` + `AndroidThermalReader`, `AppMemory`, `SkillLibrary`/`DemonstrationRecorder` (teach by demonstration), `AppInteropLadder`, `MapLookAroundPlanner`, `ColdUiAndHybridEvaluator`, `ScreenReaderSmokeEvaluator`, `UiStepRunner` with `UiObservationSanitizer` (`CloudMinimizer` + `HighRiskRedactor`), `HonestBarrierDetector`, `StepBudgetTracker`, bounded stuck-signal escalation (`M3-ESC-01`), and desktop `M3-IMG-01` compression sweep harness (`eval/m3/img_compression_sweep.py`).
  - **M4–M6:** `LockedCommandGate`, `WakeRoutePolicy`, `UnlockPresenceLease`, `PlaybackCaptureRingBuffer`, `OtaChannelPolicy`, `TypedDataQueryEngine` + `AndroidTypedDataQueryPlatform`, `CameraLookController`, VTB v0 (`:vtb-sdk` + `VtbRuntimeBridge` + `AndroidVtbCallerResolver`), `ScreenReaderCoexistencePolicy`, `DataFlowPageGenerator` (generated from `EgressAllowlist.hosts()`), `FleetAuditVerifier`, M4 Tier P Shell Contract (`eval/m4/shell_contract_p.py`) and Signature Task (`eval/m4/signature_tasks.py`) evaluators, and the Tier P VOS Image builder (`image/build.sh`).
- **Remaining:** On-device hardware, radio/BT/audio-HAL, GrapheneOS Tier P flash/relock, daytime live-mic, and post-M4 Tier F acceptance runs (tracked with `status:needs-hardware` on GitHub issues; see [docs/runbooks/HARDWARE-BRINGUP.md](docs/runbooks/HARDWARE-BRINGUP.md)).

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
- [docs/DECISIONS.md](docs/DECISIONS.md) — M0 platform and audio decisions (pending spikes).
- [docs/DEVICES.md](docs/DEVICES.md) — device enrollment (M0-06).
- [docs/spikes/](docs/spikes/) — spike report templates (S-01, S-02, S-03, S-07, S-08, S-27a).
- [docs/runbooks/DAY0.md](docs/runbooks/DAY0.md) — Day 0 setup runbook.
- [docs/runbooks/HARDWARE-BRINGUP.md](docs/runbooks/HARDWARE-BRINGUP.md) — Pixel 7 / 8a Day-1 hardware bring-up runbook.

## License

Apache-2.0: see [LICENSE](LICENSE) and [NOTICE](NOTICE). Report security problems as [SECURITY.md](SECURITY.md) describes; contributions follow [CONTRIBUTING.md](CONTRIBUTING.md).

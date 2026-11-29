# session — `com.vos.session`

Networked reasoning process: cloud voice/text models, UI step planning, context compaction, and allowlisted egress ([TARGET-PLAN.md](../docs/TARGET-PLAN.md) §3.1, §5.2).

## Trust Boundary & Invariants (enforced by `:policyCheck`)

- **No sensors or actuation privileges:** never requests `RECORD_AUDIO`, accessibility, notification listener, camera, location, SMS/call, or privileged permissions (verified live by `eval/m1/aud-02.sh`).
- **Allowlisted egress only:** all outbound traffic routes through `Egress` + `EgressAllowlist` (and feeds `DataFlowPageGenerator` directly so transparency pages cannot drift).
- **Strict Binder auth:** `SessionService` (`IVosSession`) accepts calls only from `com.vos.actuator` signed with the matching certificate via `BinderGuard`.
- **Encrypted vendor keys:** API keys are sealed with Android Keystore AES-GCM (`KeyVault`) and never enter the actuator process or logcat (verified live by `eval/m1/key-01.sh`).
- **Pre-upload minimization & schema parity:** UI observations pass through `UiObservationSanitizer` (`CloudMinimizer` + `HighRiskRedactor`) before prompt serialization; `FastToolsSchemaParityTest` pins `fast_tools.json` against `M2ToolBridge` while excluding `mode_set`.

## Entrypoints & Package Map

- **Core runtime** (`com.vos.session`): `SessionApp`, `SessionService`, `SessionTurns`, `TypedTurns`, `ActuatorLink`, `ModelPolicy`, `Egress`, `KeyVault`, `SharedConversation` / `ContextBudget` / `XaiCompactor`, `XaiRealtimeBackend`, `XaiTextBackend`, `UiStepRunner`, `UiObservationSanitizer`, `UiStepCodec`.
- **Subpackages** (`src/main/java/com/vos/session/`):
  - `privacy/` — `CloudMinimizer`, `StepBudgetTracker`, `VendorRetentionCatalog`.
  - `planning/` — `HonestBarrierDetector`, `PlanClarifier`.
  - `eval/` — `CloudLoopLatencyTracker`, `EvalGateEvaluator`.
  - `transparency/` — `DataFlowPageGenerator`, `DataFlowRoute`.
  - `audit/` — `FleetAuditVerifier`.

## Source of Truth & Verification

- **Model routing & tool schemas:** [model_policy.json](src/main/res/raw/model_policy.json), [fast_tools.json](src/main/res/raw/fast_tools.json)
- **Manifest & policy lists:** [src/main/AndroidManifest.xml](src/main/AndroidManifest.xml), [ci/](../ci/README.md)
- **Tests:**
  ```bash
  ./gradlew :session:testDebugUnitTest policyCheck
  ```
- **Live emulator/device evals:** see [eval/README.md](../eval/README.md) (`eval/m1/fast-tools.sh`, `eval/m1/chat.sh`, `eval/m1/context-budget.sh`, `eval/m1/model-02.sh`, `eval/m1/key-01.sh`).

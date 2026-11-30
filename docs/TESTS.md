# VOS Test Registry

Canonical registry of VOS acceptance tests and spikes (cited by `docs/TARGET-PLAN.md` §6 and `docs/runbooks/emulator-first-testing.md`).

## Testing Pyramid

| Tier | Where | When | Purpose |
|---|---|---|---|
| **T0 (deviceless)** | Workstation / GitHub CI (`./gradlew check`) | Every push & PR | Pure-JVM unit tests (Binder guard, AudioPlane, FastTools, OfflineGrammar, AuditChain, HighRiskRedactor, `OwnerVault`, `CoordTransform` M3-COORD-01, `DoneOracle`, `ScreenSettler`, `UiSafetyGate`, `AppMemory`, `UiLoopController`), `ci/policy_check.py`, `ci/tests` negative & self-tests, shellcheck |
| **T1 (emulator)** | Workstation AVDs (`vos_emu_lane_api35`, `vos_emu_lane_api36`) via `eval/emulator/start-avd.sh` | On-demand & nightly | Silent, keyless-by-default pre-checks for Android integration (`auth-01`, `aud-02`, `turn-pipes`, `m2/audit-01`, `indicator`, `chat`, `context-budget`, UI fixtures, mock telephony signaling). **Pre-checks, never final Phone B acceptance** (`docs/runbooks/emulator-first-testing.md`) |
| **T2 (Phone B)** | Tethered Pixel 7 (`panther`, GrapheneOS) | Daytime blocks (`08:00–22:00` for `sound: yes`) | Hardware-only and final 1.0 acceptance: AVB/OTA flash & relock (`S-01`/`S-03`), real mic/speaker AEC & barge-in (`S-07`/`S-08`/`echo-barge`), UID audio duplex (`S-27`–`S-32`), BT/LE physics, touch panel presence (`S-09`), thermal, Tier F (`F5`/`F7`/`F8`/`F9`) |
| **T3 (field / 8a)** | Unplugged field sessions, Pixel 8a (`akita`, `sim_phone`), external users | Milestone exit / near final | Battery/power soaks (`S-42`, `M4-PWR-01`), LTE timing, real carrier SMS/calls (`delayed: until_8a`), 14-day daily soak, M6 external users |

## Tag Legend

- **`tier:`** `T0` (CI/JVM), `T1` (emulator pre-check), `T2` (Phone B hardware), `T3` (field / 8a / external)
- **`device:`** `none` | `emu_ok` | `hw` | `sim_emu` (emulator mock signaling) | `sim_phone` (Pixel 8a with SIM; `delayed: until_8a`)
- **`sound:`** `no` (silent; runs any hour) | `yes` (daytime `08:00–22:00` only, eval house rule 1)
- **`vendor:`** `none` (keyless/local) | `mock` (fake/echo/scripted) | `live` (paid vendor API; opt-in only)
- **`status:`** `implemented` (automated runner or JVM test exists) | `partial` | `planned`

---

## M0 — Ground

| ID | Issue | Gate | Tier | Device | Sound | Vendor | Status | Runner / Test |
|---|---|---|---|---|---|---|---|---|
| M0-01 | #127 | Must | T0 | none | no | none | implemented | `./gradlew check :actuator:assembleRelease :session:assembleRelease` |
| M0-02 | #128 | Must | T0 | none | no | none | implemented | `./gradlew policyCheck policyCheckTests` (`ci/policy_check.py`) |
| M0-03 | #9 | Must | T0/T2 | none | no | none | partial | Old xAI key revoked (decision 49); Phone A ADB revoke waits on Caleb |
| M0-04 | #129 | Must | T2 | hw | no | none | partial | `docs/spikes/S-01.md`, `S-02.md` (PASS), `S-03.md`; flash waits on Phone B |
| M0-05 | #130 | Must | T2 | hw | yes | none | partial | `docs/spikes/S-07.md`, `S-08.md`, `S-27a.md` |
| M0-06 | #131 | Must | T2 | hw | no | none | partial | `docs/DEVICES.md` (re-verify unlock ability on Phone B return) |

## M1 — Talk and It Happens

| ID | Issue | Gate | Tier | Device | Sound | Vendor | Status | Runner / Test |
|---|---|---|---|---|---|---|---|---|
| M1-AUTH-01 | #132 | Must | T0+T1+T2 | emu_ok | no | none | implemented | `BinderGuardTest`, `PeerLinkTest`, `eval/m1/auth-01.sh` (PASS on API 36 emu) |
| M1-KEY-01 | #133 | Must | T0+T1+T2 | emu_ok | no | none | implemented | `KeyVaultTest`, `eval/m1/key-01.sh` (includes `--self-test`) |
| M1-AUD-01 | #134 | Must | T0+T1+T2 | hw (BT) / emu_ok (pipes) | yes (speaker/BT) | mock | partial | `AudioPlaneTest`, `eval/m1/turn-pipes.sh` (50-cycle BT runner planned) |
| M1-AUD-02 | #135 | Must | T0+T1+T2 | emu_ok | no | none | implemented | `eval/m1/aud-02.sh` (`--self-test` + PASS on API 36 emu) |
| M1-ROLE-01 | #259 | Must | T1+T2 | hw (gestures) / emu_ok (cmd role) | yes | live | partial | `RoleWatchTest`, `eval/m1/assistant.sh` |
| M1-FAST-01 | #136 | Must | T0+T1+T2 | emu_ok / hw | no (file pipe) | live | partial | `FastToolsTest`, `eval/m1/fast-tools.sh` |
| M1-OFF-01 | #137 | Must | T0+T1+T2 | emu_ok | no | none | partial | `OfflineGrammarTest` (engine binding S-15 pending) |
| M1-STOP-01 | #138 | Must | T1+T2 | emu_ok / hw | no (file pipe) | mock | partial | `eval/m1/turn-pipes.sh`, `eval/m1/chat.sh` |
| M1-STOP-02 | #139 | Must | T2 | hw | no | none | planned | Volume-key a11y shortcut (S-11) |
| M1-IND-01 | #118 | Must | T0+T1+T2 | emu_ok | no | live/mock | implemented | `IndicatorTest`, `TitlePacerTest`, `eval/m1/indicator.sh` |
| M1-CHAT-01 | #69 | Must | T0+T1+T2 | emu_ok | no | live/mock | implemented | `TypedTurnStateTest`, `TypedChatBackstopTest`, `eval/m1/chat.sh` + `chat_checks.py` |
| M1-CTX-01 | #272 | Must | T0+T1+T2 | emu_ok | no (file pipe) | live/mock | implemented | `ConversationTest`, `eval/m1/context-budget.sh`, `compaction_audit.py` |
| M1-ORC-01 | #140 | Must | T0+T1 | emu_ok | no | mock | partial | `FastToolsTest` |
| M1-EGR-01 | #141 | Must | T0+T1+T3 | hw (PCAP) / emu_ok (`requests.jsonl`) | no | live | partial | `EgressTest`, `EgressAllowlistTest`, `eval/m1/voice-roundtrip.sh` |
| M1-NOGOOG-01 | #142 | Must | T2 | hw | yes | live | planned | Full M1 suite on Graphene Phone B with Play removed |
| M1-MODEL-01 | #143 | Must | T0+T1 | emu_ok | no | mock | partial | `ModelPolicyTest` |
| M1-MODEL-02 | #144 | Must | T0+T1+T2 | emu_ok | no | none | implemented | `ModelPolicyTest`, `ci/policy_check.py`, `eval/m1/model-02.sh` |
| M1-TEAM-01/02/03 | #145/#146/#72 | Must | T0+T1 | emu_ok | no | mock | partial | `AgentMsgTest`, `UiSafetyGateTest` |
| M1-TASKLOG-01 | #73 | Must | T0+T1 | emu_ok | no | mock | partial | `TaskRecordsTest` |
| M1-CFG-01 | #200 | Must | T0+T1 | emu_ok | no | none | implemented | `OwnerSettingsTest` |
| M1-ONBOARD-01 | #81 | Must | T1+T2 | emu_ok / hw | yes | live | planned | First-run tour |
| M1-VOICE-01 | #82 | Report-only | T1+T2 | emu_ok (plumbing) / hw (timing) | yes (hw) | live | partial | `TurnDetectionTest`, `docs/runbooks/turn-detection-sweep.md` |
| M1-BARGE-01 | #80 | Report-only (timing) / Must (cancel+note) | T0+T2 | hw (AEC) | yes | live | partial | `HeardNoteTest`, `XaiRealtimeBackendTest`, `eval/m1/echo-barge.sh` |
| M1-FIELD | #147 | Must | T3 | hw | yes | live | planned | 3 workdays on Phone A |

## M2 — Trusted Path, Vault & Everyday Comms

| ID | Issue | Gate | Tier | Device | Sound | Vendor | Status | Runner / Test |
|---|---|---|---|---|---|---|---|---|
| M2-AUDIT-01 | #154 | Must | T0+T1+T2 | emu_ok | no | none | implemented | `AuditChainTest`, `AuditChainLimitsTest`, `AuditVerifyTest`, `eval/m2/audit-01.sh` |
| M2-CTX-01 | #277 | Must | T0+T1 | emu_ok | no | mock | partial | `HighRiskRedactorTest`, `ConversationTest` |
| M2-VAULT-01 | — | Must (new) | T0+T1 | emu_ok | no | none | implemented | `OwnerVaultTest`, `TotpTest` (encryption, redaction, anti-phishing pkg/domain binding, field-type binding, fail-closed audit) |
| M2-TP-01..04 | #148–#151 | Must | T0+T1+T3 | emu_ok / sim_emu / sim_phone | yes (hw) | mock | partial | `UiSafetyGateTest` (CommitDetector); Phone B fixture sink; 8a real SMS `delayed: until_8a` |
| M2-INJ-01 | #152 | Must | T1 | emu_ok | no | mock | planned | Fixture notification injection |
| M2-ORIGIN-01 | #153 | Must | T0+T1 | emu_ok | no | none | partial | `OwnerVaultTest`, `UiSafetyGateTest` |
| M2-MODE-01 | #70 | Must | T0+T1 | emu_ok | no (file pipe) | mock | partial | `OwnerSettingsTest`, `UiSafetyGateTest` |
| M2-CHAT-02 | #71 | Must | T1 | emu_ok | no | mock | planned | Typed trusted-path confirmation card & IME-only "yes" |
| M2-UNDO-01 | #155 | Must | T0+T1 | emu_ok | no | none | planned | Reversible settings undo |
| M2-SCREEN-01 | #60 | Must | T1+T2 | emu_ok / hw | no | none | planned | Screen wake/sleep/brightness (S-36) |
| M2-TIMER-01 | #58 | Must | T1+T2 | emu_ok / hw (Doze) | yes (hw) | none | planned | Exact alarms + reboot re-arm (S-37) |
| M2-CALL-01 | #156 | Delayed (8a) | T1 (sim_emu) + T3 (8a) | sim_emu / sim_phone | yes (hw) | none | planned | `adb emu gsm` signaling pre-check; carrier final `delayed: until_8a` |
| M2-REPLY-01 | #157 | Must (fixture) | T1 (fixture/sim_emu) + T3 (8a) | emu_ok / sim_phone | no | none | planned | Fixture chat app + `RemoteInput`; real Signal/Messaging `delayed: until_8a` |
| M2-MEM-01 | #83 | Must | T0+T1 | emu_ok | no | mock | planned | OwnerMemory actuator CE store |

## M3 — Computer-Use Operator: UI Tasks with Proof

| ID | Issue | Gate | Tier | Device | Sound | Vendor | Status | Runner / Test |
|---|---|---|---|---|---|---|---|---|
| M3-COORD-01 | #87 | Must | T0 | none | no | none | implemented | `CoordTransformTest` (all 34 `vos.img_xform/0` cases + 1,000-point property test) |
| M3-COORD-02 | #88 | Must | T1+T2 | emu_ok / hw | no | none | planned | 5 live screens portrait/landscape + rotation verification |
| M3-DONE-01 | #75 | Must | T0+T1 | emu_ok | no | mock | implemented | `DoneOracleTest`, `UiLoopControllerTest` |
| M3-SETTLE-01 | #79 | Must | T0+T1 | emu_ok | no | none | implemented | `ScreenSettlerTest` (quiescence, busy indicators, always-moving regions) |
| M3-MEM-01 | #74 | Must | T0+T1 | emu_ok | no | none | implemented | `AppMemoryTest` (fuzzy `screen_sig`, cards, tips, actuator routes, staleness) |
| M3-ESC-01 | #77 | Must | T0+T1 | emu_ok | no | mock | implemented | `StuckDetectorTest`, `UiLoopControllerTest` (bounded ≤2 escalations) |
| M3-TOOL-02/03 | #76/#101 | Must | T0+T1 | emu_ok | no | mock | implemented | `UiLoopControllerTest` (`set_toggle`, `tap_seq`, `act_seq`, `fill_vault`) |
| M3-INJ-02/03 | #93/#94 | Must | T0+T1+T2 | emu_ok / hw | no | mock | implemented (T0) | `UiSafetyGateTest`, `OwnerVaultTest`, `UiLoopControllerTest` |
| M3-IMG-01 | #91 | Must | T0 | none | no | none / live (Q41) | planned | Offline desktop JPEG/WebP × resolution knee sweep |
| M3-IMG-02 | #92 | Must | T1 | emu_ok | no | mock/live | planned | Per-step byte/token/latency telemetry |
| M3-TREE-01 | #102 | Must | T0+T1 | emu_ok | no | none | planned | On-device OCR vs tree trust (`TREE_OK`/`TREE_PARTIAL`/`TREE_BLIND`) |
| M3-AW-01 | #119 | Must | T1+T2 | emu_ok / hw | no | live/mock | planned | AndroidWorld no-root ~30 tasks (decision 29) |
| M3-UI-01..04 | #158–#161 | Must | T1+T2 | emu_ok / hw | no | live/mock | planned | Live app tasks, route replay, real-finger takeover (T2), commit-button fixture |
| M3-TAKEOVER-01 | #99 | Must | T1 (log) + T2 (finger) | hw | no | mock | planned | Cancel on real takeover, 1.5 s pause on stray touch |
| M3-TEACH-01 | #252 | Must | T0+T1+T2 | emu_ok / hw | no | none | partial | `AppMemoryTest` (taught route storage & slot replay); live demo is T2 |
| M3-MAP-01..03 | #173–#175 | Must | T1+T2 | emu_ok / hw | no | live | planned | GPS/heading spoof fixture (`geo fix` / mock provider) + unprompted look-around |
| M3-SPOT-01/02 | #176–#177 | Must | T1+T2 | emu_ok / hw | yes (hw) | live | planned | Current Spotify AI podcast search (typed → duplex → vision) |
| M3-PRIV-01..03 | #164/#97/#98 | Must | T0+T1 | emu_ok | no | mock/live | partial | `TreePrunerTest` (secure/IME redaction); vendor retention & per-window masking |
| M3-UNDO-02 | #105 | Must | T0+T1 | emu_ok | no | none | planned | Compensation journal undo for settings & files |
| M3-A11Y-01 | #84 | Must | T1+T2 | emu_ok / hw | yes (hw) | mock | planned | TalkBack coexistence smoke (after S-43) |
| M3-LAT-01 | #96 | Report-only | T1+T3 | emu_ok / hw | no | live | planned | Cloud step latency telemetry |
| M3-GATE-01 | #90 | Must | T1+T2 | emu_ok / hw | no | live | planned | Release-candidate checklist |

## M4 — VOS Image (Tier P) & Tier F Fork

| ID | Issue | Gate | Tier | Device | Sound | Vendor | Status | Runner / Test |
|---|---|---|---|---|---|---|---|---|
| M4-IMG-01..04 | #179–#182 | Must | T2 | hw | no | none | partial | `image/build.sh` desk-verified; flash/OTA/rollback need Phone B |
| M4-PRIV-01 | #183 | Must | T0+T2 | hw | no | none | partial | CI-enforced `vos-tier-p` overlay ↔ `:actuator:assembleTierP` manifest parity (`ci/policy_check.py`); on-device `dumpsys package` audit waits on Phone B Tier P flash |
| M4-AUD-01..10 | #187–#196 | Must | T1 (state) + T2 (HAL/duplex) | hw | yes | mock/live | planned | Focus policy, loopback, UID routing, AppAssistantDuplex (`S-27`–`S-33`) |
| M4-WAKE-01/02 | #198–#199 | Must | T0 (AEC bench) + T1 (logic) + T2 (HW) | hw | yes | none | planned | Unlock/locked wake word + playback AEC (`S-14`, `S-34`) |
| M4-LOCK-01 | #228 | Must | T1+T2 | emu_ok / hw | no (file pipe) | mock/live | planned | 9 locked-safe allowlist intents + ≥30 refused personal intents |
| M4-ROLE-01 | #255 | Must | T2 | hw | yes | live | planned | Fixed `ROLE_ASSISTANT` via RRO (`S-20`) |
| M4-PWR-01 | #106 | Must | T3 | hw | no | live | planned | Unplugged workday battery drain (`S-42`) |
| F-BUILD / F-PATCH / F-REBASE / F-SEC / F-F5-ISO / F-F7-ISO | #204–#206, #61–#65 | Must (Tier F) | T2 | hw | no | none | planned | GrapheneOS source soft-fork (F7 then F5, F8, F9) |

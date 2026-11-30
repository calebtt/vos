# Pixel 7 (`panther`) / Pixel 8a (`akita`) Day-1 Hardware Bring-Up Runbook

Concise hardware bring-up order once Phone B (Pixel 7, `panther`, primary 1.0 target) or Pixel 8a (`akita`, secondary target) arrives on GrapheneOS. Follow [`DAY0.md`](DAY0.md) first for workstation keys, data disk, and device enrollment (`docs/DEVICES.md`).

> **House rules:**
> - Export `ANDROID_SERIAL=<device-serial>` explicitly whenever both an emulator and a phone are attached so eval scripts never target the wrong device.
> - Sound-producing runners (`--speaker`, `m1/assistant.sh`, `m1/echo-barge.sh`) enforce **daytime only (08:00–22:00 local time)** via `vos_daytime_only`. `m1/turn-pipes.sh --live-mic` records ~3 s of the real mic while keeping the speaker on a file (silent).
> - Never commit keystores, `GROK_API_KEY`, or `eval/runs/` output.

## Phase 1 — Tier S USB Pre-Flight (Silent, No Key Needed)

1. Build and verify host gates first:
   ```bash
   ci/fetch-gitleaks.sh
   ci/fetch-shellcheck.sh
   .tools/shellcheck -S warning image/*.sh ci/*.sh eval/*.sh eval/m1/*.sh eval/m2/*.sh eval/m3/*.sh eval/emulator/*.sh
   VOS_GITLEAKS=required ./gradlew check :actuator:assembleRelease :session:assembleRelease
   ```
2. Export Phone B's serial and run the keyless Tier S smoke suite:
   ```bash
   export ANDROID_SERIAL=<phone-b-serial>
   eval/pixel7-smoke.sh            # two-pass mutual signature install + AuthProbe + dumpsys check
   eval/m1/auth-01.sh              # M1-AUTH-01 bidirectional Binder auth & foreign-cert refusal
   eval/m1/aud-02.sh --control     # M1-AUD-02 session cannot record; actuator control records
   eval/m1/turn-pipes.sh           # S-08 file-pipe echo round trip & AudioPlane audit
   eval/m2/audit-01.sh --device    # M2-AUDIT-01 hash-chain verification on live actuator audit
   ```
3. Run live UI & adapter probes:
   - Enable **VOS** in Android Settings → Accessibility and run the live UI/vault smoke suite:
     ```bash
     eval/m3/ui-vault-smoke.sh --no-build
     ```
   - Run the 16-check `ActuatorAdapterProbe` + S-11 shortcut check via `eval/emulator/run-adapter-probe.sh --no-build` (do **not** invoke raw `am instrument -e probe adapters` while `HandsService` is already enabled — `am instrument` restarts `com.vos.actuator` and drops an already-bound `HandsService` into `Crashed services`, causing `hands_not_connected` on Checks 13–16; `run-adapter-probe.sh` clears and re-binds `HandsService` live during instrumentation, or on a phone where shell cannot write secure settings, turn VOS off in Settings before starting `am instrument` and re-enable it immediately).
   - Confirm `pass=true`, `failed=0`, `sessionPeer=DELIVERED(veto)`, `s10_flag_secure_api35` reports `redacted_black=25/25 greenLeaks=0` (or `refused_secure_window=6`), `tree_blindness_live` reports `cause=readable` on the foreground home/launcher window, and `tree_blindness_multi_app_api35` reports `settings=readable` + `staleTransition=stale_tree`.

## Phase 2 — Tier S Keyed & Daytime Live-Audio Runs (08:00–22:00)

With `GROK_API_KEY` exported in your shell (sealed via `run-as` stdin, never an argv or log):

```bash
eval/m1/turn-pipes.sh --live-mic
eval/m1/voice-roundtrip.sh --speaker
eval/m1/fast-tools.sh --speaker
eval/m1/key-01.sh               # M1-KEY-01 key absent from actuator APK/data & logcat
eval/m1/model-02.sh             # M1-MODEL-02 session egress allowlist & 0 actuator netstats
eval/m1/chat.sh                 # M1-CHAT-01 typed chat, direct reply, stop tile
eval/m1/context-budget.sh --typed
eval/m1/indicator.sh            # M1-IND-01 overlay chip latency & stall teardown
eval/m1/assistant.sh            # S-07 Digital assistant role & KEYCODE_ASSIST timing
eval/m1/echo-barge.sh           # Speaker AEC baseline & false barge-in rate
```

Also verify **S-11 / M1-STOP-02 (#21, #139)** manually on Phone B: bind the accessibility volume-key shortcut to VOS, hold both volume keys for 3 s during an active session, and confirm `HandsService` detaches cleanly.

## Phase 3 — Tier P VOS Image Build, Flash, and Relock (`M4-IMG-01/02`)

1. Generate owner AVB and OTA signing keys (offline passphrase; never stored in repo):
   ```bash
   image/keys.sh "$HOME/.vos-keys"
   ```
2. **S-01 hello priv-app smoke image first:** Build a release-signed, non-debuggable `VosHello.apk` (from `spikes/probes/probe-s01-hello`; `image/build.sh` refuses debug-signed or debuggable APKs) and repack GrapheneOS's official signed full OTA with `image/build.sh` (verified against `image/pins/grapheneos-ota-panther.crt` or `image/pins/grapheneos-ota-akita.crt`):
   ```bash
   image/build.sh --device panther \
     --ota <graphene-panther-ota.zip> \
     --overlay image/overlays/s01-hello \
     --add priv-app/VosHello/VosHello.apk=<signed-release-vos-hello.apk> \
     --keys "$HOME/.vos-keys"
   ```
   *(The `image/overlays/s01-hello` allowlist scopes `com.vos.hello` only. Promoting release-signed `com.vos.actuator` into `/product/priv-app` uses a dedicated actuator privapp overlay allowlist matching `ci/privapp-capability-map.json`.)*
3. Flash Phone B, enroll `avb_pkmd.bin`, and relock the bootloader (`M4-IMG-02`; **relocking wipes userdata**). Per `docs/spikes/S-01.md`, verify `ro.boot.verifiedbootstate=yellow`, `ro.boot.flash.locked=1`, and the matching owner AVB key ID on the yellow boot screen.
4. **Empirical API 35/36 S-09 note (#19):** Non-consuming `AccessibilityServiceInfo.setObservedMotionEventSources(SOURCE_TOUCHSCREEN)` is denied to Tier S apps on Android 15 (`IllegalArgumentException` / hidden test-API). When promoting `com.vos.actuator` into the Tier P `/product/priv-app` overlay, grant `android.permission.ACCESSIBILITY_MOTION_EVENT_OBSERVING` (already mapped in `ci/privapp-capability-map.json`) in the actuator privapp allowlist XML and verify live `observedTouchStatus=armed_observed_touchscreen` + `OwnerPresence` Leg (b) refresh.

## Phase 4 — M4 Hardware Acceptance & Tier F Decision (`M4-EXIT`, `M4-F-DECIDE`)

Run the remaining hardware-only M4 audio, duplex, radio, and soak checks on Phone B (`M4-AUD-02/03/06/07/08`, `M4-GOOG-01` 24 h idle + field day, `M4-SET-01` fresh flash → first use), record results against the Tier P Shell Contract (`eval/m4/shell_contract_p.py`) and Signature Tasks (`eval/m4/signature_tasks.py`), and log the Tier F patch-set decision (`M4-F-DECIDE`, `#202`) in `docs/DECISIONS.md`.

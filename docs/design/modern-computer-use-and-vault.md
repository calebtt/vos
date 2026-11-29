# Modern Android Computer-Use & Personal Vault Framework

| Field | Value |
|---|---|
| Date | 2026-11-28 |
| Status | **Phase 1 & 2 implemented.** Core actuator modules (`com.vos.actuator.vault.*`, `com.vos.actuator.ui.*`), live `AndroidScreenPlatform` + `VaultActivity`, IPC Protocol v7 (`observeScreen`/`executeUiAction`), session `UiStepRunner`/`UiStepCodec`, and keyless API 36 emulator pre-checks (`eval/m3/ui-vault-smoke.sh`) are implemented and verified. Trusted-path confirmation UI, full `FLAG_SECURE` window-flag detection (Tier F `F5`), and §5.7 hardware owner presence follow in M2/M3. |
| Relates to | `docs/TARGET-PLAN.md` (§3.5, §3.8–§3.13, §5.4–§5.8, decisions 22–39, 44, 46), `research/app-use-workflow-2026-10-18.md`, `research/agentic-nav-workflow-2026-10-17.md`, `docs/runbooks/emulator-first-testing.md` |

---

## 1. Why a Modern Android Computer-Use Stack Is Needed

Naive mobile agents ("take full PNG screenshot → ask VLM where to tap → sleep 2 s → repeat") fail in daily life for five structural reasons:

1. **Too slow and too expensive.** A 6-step task at 6–8 s/step takes ~45 s and burns 40k+ tokens.
2. **State-blind overshoot.** Small and large models alike re-toggle switches or fail to notice when a goal is already achieved (`docs/nav-evals/RESULTS-LOG.md`).
3. **Helpless at logins, forms, and personal info.** Real apps immediately hit sign-in screens, 2FA/TOTP codes, shipping addresses, phone/email fields, and checkout forms. Putting passwords or PII into the LLM prompt violates VOS's security model (threat A1 prompt injection + A4 vendor retention + A5 session RCE).
4. **Fragile across app updates and overlays.** Version-pinned macros break weekly; dynamic shelves (Spotify, Maps) shift under the model's feet; overlays/bubbles/popups hijack raw taps.
5. **Untestable without a physical phone.** Coupling logic directly to Android views and live cloud vendors blocks fast iteration whenever Phone B is unavailable.

VOS's modern computer-use framework solves all five without breaking any VOS invariant (UID split, no `INTERNET` in actuator, oracle-over-confession, trusted path, no root).

---

## 2. Architecture: Six-Layer Hybrid Device-Use Stack

```text
Owner turn (voice or typed) ──► Conductor (session) ──► Planner writes {task_scope, checklist, success_when}
                                                              │ (before any untrusted screen read)
                                                              ▼
┌───────────────────────────── ACTUATOR (NO INTERNET, CE/DE storage) ──────────────────────────────┐
│                                                                                                  │
│  Layer 0 — Structured Fast Path                                                                  │
│    FastTools · VTB providers · Notification RemoteInput · MediaController · Autofill/CredMgr     │
│                                      │ (only if no typed/duplex path applies)                    │
│                                      ▼                                                           │
│  Layer 1 — Event-Driven Observation (`ScreenSettler` + `ScreenSnapshot.pruneForModel`)           │
│    Accessibility quiescence (300 ms) · busy indicators (10 s notice / 30 s stop) ·               │
│    moving-region tracking (>3 s video/map mask) · one-epoch tree + window attribution + insets   │
│                                      │                                                           │
│                                      ▼                                                           │
│  Layer 2 — Zero-LLM Short-Circuits (`DoneOracle` + `AppMemory` Route Replay)                     │
│    a) Evaluate `success_when` predicate BEFORE any model call → VERIFIED / SATISFIED             │
│    b) Fuzzy `ScreenSnapshot.Signature` lookup (Jaccard ≥ 0.6) → replay actuator-authored/taught  │
│       multi-locator route with zero LLM calls (invalidated on 2 mismatches or 1 oracle fail)     │
│                                      │ (on miss)                                                 │
│                                      ▼                                                           │
│  Layer 3 — Hybrid Grounding (`ScreenSnapshot.PrunedObservation` + `CoordTransform` vos.img_xform)│
│    • Compact semantic tree (≤80 pruned nodes, e1..eN, role/state/window_pkg, secret=[secure])    │
│    • Compressed screenshot crops (JPEG q80 / WebP q75, 1000 px long edge, ≤60 KB typ / 150 KB    │
│      cap) ONLY for TREE_PARTIAL / TREE_BLIND, escalation, or ui_verify — masked pre-scale        │
│    • Bidirectional CoordTransform (display↔image↔natural, rot 0/90/180/270, norm1000/image_px,   │
│      xy/yx) + 8 dp / IoU≥0.5 clickable snapping + 9 typed rejections (M3-COORD-01)               │
│    • Redacted Vault Directory (`vault://<cat>/<id>` metadata handles only — zero secrets)        │
│                                      │                                                           │
│                                      ▼ (Binder: observation + handles → session `ui_step`)       │
│  Layer 4 — Typed Multi-Action Execution & Safety Gate (`UiSafetyGate` + `UiLoopController`)      │
│    • Element-id first: tap, long_press, type, set_toggle, tap_seq, act_seq (≤5),                 │
│      scroll(toward=end|start|next|prev, RTL-aware + displacement-sign verified), pan, zoom       │
│    • Blind credential/profile injection: `fill_vault(element_id, ref, field)`                    │
│    • Safety veto (Q23 closed set): Paused · pinned TaskScope + window-owner · blocked areas ·    │
│      `UiSafetyGate` commit detection · exact-copy taint · Vault package/domain/field binding     │
│    • StuckDetector (3× repeat / 3× unchanged / ≥3 in 8 oscillation) → Conductor escalation (≤2)  │
│                                      │                                                           │
│                                      ▼                                                           │
│  Layer 5 — Actuator Personal & Login Vault (`OwnerVault` + `Totp` + `AesGcmVaultSealer`)         │
│    • StrongBox AES-256-GCM encrypted at rest in actuator CE (`files/vault/<id>.bin`)             │
│    • Stores logins, TOTP secrets, addresses, phone/email, identity, payment, loyalty, notes      │
│    • Blind injection via ACTION_SET_TEXT (zero clipboard, zero LLM visibility, buffer zeroed)    │
│    • Coexists with KeePassDX / Bitwarden / Passkeys via Android AutofillService & CredMgr        │
└──────────────────────────────────────────────────────────────────────────────────────────────────┘
```

---

## 3. Personal & Login Vault (`com.vos.actuator.vault`)

### 3.1 Core Security Principle: Zero-Knowledge Handle Injection

A modern phone agent must handle logins, addresses, and 2FA without ever becoming a credential exfiltration pipe. VOS enforces **Zero-Knowledge Handle Injection**:

1. **The session (`com.vos.session`) and cloud models NEVER see raw secret values.**
   - `OwnerVault` lives strictly inside `com.vos.actuator` CE storage (`files/vault/<id>.bin`), sealed with AES-256-GCM by an Android Keystore key (StrongBox-backed when available, AAD = `"vos.vault:" + id`).
   - The session only ever receives the **Redacted Vault Directory**:
     ```json
     [
       {
         "ref": "vault://login/spotify",
         "category": "LOGIN",
         "label": "Spotify",
         "sensitivity": "LOGIN_SECRET",
         "bound_packages": ["com.spotify.music"],
         "bound_domains": ["accounts.spotify.com"],
         "fields": ["username", "password", "totp"]
       },
       {
         "ref": "vault://profile/home",
         "category": "PROFILE",
         "label": "Home Address & Contact",
         "sensitivity": "PII",
         "fields": ["full_name", "email", "phone", "street", "city", "state", "postal_code"]
       }
     ]
     ```
2. **Action-level blind fill.** When the model sees a login form in Spotify, it does *not* ask for the password. It emits:
   - `fill_vault(element_id="e4", ref="vault://login/spotify", field="username")`
   - `fill_vault(element_id="e5", ref="vault://login/spotify", field="password")`
   - `fill_vault(element_id="e7", ref="vault://login/spotify", field="totp")` (actuator computes RFC 6238 TOTP locally and injects the 6-digit code directly — neither the seed nor the code ever crosses Binder!).
3. **Six actuator-enforced anti-phishing & anti-injection gates** (every check runs before decryption):
   - **Audit fail-closed (#340):** if `JsonlAudit.writable()` is false, every vault write and fill is refused before decrypting anything.
   - **Origin gate:** requires an active actuator-minted `owner_turn` (never `goal:`, `schedule:`, or `none`).
   - **TaskScope gate:** target app package must be inside the pre-observation `task_scope.apps`.
   - **Owner presence gate:** `PII`, `LOGIN_SECRET`, and `FINANCIAL_SECRET` require verified owner presence (§5.7 headset ACL or physical-panel touch within 60 s).
   - **Package / Domain binding (anti-phishing):**
     - If a vault entry declares `bound_packages` or `bound_domains`, the target window's package (or verified active browser domain in Vanadium) **must** match.
     - A prompt-injected webpage or rogue app can never trick VOS into filling `vault://login/bank` into `com.evil.phish` or a chat app.
     - Browser domain matching is strict exact-host or explicit subdomain suffix after scheme/host parsing (never substring matching, so `evil-bank.com` or `bank.com.evil.org` is rejected).
   - **Field-type binding (anti-exfil):**
     - Any field marked `secret` (`password`, `pin`, `cvv`, `card_number`, `ssn`, `recovery_code`) may **only** be injected into a target `UiNode` where `editable == true` AND (`password == true` OR `secretAutofillHint == true`).
     - Live `totp` codes may **only** be injected into an editable `UiNode` where `password == true`, `secretAutofillHint == true`, or `otpHint == true` (OTP/2FA hint or short numeric input) — never into an ordinary chat composer or search bar.
     - After any vault fill (including `PII` and `LOW_PROFILE`), `UiAgentBridge` records the target node slot + SHA-256 hash of the filled value (never plaintext) and redacts that node as `[vault_filled]` on subsequent `observeScreen` calls until the field's text changes, so filled values never echo back to the session/cloud.
     - Note on `FLAG_SECURE`: stock Android `AccessibilityWindowInfo` does not expose `WindowManager.LayoutParams.FLAG_SECURE` to non-privileged apps. Currently `UiNode.safeLabel()` redacts `password`, `secretAutofillHint`, `otpHint`, and blocked/finance-flagged windows, while `UiAgentBridge.observe()` suppresses `BLOCKED_PACKAGES` surfaces entirely; true `FLAG_SECURE` window-flag detection lands with Tier F patch `F5`.
     - Note on browser domain extraction: `AndroidScreenPlatform` extracts `activeDomain` strictly from known browser-owned URL-bar view IDs (`url_bar`, `mozac_browser_toolbar_url_view`, `location_bar_edit_text`) normalized through `VaultEntry.normalizeDomain()`, failing closed to `null` otherwise.
4. **Tiered confirmation policy:**
   - `LOW_PROFILE` (e.g., first name, city, loyalty number): allowed in `owner_turn` with scope match.
   - `PII` (street address, phone, email, DOB): requires presence + trusted announcement (`ANNOUNCE` / text card).
   - `LOGIN_SECRET` (passwords, TOTP): requires presence + package/domain binding + trusted announcement (or owner biometric confirmation when `require_biometric` is set on the entry).
   - `FINANCIAL_SECRET` (payment cards, bank routing, SSN): requires presence + catastrophic "yes" (§5.5 step 6 / 6b) or device biometric unlock (`BiometricPrompt`) every time.
5. **Direct injection without clipboard leakage:**
   - Actuator injects directly via `AccessibilityNodeInfo.ACTION_SET_TEXT` (or `AutofillService` `FillResponse` when running as the system autofill provider), zeroes the plaintext `char[]`/`byte[]` buffer immediately, and returns `{status: "UNVERIFIED", detail: "filled vault://login/spotify#password [redacted]"}` to the session (or `VERIFIED` only when a post-action oracle confirms the task outcome).
   - Clipboard is **never** used (prevents background clipboard snooping and keyboard history leaks).
   - Secrets are **never** written to `AuditChain`, `TaskRecords`, `AppMemory`, `Conversation`, or logcat.

### 3.2 Coexistence with Existing Password Managers & Passkeys

VOS should work *with* modern Android credential infrastructure, not fight it:

- **KeePassDX / Bitwarden / 1Password coexistence:** Users who already keep passwords in KeePassDX (as on Phone B) do not have to duplicate secrets into VOS Vault. VOS treats third-party password managers and Android `CredentialManager` (Passkeys) as a first-class handoff:
  - When a login field triggers the system `Autofill` or `CredentialManager` sheet, `UiSafetyGate` detects the system credential prompt and either hands off cleanly to `NEEDS_USER` (for biometric passkey confirmation) or lets the owner approve autofill via trusted path.
  - VOS Vault shines for **structured personal info** (addresses, contact details, vehicle/travel/medical profiles, frequently used form fields) and **owner-enrolled app logins / TOTP** that the owner explicitly wants hands-free fill for.
- **Optional VOS AutofillService (M3/M4):** `com.vos.actuator` can optionally expose an Android `AutofillService` (`BIND_AUTOFILL_SERVICE`) backed by `OwnerVault`, giving standard Android apps native autofill *even when the owner is tapping manually*, while still keeping zero `INTERNET`.

---

## 4. Making Computer-Use Actually Work on Android (Phased Execution Plan)

### Phase 1 — Pure-JVM Core Engine & Vault (Done in this branch; T0 CI-verified)
Everything that does not need physical hardware is built as pure-JVM, deterministic, fail-closed Java in `actuator`:
- `com.vos.actuator.vault`: `VaultEntry`, `VaultSealer`, `AesGcmVaultSealer`, `OwnerVault`, `Totp` + full unit tests (`OwnerVaultTest`, `TotpTest`).
- `com.vos.actuator.ui`:
  - `UiNode`, `ScreenSnapshot` (including `ScreenSnapshot.PrunedObservation` / `pruneForModel` and fuzzy Jaccard `ScreenSnapshot.Signature` + secret redaction)
  - `CoordTransform` (`vos.img_xform/0` + all 34 M3-COORD-01 test cases + 1,000-point property test)
  - `ScreenSettler` (300 ms quiescence, busy indicators, always-moving region tracking)
  - `DoneOracle` (`success_when` predicate DSL evaluated before LLM calls)
  - `TaskScope`, `UiSafetyGate` (window-owner, blocked areas, commit-button lexicon, exact-copy taint, vault gate)
  - `StuckDetector` (repeat / unchanged / oscillation signals)
  - `AppMemory` (cards, screen notes, transitions, scored tips, tree trust, actuator-authored/taught parameterized routes)
  - `UiAction`, `UiActionCodec`, `UiAgentBridge`, `UiLoopController` (serialized capture→gate→act, stale-observation checks, per-turn pinned `TaskScope`, vault-fill echo redaction, oracle-over-confession status codes)
- `HandsService`, `AndroidScreenPlatform`, `VaultActivity` (`FLAG_SECURE`, non-exported), IPC Protocol v7 (`IVosActuator.observeScreen` / `executeUiAction`), session `UiStepCodec` & `UiStepRunner`, and `eval/m3/ui-vault-smoke.sh`.
- `docs/TESTS.md`: canonical test registry with `device:` / `sound:` / `vendor:` / `replayable:` tags.

### Phase 2 — Screenshots, Trusted-Path UI & Expanded Emulator Suite (Next; zero Phone B needed)
Wire `com.vos.actuator.ui` and `OwnerVault` to live Android APIs and verify on `vos_emu_lane_api36`:
1. **`AndroidScreenPlatform`**: translates live `AccessibilityService.getWindows()` + `AccessibilityNodeInfo` + `WindowManager.getCurrentWindowMetrics()` into `ScreenSnapshot`, captures screenshots via `AccessibilityService.takeScreenshot()` (with pre-scale solid-fill masking of IME, status/nav insets, other packages' windows, and `FLAG_SECURE` wireframe fallback), executes `dispatchGesture` / `ACTION_SET_TEXT` / `performGlobalAction`.
2. **`ActuatorKeystoreKeys`**: StrongBox-backed Android Keystore `SecretKey` wrapping `AesGcmVaultSealer` (same proven pattern as `session`'s `KeystoreKeys`, in actuator CE storage).
3. **Binder Protocol v7 (`IVosActuator` / `IVosSession`)**:
   - `observeScreen(turnId, taskId)` → returns pruned element list + redacted vault directory + image `ParcelFileDescriptor` + `vos.img_xform/0` JSON.
   - `executeUiAction(turnId, taskId, actionJson)` → runs `UiSafetyGate`, `CoordTransform`, `OwnerVault`, and `AndroidScreenPlatform`; returns `VERIFIED | UNVERIFIED | VETOED | NEEDS_USER | FAILED` + oracle diff + stuck signals.
4. **Session `UiStepBackend` (`ui_step` + `ui_verify` in `model_policy.json`)**:
   - Uses stable prompt prefix caching, low reasoning effort, ≤150 output tokens, 8 s hedged retry, 30 s stall cap, and bounded escalation (max 2 steps on larger model with full frame).
5. **Emulator Suite (`eval/m3/`)**:
   - Run Settings, Clock, Calculator, Files, Vanadium, and a **Vault Login & Anti-Phishing Fixture App** on `vos_emu_lane_api36` using `eval/emulator/start-avd.sh` + snapshot restore (`adb emu avd snapshot load`).
   - Run **Desktop Replay Harness** (`eval/replay/`) against recorded `(ScreenSnapshot, action, oracle)` streams in CI so prompt/loop regressions fail in seconds with $0 API spend.

### Phase 3 — Real Hardware & Tier P/F Hardening (Once Phone B arrives)
1. Run `docs/runbooks/phone-arrival.md` (S-01 flash/relock, S-03, S-27a duplex, S-07/S-08 AEC/soak).
2. Wire `BiometricPrompt` confirmation for `FINANCIAL_SECRET` / high-security `LOGIN_SECRET` vault entries and `OwnerPresence` panel-only `InputDevice` ID filtering (`S-09`, `S-35`).
3. Validate `M3-COORD-02` (5 real screens portrait + landscape, `Surface.ROTATION_*` mapping) and `M3-IMG-01` (offline JPEG/WebP quality × long-edge knee sweep on desktop).
4. Add Tier F patches `F7` (tagged `vos-inject` input injection for apps blocking `dispatchGesture`) and `F5` (local-only `FLAG_SECURE` capture, never uploaded).

---

## 5. Key Trade-offs and Non-Negotiables

| Topic | Decision | Why |
|---|---|---|
| Where Vault lives | `com.vos.actuator` CE only | Zero `INTERNET`; session RCE (A5) cannot dump logins or PII |
| Can the LLM ever read a password? | **No.** Opaque `vault://` handles only | Prompt injection (A1) cannot ask the model to repeat or exfiltrate secrets |
| Clipboard for autofill? | **Never.** Direct `ACTION_SET_TEXT` / `AutofillService` | Eliminates clipboard history and background snooping |
| Password into non-password field? | **Vetoed (`blocked_area`)** | Prevents tricking VOS into typing credentials into search/chat/URL bars |
| Unbound login into wrong app/domain? | **Vetoed (`scope_violation`)** | Blocks phishing lookalikes and cross-app credential theft |
| On-device vs cloud `ui_step` | Cloud in 1.0 (decision 30); `DoneOracle` + `AppMemory` route replay run locally at 0 ms / $0 | Proven feasible on Panther; route replay makes repeat tasks feel instant |
| Third-party password managers | Coexist via Android `AutofillService` / `CredentialManager` | Users keep KeePassDX / Passkeys without forced migration |

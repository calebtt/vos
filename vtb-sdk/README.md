# vtb-sdk — `com.vos.vtb`

Zero-dependency Android library for VOS Tool Bus (VTB v0) providers and actuator-side dispatch (TARGET-PLAN §3.4, M5-VTB-01..08, M5-TEAM-01).

## Components

- `VtbContract` — provider action (`com.vos.vtb.PROVIDER`), `com.vos.vtb.tools` meta-data key, `res/raw/vtb_tools.json` resource name, and `com.vos.permission.BIND_VTB_PROVIDER`.
- `VtbManifestParser` & `VtbProviderManifest` — strict parser for `vtb_tools.json` manifests (effect classes, model-class hints, bounded payload sizes).
- `VtbRegistry` & `LadderRouter` — installed provider registry and rung-2 vs rung-8 tool routing (`M5-LAD-01`).
- `VtbBinderAuth` & `VtbCallerIdentity` — calling UID / package / APK signing-certificate SHA-256 verification and permission-squatting refusal (`M5-VTB-03`).
- `VtbDispatcher` & `VtbInboundGate` — effect-class policy enforcement (preventing irreversible acts from being downgraded to reversible), oracle verification, confirmation gating, and per-provider inbound rate limiting (`M5-VTB-02`, `M5-VTB-04..06`).
- `PeerAgentDelegator` — bounded sub-goal delegation to peer VTB agents (`M5-TEAM-01`).
- `VtbConformanceKit` — offline conformance runner for third-party VTB providers (`M5-VTB-07`).

## Test

```bash
./gradlew :vtb-sdk:testDebugUnitTest
```

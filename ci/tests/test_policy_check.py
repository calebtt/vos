"""Negative tests for ci/policy_check.py: every rule must FAIL on a violating fixture.

Fixtures are synthetic aapt2 xmltree dumps, dex files and APK zips built in a temp dir at test
time. Retired names and secrets are never written into this file: they are read from
ci/retired-names.txt or generated at runtime.
"""

import json
import os
import secrets
import string
import struct
import tempfile
import unittest
import zipfile
from pathlib import Path

import policy_check as pc

CI = Path(__file__).resolve().parents[1]
NS = "http://schemas.android.com/apk/res/android:"


def xmltree(package, permissions=(), components=(), app_attrs=(), defines=()):
    """A dump in aapt2 `dump xmltree` layout. components: (kind, name, exported, permission, actions, meta);
    defines: (name, protectionLevel int or None) for <permission> elements."""
    lines = [
        "N: android=http://schemas.android.com/apk/res/android (line=2)",
        "  E: manifest (line=2)",
        f'    A: package="{package}" (Raw: "{package}")',
    ]
    for name, level in defines:
        lines += ["      E: permission (line=4)", f'        A: {NS}name(0x01010003)="{name}" (Raw: "{name}")']
        if level is not None:
            lines.append(f"        A: {NS}protectionLevel(0x01010009)=0x{level:08x}")
    for p in permissions:
        lines += ["      E: uses-permission (line=5)", f'        A: {NS}name(0x01010003)="{p}" (Raw: "{p}")']
    lines.append("      E: application (line=9)")
    for name, value in app_attrs:
        lines.append(f"        A: {NS}{name}(0x0101000f)={value}")
    for kind, name, exported, perm, actions, meta in components:
        lines += [f"          E: {kind} (line=10)", f'            A: {NS}name(0x01010003)="{name}" (Raw: "{name}")']
        if perm:
            lines.append(f'            A: {NS}permission(0x01010006)="{perm}" (Raw: "{perm}")')
        if exported is not None:
            lines.append(f"            A: {NS}exported(0x01010010)={'true' if exported else 'false'}")
        if actions:
            lines.append("              E: intent-filter (line=12)")
            for a in actions:
                lines += ["                  E: action (line=13)",
                          f'                    A: {NS}name(0x01010003)="{a}" (Raw: "{a}")']
        for m in meta:
            lines += ["              E: meta-data (line=15)", f'                A: {NS}name(0x01010003)="{m}" (Raw: "{m}")']
    return "\n".join(lines) + "\n"


def facts(*args, **kwargs):
    return pc.manifest_facts(pc.parse_xmltree(xmltree(*args, **kwargs)))


def make_dex(strings_):
    """Minimal dex: header + string_ids + string_data (enough for policy_check.dex_strings)."""
    header = bytearray(0x70)
    header[0:8] = b"dex\n035\x00"
    ids_off = 0x70
    data_off = ids_off + 4 * len(strings_)
    ids, data = bytearray(), bytearray()
    for s in strings_:
        ids += struct.pack("<I", data_off + len(data))
        raw = s.encode("utf-8")
        assert len(raw) < 0x80
        data += bytes([len(raw)]) + raw + b"\x00"
    struct.pack_into("<II", header, 0x38, len(strings_), ids_off)
    return bytes(header + ids + data)


ACTUATOR_OK = dict(
    package="com.vos.actuator",
    defines=[("com.vos.permission.SESSION", 0x2)],
    permissions=["android.permission.RECORD_AUDIO", "com.vos.permission.ACTUATOR"],
    components=[
        ("service", "com.vos.actuator.ActuatorService", True, "com.vos.permission.SESSION", [], []),
        ("activity", "com.vos.actuator.ChatActivity", True, None, ["android.intent.action.MAIN"], []),
        ("service", "com.vos.actuator.HandsService", True, "android.permission.BIND_ACCESSIBILITY_SERVICE",
         ["android.accessibilityservice.AccessibilityService"], ["android.accessibilityservice"]),
        ("service", "com.vos.actuator.NotificationsService", True,
         "android.permission.BIND_NOTIFICATION_LISTENER_SERVICE",
         ["android.service.notification.NotificationListenerService"], []),
        ("service", "com.vos.actuator.SummonTile", True, "android.permission.BIND_QUICK_SETTINGS_TILE",
         ["android.service.quicksettings.action.QS_TILE"], []),
        ("service", "com.vos.actuator.VosAssistService", True, "android.permission.BIND_VOICE_INTERACTION",
         ["android.service.voice.VoiceInteractionService"], ["android.voice_interaction"]),
        ("service", "com.vos.actuator.VosAssistSessionService", True, "android.permission.BIND_VOICE_INTERACTION", [], []),
        ("service", "com.vos.actuator.VosRecognitionService", True, "android.permission.BIND_VOICE_INTERACTION",
         ["android.speech.RecognitionService"], []),
    ],
)
SESSION_OK = dict(
    package="com.vos.session",
    defines=[("com.vos.permission.ACTUATOR", 0x2)],
    permissions=["android.permission.INTERNET", "android.permission.POST_NOTIFICATIONS", "com.vos.permission.SESSION"],
    components=[
        ("activity", "com.vos.session.MainActivity", True, None, ["android.intent.action.MAIN"], []),
        ("service", "com.vos.session.SessionService", True, "com.vos.permission.ACTUATOR", [], []),
    ],
)


# Protection levels as the framework manifest in android.jar defines them (android-35).
PLATFORM_LEVELS = {
    "android.permission.INTERNET": 0x0,
    "android.permission.POST_NOTIFICATIONS": 0x1,
    "android.permission.RECORD_AUDIO": 0x1001,
    "android.permission.CAPTURE_AUDIO_HOTWORD": 0x04000012,
    "android.permission.ACCESS_ULTRASOUND": 0x12,
    "android.permission.BIND_ACCESSIBILITY_SERVICE": 0x2,
}


class PermissionRules(unittest.TestCase):
    def setUp(self):
        self.actuator_denied = pc.read_list(CI / "actuator-denied-permissions.txt")
        self.session_denied = (pc.read_list(CI / "session-denied-permissions.txt")
                               + pc.read_list(CI / "privileged-permissions.txt"))

    def test_clean_fixtures_pass(self):
        self.assertEqual([], pc.check_denied_permissions("actuator", facts(**ACTUATOR_OK), self.actuator_denied))
        self.assertEqual([], pc.check_denied_permissions("session", facts(**SESSION_OK), self.session_denied))
        self.assertEqual([], pc.check_no_sensitive_components("session", facts(**SESSION_OK)))

    def test_actuator_with_internet_fails(self):
        f = facts("com.vos.actuator", ["android.permission.RECORD_AUDIO", "android.permission.INTERNET"])
        fails = pc.check_denied_permissions("actuator", f, self.actuator_denied)
        self.assertEqual(1, len(fails))
        self.assertIn("android.permission.INTERNET", fails[0])

    def test_session_with_record_audio_fails(self):
        f = facts("com.vos.session", ["android.permission.INTERNET", "android.permission.RECORD_AUDIO"])
        self.assertTrue(pc.check_denied_permissions("session", f, self.session_denied))

    def test_session_with_privileged_permission_fails(self):
        for perm in ("android.permission.MODIFY_AUDIO_ROUTING", "android.permission.CAPTURE_AUDIO_OUTPUT",
                     "android.permission.WRITE_SECURE_SETTINGS", "android.permission.BIND_DEVICE_ADMIN"):
            f = facts("com.vos.session", ["android.permission.INTERNET", perm])
            self.assertTrue(pc.check_denied_permissions("session", f, self.session_denied), perm)

    def test_own_guard_permissions_are_signature(self):
        self.assertEqual([], pc.check_own_permission("actuator", facts(**ACTUATOR_OK)))
        self.assertEqual([], pc.check_own_permission("session", facts(**SESSION_OK)))

    def test_own_guard_permission_downgraded_or_missing_fails(self):
        # normal, dangerous, signature|privileged, signature|knownSigner, no level, not defined at all
        for defines in ([("com.vos.permission.ACTUATOR", 0x0)], [("com.vos.permission.ACTUATOR", 0x1)],
                        [("com.vos.permission.ACTUATOR", 0x12)], [("com.vos.permission.ACTUATOR", 0x08000002)],
                        [("com.vos.permission.ACTUATOR", None)], []):
            f = facts(**{**SESSION_OK, "defines": defines})
            fails = pc.check_own_permission("session", f)
            self.assertEqual(1, len(fails), defines)
            self.assertIn("com.vos.permission.ACTUATOR", fails[0])

    def test_session_with_unlisted_privileged_permission_fails(self):
        self.assertEqual([], pc.check_no_privileged_permissions("session", facts(**SESSION_OK), PLATFORM_LEVELS))
        for perm in ("android.permission.CAPTURE_AUDIO_HOTWORD", "android.permission.ACCESS_ULTRASOUND"):
            self.assertNotIn(perm, self.session_denied)  # caught by its protection flags, not the fixed list
            f = facts("com.vos.session", ["android.permission.INTERNET", perm])
            fails = pc.check_no_privileged_permissions("session", f, PLATFORM_LEVELS)
            self.assertEqual(1, len(fails), perm)
            self.assertIn(perm, fails[0])
        self.assertTrue(pc.is_signature_privileged(0x3))  # legacy signatureOrSystem
        self.assertFalse(pc.is_signature_privileged(0x2))

    def test_platform_levels_from_the_sdk(self):
        try:
            sdk = pc.find_sdk(CI.parent)
            aapt2 = pc.build_tool(sdk, "aapt2")
            _, levels = pc.platform_permission_levels(aapt2, sdk)
        except SystemExit as e:
            self.skipTest(f"no Android SDK: {e}")
        self.assertTrue(pc.is_signature_privileged(levels["android.permission.CAPTURE_AUDIO_HOTWORD"]))
        self.assertTrue(pc.is_signature_privileged(levels["android.permission.MODIFY_AUDIO_ROUTING"]))
        self.assertFalse(pc.is_signature_privileged(levels["android.permission.INTERNET"]))
        self.assertFalse(pc.is_signature_privileged(levels["android.permission.POST_NOTIFICATIONS"]))

    def test_session_with_a11y_or_nls_permission_fails(self):
        for perm in ("android.permission.BIND_ACCESSIBILITY_SERVICE",
                     "android.permission.BIND_NOTIFICATION_LISTENER_SERVICE"):
            f = facts("com.vos.session", [perm])
            self.assertTrue(pc.check_denied_permissions("session", f, self.session_denied), perm)

    def test_session_hosting_accessibility_service_fails(self):
        f = facts("com.vos.session", components=[(
            "service", "com.vos.session.Hands", False, "android.permission.BIND_ACCESSIBILITY_SERVICE",
            ["android.accessibilityservice.AccessibilityService"], ["android.accessibilityservice"])])
        fails = pc.check_no_sensitive_components("session", f)
        self.assertEqual(1, len(fails))
        self.assertIn("com.vos.session.Hands", fails[0])

    def test_session_hosting_notification_listener_fails(self):
        f = facts("com.vos.session", components=[(
            "service", ".Nls", None, None, ["android.service.notification.NotificationListenerService"], [])])
        self.assertTrue(pc.check_no_sensitive_components("session", f))

    def test_wrong_package_fails(self):
        self.assertTrue(pc.check_package("session", facts("com.example.session")))

    def test_debuggable_release_fails(self):
        f = facts("com.vos.session", app_attrs=[("debuggable", "true")])
        self.assertTrue(pc.check_not_debuggable("session", f))
        self.assertEqual([], pc.check_not_debuggable("session", facts(**SESSION_OK)))


class ExportedRules(unittest.TestCase):
    def setUp(self):
        self.session_allow = pc.read_exported_allowlist(CI / "exported-components-session.txt")
        self.actuator_allow = pc.read_exported_allowlist(CI / "exported-components-actuator.txt")

    def test_declared_components_pass(self):
        self.assertEqual([], pc.check_exported("session", facts(**SESSION_OK), self.session_allow))
        self.assertEqual([], pc.check_exported("actuator", facts(**ACTUATOR_OK), self.actuator_allow))

    def test_undeclared_exported_activity_fails(self):
        f = facts(**dict(SESSION_OK, components=SESSION_OK["components"] + [
            ("activity", "com.vos.session.DebugActivity", True, None, [], [])]))
        fails = pc.check_exported("session", f, self.session_allow)
        self.assertEqual(1, len(fails))
        self.assertIn("DebugActivity", fails[0])

    def test_implicitly_exported_component_fails(self):
        f = facts(**dict(ACTUATOR_OK, components=ACTUATOR_OK["components"] + [
            ("receiver", ".Boot", None, None, ["android.intent.action.BOOT_COMPLETED"], [])]))
        self.assertTrue(pc.check_exported("actuator", f, self.actuator_allow))

    def test_permission_mismatch_fails(self):
        f = facts("com.vos.actuator", components=[("service", "com.vos.actuator.ActuatorService", True, None, [], [])])
        fails = pc.check_exported("actuator", f, self.actuator_allow)
        self.assertTrue(any("has permission None" in x for x in fails))

    def test_exported_a11y_service_without_bind_permission_fails(self):
        comps = [c for c in ACTUATOR_OK["components"] if c[1] != "com.vos.actuator.HandsService"]
        comps.append(("service", "com.vos.actuator.HandsService", True, None,
                      ["android.accessibilityservice.AccessibilityService"], ["android.accessibilityservice"]))
        fails = pc.check_exported("actuator", facts(**dict(ACTUATOR_OK, components=comps)), self.actuator_allow)
        self.assertTrue(any("not guarded by android.permission.BIND_ACCESSIBILITY_SERVICE" in x for x in fails))

    def test_exported_nls_with_wrong_permission_fails(self):
        comps = [c for c in ACTUATOR_OK["components"] if c[1] != "com.vos.actuator.NotificationsService"]
        comps.append(("service", "com.vos.actuator.NotificationsService", True, "com.vos.permission.SESSION",
                      ["android.service.notification.NotificationListenerService"], []))
        fails = pc.check_exported("actuator", facts(**dict(ACTUATOR_OK, components=comps)), self.actuator_allow)
        self.assertTrue(any("not guarded by android.permission.BIND_NOTIFICATION_LISTENER_SERVICE" in x for x in fails))

    def test_unlisted_guarded_a11y_service_still_fails(self):
        f = facts(**dict(ACTUATOR_OK, components=ACTUATOR_OK["components"] + [
            ("service", "com.vos.actuator.OtherHands", True, "android.permission.BIND_ACCESSIBILITY_SERVICE",
             ["android.accessibilityservice.AccessibilityService"], [])]))
        self.assertTrue(any("OtherHands is not in the allowlist" in x
                            for x in pc.check_exported("actuator", f, self.actuator_allow)))

    def test_qs_tile_without_its_bind_permission_fails(self):
        comps = [c for c in ACTUATOR_OK["components"] if c[1] != "com.vos.actuator.SummonTile"]
        comps.append(("service", "com.vos.actuator.SummonTile", True, None,
                      ["android.service.quicksettings.action.QS_TILE"], []))
        fails = pc.check_exported("actuator", facts(**dict(ACTUATOR_OK, components=comps)), self.actuator_allow)
        self.assertTrue(any("not guarded by android.permission.BIND_QUICK_SETTINGS_TILE" in x for x in fails))

    def test_assistant_services_without_bind_permission_fail_even_if_allowlisted(self):
        # Each of the three, unguarded in the manifest and "-" in the allowlist: the hard guard still fails it.
        for c in ACTUATOR_OK["components"]:
            if not c[1].startswith("com.vos.actuator.Vos"):
                continue
            comps = [x for x in ACTUATOR_OK["components"] if x is not c] + [c[:3] + (None,) + c[4:]]
            allow = dict(self.actuator_allow)
            allow[(c[0], c[1])] = None
            fails = pc.check_exported("actuator", facts(**dict(ACTUATOR_OK, components=comps)), allow)
            self.assertTrue(any(c[1] in x and "not guarded by android.permission.BIND_VOICE_INTERACTION" in x
                                for x in fails), (c[1], fails))

    def test_debug_only_components_pass_in_debug_and_fail_in_release(self):
        debug_activity = ("activity", "com.vos.actuator.DebugSummonActivity", True, "android.permission.DUMP", [], [])
        f = facts(**dict(ACTUATOR_OK, components=ACTUATOR_OK["components"] + [debug_activity]))
        self.assertEqual([], pc.check_exported("actuator", f, pc.exported_allowlist(CI, "actuator", "debug")))
        release = pc.check_exported("actuator", f, pc.exported_allowlist(CI, "actuator", "release"))
        self.assertTrue(any("DebugSummonActivity is not in the allowlist" in x for x in release))
        # The debug list does not loosen the guard: the same activity without DUMP fails in debug.
        unguarded = ("activity", "com.vos.actuator.DebugSummonActivity", True, None, [], [])
        f2 = facts(**dict(ACTUATOR_OK, components=ACTUATOR_OK["components"] + [unguarded]))
        self.assertTrue(pc.check_exported("actuator", f2, pc.exported_allowlist(CI, "actuator", "debug")))

    def test_stale_allowlist_fails(self):
        f = facts("com.vos.actuator", components=[("service", "com.vos.actuator.ActuatorService", False,
                                                   "com.vos.permission.SESSION", [], [])])
        self.assertTrue(any("stale" in x for x in pc.check_exported("actuator", f, self.actuator_allow)))


class GoogleArtifactRules(unittest.TestCase):
    def setUp(self):
        self.groups, self.classes, self.actuator_classes = pc.read_forbidden(CI / "forbidden-artifacts.txt")

    def test_dependency_graph_rejects_play_firebase_mlkit(self):
        for coord in ("com.google.android.gms:play-services-base:18.5.0",
                      "com.google.firebase:firebase-messaging:24.0.0",
                      "com.google.mlkit:text-recognition:16.0.1",
                      "com.google.android.gms:play-services-mlkit-text-recognition:19.0.1"):
            self.assertTrue(pc.check_deps("session", [coord], self.groups), coord)
        self.assertEqual([], pc.check_deps("session", ["junit:junit:4.13.2", "com.google.guava:guava:33.0"],
                                           self.groups))

    def test_dex_parser_round_trip(self):
        self.assertEqual(["La;", "hello"], pc.dex_strings(make_dex(["La;", "hello"])))

    def test_apk_with_gms_class_fails(self):
        with tempfile.TemporaryDirectory() as tmp:
            apk = Path(tmp) / "bad.apk"
            with zipfile.ZipFile(apk, "w") as z:
                z.writestr("classes.dex", make_dex(["Lcom/vos/session/MainActivity;",
                                                    "Lcom/google/android/gms/common/GoogleApiAvailability;"]))
            dex = pc.apk_dex_strings(apk)
            fails = pc.check_forbidden_in_apk("session", dex, [], pc.apk_entries(apk),
                                              facts(**SESSION_OK), self.classes)
            self.assertTrue(any("com.google.android.gms" in x for x in fails))

    def test_apk_with_firebase_resources_and_version_file_fails(self):
        entries = ["classes.dex", "META-INF/com.google.firebase_firebase-common.version"]
        fails = pc.check_forbidden_in_apk("session", [], ["google_app_id"], entries, facts(**SESSION_OK),
                                          self.classes)
        self.assertTrue(any("google_app_id" in x for x in fails))
        self.assertTrue(any("com.google.firebase" in x for x in fails))

    def test_manifest_gms_meta_data_fails(self):
        f = facts("com.vos.session", components=[
            ("service", "com.google.firebase.messaging.FirebaseMessagingService", False, None, [], [])])
        self.assertTrue(pc.check_forbidden_in_apk("session", [], [], [], f, self.classes))

    def test_actuator_http_library_fails(self):
        dex = ["Lokhttp3/OkHttpClient;"]
        self.assertTrue(pc.check_forbidden_in_apk("actuator", dex, [], [], facts(**ACTUATOR_OK),
                                                  self.classes + self.actuator_classes))

    def test_documented_dex_exception_is_exact_and_per_app(self):
        exceptions = pc.read_exceptions(CI / "forbidden-exceptions.txt")
        allowed = exceptions["session"]
        probe = "com.google.android.gms.org.conscrypt"
        self.assertIn(probe, allowed)
        self.assertEqual([], pc.check_forbidden_in_apk("session", [probe], [], [], facts(**SESSION_OK),
                                                       self.classes, allowed))
        # Not a prefix: a class under it, or any other gms string, still fails.
        for other in ("com.google.android.gms.org.conscrypt.OpenSSLProvider",
                      "Lcom/google/android/gms/org/conscrypt/Conscrypt;", "com.google.android.gms.common"):
            self.assertTrue(pc.check_forbidden_in_apk("session", [probe, other], [], [], facts(**SESSION_OK),
                                                      self.classes, allowed), other)
        # Not for the other app.
        self.assertTrue(pc.check_forbidden_in_apk("actuator", [probe], [], [], facts(**ACTUATOR_OK),
                                                  self.classes, exceptions.get("actuator", frozenset())))
        # Not for resources, zip entries or manifest names, each on its own.
        self.assertTrue(pc.check_forbidden_in_apk("session", [], [probe], [], facts(**SESSION_OK),
                                                  self.classes, allowed))
        self.assertTrue(pc.check_forbidden_in_apk("session", [], [], [probe], facts(**SESSION_OK),
                                                  self.classes, allowed))
        manifest = facts("com.vos.session", components=[("service", probe + ".Svc", False, None, [], [])])
        self.assertTrue(pc.check_forbidden_in_apk("session", [], [], [], manifest, self.classes, allowed))

    def test_exceptions_file_rejects_malformed_lines(self):
        with tempfile.TemporaryDirectory() as tmp:
            bad = Path(tmp) / "x.txt"
            bad.write_text("nobody com.google.android.gms.x\n")
            with self.assertRaises(ValueError):
                pc.read_exceptions(bad)

    def test_clean_apk_passes(self):
        dex = ["Lcom/vos/session/MainActivity;", "Landroid/app/Activity;"]
        self.assertEqual([], pc.check_forbidden_in_apk("session", dex, ["VOS"], ["classes.dex"],
                                                       facts(**SESSION_OK), self.classes))


class ModelPolicyRules(unittest.TestCase):
    """M1-MODEL-02: an actuator task class (offline_grammar, ocr_commit, ...) never binds a cloud model."""

    def setUp(self):
        self.classes = set(pc.read_list(CI / "actuator-model-classes.txt"))
        self.shipped = json.loads((CI.parent / "session/src/main/res/raw/model_policy.json").read_text())

    def bound(self, task_class, model_id):
        policy = json.loads(json.dumps(self.shipped))
        policy["policy"][task_class] = [model_id]
        return json.dumps(policy)

    def test_shipped_policy_passes(self):
        self.assertEqual(pc.check_model_policy(json.dumps(self.shipped), self.classes), [])

    def test_offline_grammar_or_ocr_commit_on_a_cloud_model_fails(self):
        self.assertIn("offline_grammar", self.classes)
        self.assertIn("ocr_commit", self.classes)
        cloud = [e["id"] for e in self.shipped["registry"] if e.get("where", "").startswith("cloud:")]
        self.assertTrue(cloud)
        for task_class in self.classes:
            for model_id in cloud:
                fails = pc.check_model_policy(self.bound(task_class, model_id), self.classes)
                self.assertEqual(len(fails), 1, (task_class, model_id))
                self.assertIn(task_class, fails[0])

    def test_session_local_or_unplaced_model_fails_for_an_actuator_class(self):
        policy = json.loads(self.bound("offline_grammar", "s"))
        policy["registry"] += [{"id": "s", "kind": "grammar", "where": "on_device_session"}]
        self.assertEqual(len(pc.check_model_policy(json.dumps(policy), self.classes)), 1)
        policy["registry"][-1].pop("where")
        self.assertEqual(len(pc.check_model_policy(json.dumps(policy), self.classes)), 1)

    def test_on_device_actuator_model_passes(self):
        policy = json.loads(self.bound("ocr_commit", "a"))
        policy["registry"] += [{"id": "a", "kind": "ocr", "where": "on_device_actuator"}]
        self.assertEqual(pc.check_model_policy(json.dumps(policy), self.classes), [])

    def test_unknown_model_or_unreadable_policy_fails(self):
        self.assertEqual(len(pc.check_model_policy(self.bound("chat_voice", "ghost"), self.classes)), 1)
        self.assertEqual(len(pc.check_model_policy("{", self.classes)), 1)
        self.assertEqual(len(pc.check_model_policy("{}", self.classes)), 1)


class PrivappAllowlistRules(unittest.TestCase):
    """M4-PRIV-01 (#183): every privileged permission maps to a documented, test-covered capability."""

    def setUp(self):
        self.root = CI.parent
        self.priv_list = pc.read_list(CI / "privileged-permissions.txt")
        self.cap_map = json.loads((CI / "privapp-capability-map.json").read_text(encoding="utf-8"))
        self.overlay_xmls = {
            str(p.relative_to(self.root)): p.read_text(encoding="utf-8")
            for p in sorted((self.root / "image" / "overlays").rglob("privapp-permissions-*.xml"))
        }

    def test_shipped_privapp_capability_map_passes(self):
        self.assertTrue(self.overlay_xmls, "expected at least one privapp-permissions overlay XML")
        fails = pc.check_privapp_allowlist(
            self.root, self.priv_list, json.dumps(self.cap_map), self.overlay_xmls
        )
        self.assertEqual([], fails)

    def test_tier_p_actuator_overlay_grants_only_tier_p_permissions_to_actuator(self):
        rel = pc.TIER_P_ACTUATOR_OVERLAY_REL
        self.assertIn(rel, self.overlay_xmls)
        blocks, errors = pc.parse_privapp_xml(self.overlay_xmls[rel])
        self.assertEqual([], errors)
        self.assertEqual(["com.vos.actuator"], [pkg for pkg, _ in blocks])
        granted = set(blocks[0][1])
        self.assertIn("android.permission.MODIFY_AUDIO_ROUTING", granted)
        self.assertIn("android.permission.CAPTURE_AUDIO_OUTPUT", granted)
        # Signature-only / Tier F / non-goal / spike-gated / unplan-listed permissions must NEVER be in Tier P overlay.
        for forbidden in (
            "android.permission.CALL_AUDIO_INTERCEPTION",
            "android.permission.CAPTURE_MEDIA_OUTPUT",
            "android.permission.EXECUTE_APP_FUNCTIONS",
            "android.permission.PACKAGE_USAGE_STATS",
            "android.permission.INJECT_EVENTS",
            "android.permission.READ_FRAME_BUFFER",
            "android.permission.ACCESSIBILITY_MOTION_EVENT_OBSERVING",
            "android.permission.DEVICE_POWER",
            "android.permission.MANAGE_ACTIVITY_TASKS",
            "android.permission.CREATE_VIRTUAL_DEVICE",
            "com.vos.permission.BIND_VTB_PROVIDER",
        ):
            self.assertNotIn(forbidden, granted, f"Tier P overlay must not include {forbidden}")
        for perm in granted:
            meta = self.cap_map["permissions"][perm]
            self.assertEqual("P", meta["tier"], f"Tier P overlay must not grant non-Tier-P {perm}")
            self.assertIn(rel, meta["granted_in"])

    def test_denied_tier_f_and_signature_only_permissions_in_tier_p_overlay_fail(self):
        rel = pc.TIER_P_ACTUATOR_OVERLAY_REL
        bad_xml = (
            '<?xml version="1.0" encoding="utf-8"?>\n'
            '<permissions><privapp-permissions package="com.vos.actuator">'
            '<permission name="android.permission.CALL_AUDIO_INTERCEPTION" />'
            '<permission name="android.permission.INJECT_EVENTS" />'
            '<permission name="android.permission.MODIFY_AUDIO_ROUTING" />'
            '</privapp-permissions></permissions>\n'
        )
        overlays = dict(self.overlay_xmls)
        overlays[rel] = bad_xml
        cap = json.loads(json.dumps(self.cap_map))
        cap["permissions"]["android.permission.CALL_AUDIO_INTERCEPTION"]["granted_in"] = [rel]
        cap["permissions"]["android.permission.INJECT_EVENTS"]["granted_in"] = [rel]
        fails = pc.check_privapp_allowlist(
            self.root,
            self.priv_list,
            json.dumps(cap),
            overlays,
            actuator_denied=["android.permission.INTERNET", "android.permission.CALL_AUDIO_INTERCEPTION"],
            platform_levels={
                "android.permission.INJECT_EVENTS": pc.PROTECTION_SIGNATURE,
                "android.permission.MODIFY_AUDIO_ROUTING": pc.PROTECTION_SIGNATURE | pc.PROTECTION_FLAG_PRIVILEGED,
            },
        )
        self.assertTrue(any("actuator-denied permission android.permission.CALL_AUDIO_INTERCEPTION" in f for f in fails), fails)
        self.assertTrue(any("non-Tier-P permission android.permission.INJECT_EVENTS" in f for f in fails), fails)
        self.assertTrue(any("non-privileged platform permission android.permission.INJECT_EVENTS" in f for f in fails), fails)

        # Tier P overlay permission absent from platform_levels and not in PLATFORM_LEVEL_EXEMPT_NEWER_SDK fails.
        unknown_sdk_xml = (
            '<?xml version="1.0" encoding="utf-8"?>\n'
            '<permissions><privapp-permissions package="com.vos.actuator">'
            '<permission name="android.permission.EXECUTE_APP_FUNCTIONS" />'
            '</privapp-permissions></permissions>\n'
        )
        overlays2 = dict(self.overlay_xmls)
        overlays2[rel] = unknown_sdk_xml
        cap2 = json.loads(json.dumps(self.cap_map))
        for meta in cap2["permissions"].values():
            meta["granted_in"] = [g for g in meta["granted_in"] if g != rel]
        cap2["permissions"]["android.permission.EXECUTE_APP_FUNCTIONS"]["granted_in"] = [rel]
        fails2 = pc.check_privapp_allowlist(
            self.root,
            self.priv_list,
            json.dumps(cap2),
            overlays2,
            platform_levels={
                "android.permission.MODIFY_AUDIO_ROUTING": pc.PROTECTION_SIGNATURE | pc.PROTECTION_FLAG_PRIVILEGED,
                "android.permission.CAPTURE_AUDIO_OUTPUT": pc.PROTECTION_SIGNATURE | pc.PROTECTION_FLAG_PRIVILEGED,
                "android.permission.CAPTURE_VOICE_COMMUNICATION_OUTPUT": pc.PROTECTION_SIGNATURE | pc.PROTECTION_FLAG_PRIVILEGED,
                "android.permission.MEDIA_CONTENT_CONTROL": pc.PROTECTION_SIGNATURE | pc.PROTECTION_FLAG_PRIVILEGED,
            },
        )
        self.assertTrue(any("PLATFORM_LEVEL_EXEMPT_NEWER_SDK" in f and "EXECUTE_APP_FUNCTIONS" in f for f in fails2), fails2)

    def test_tier_p_privapp_parity_checks_both_directions(self):
        tier_s = {"uses_permissions": ["android.permission.RECORD_AUDIO", "com.vos.permission.ACTUATOR"]}
        tier_p_ok = {
            "uses_permissions": [
                "android.permission.RECORD_AUDIO",
                "com.vos.permission.ACTUATOR",
                "android.permission.MODIFY_AUDIO_ROUTING",
                "android.permission.CAPTURE_AUDIO_OUTPUT",
            ]
        }
        overlay = ["android.permission.MODIFY_AUDIO_ROUTING", "android.permission.CAPTURE_AUDIO_OUTPUT"]
        self.assertEqual([], pc.check_tier_p_privapp_parity(tier_s, tier_p_ok, overlay))

        # Boot-loop direction: APK requests privileged perm missing from allowlist XML.
        tier_p_extra = {
            "uses_permissions": tier_p_ok["uses_permissions"] + ["android.permission.WRITE_SECURE_SETTINGS"]
        }
        fails_extra = pc.check_tier_p_privapp_parity(tier_s, tier_p_extra, overlay)
        self.assertTrue(any("WRITE_SECURE_SETTINGS" in f and "missing from" in f for f in fails_extra), fails_extra)

        # Silent dead-grant direction: XML allowlists perm that tierP APK never requests.
        fails_dead = pc.check_tier_p_privapp_parity(
            tier_s, tier_p_ok, overlay + ["android.permission.INSTALL_PACKAGES"]
        )
        self.assertTrue(any("INSTALL_PACKAGES" in f and "does not request" in f for f in fails_dead), fails_dead)

        # Dropped Tier S permission direction.
        tier_p_dropped = {"uses_permissions": ["android.permission.MODIFY_AUDIO_ROUTING", "android.permission.CAPTURE_AUDIO_OUTPUT"]}
        fails_drop = pc.check_tier_p_privapp_parity(tier_s, tier_p_dropped, overlay)
        self.assertTrue(any("dropped Tier S permission" in f for f in fails_drop), fails_drop)

    def test_unlisted_overlay_permission_fails(self):
        xml = """<?xml version="1.0" encoding="utf-8"?>
<permissions>
  <privapp-permissions package="com.vos.actuator">
    <permission name="android.permission.UNDOCUMENTED_SUPER_POWER" />
  </privapp-permissions>
</permissions>
"""
        overlays = dict(self.overlay_xmls)
        overlays["image/overlays/fake/etc/permissions/privapp-permissions-fake.xml"] = xml
        fails = pc.check_privapp_allowlist(
            self.root, self.priv_list, json.dumps(self.cap_map), overlays
        )
        self.assertTrue(any("UNDOCUMENTED_SUPER_POWER" in f for f in fails), fails)

    def test_session_package_in_privapp_xml_fails(self):
        xml = """<?xml version="1.0" encoding="utf-8"?>
<permissions>
  <privapp-permissions package="com.vos.session">
    <permission name="android.permission.MEDIA_CONTENT_CONTROL" />
  </privapp-permissions>
</permissions>
"""
        overlays = dict(self.overlay_xmls)
        overlays["image/overlays/fake/etc/permissions/privapp-permissions-session.xml"] = xml
        fails = pc.check_privapp_allowlist(
            self.root, self.priv_list, json.dumps(self.cap_map), overlays
        )
        self.assertTrue(any("com.vos.session" in f for f in fails), fails)

    def test_missing_test_file_or_empty_test_refs_fails(self):
        bad = json.loads(json.dumps(self.cap_map))
        bad["permissions"]["android.permission.MODIFY_AUDIO_ROUTING"]["test_refs"] = [
            "actuator/src/test/java/com/vos/actuator/DoesNotExistTest.java"
        ]
        fails = pc.check_privapp_allowlist(
            self.root, self.priv_list, json.dumps(bad), self.overlay_xmls
        )
        self.assertTrue(any("DoesNotExistTest.java" in f for f in fails), fails)

        bad2 = json.loads(json.dumps(self.cap_map))
        bad2["permissions"]["android.permission.DEVICE_POWER"]["test_refs"] = []
        fails2 = pc.check_privapp_allowlist(
            self.root, self.priv_list, json.dumps(bad2), self.overlay_xmls
        )
        self.assertTrue(any("has no test_refs" in f for f in fails2), fails2)

    def test_stale_or_missing_capability_entry_fails(self):
        missing = json.loads(json.dumps(self.cap_map))
        missing["permissions"].pop("android.permission.DEVICE_POWER")
        fails = pc.check_privapp_allowlist(
            self.root, self.priv_list, json.dumps(missing), self.overlay_xmls
        )
        self.assertTrue(any("DEVICE_POWER" in f and "no entry" in f for f in fails), fails)

        stale = json.loads(json.dumps(self.cap_map))
        stale["permissions"]["android.permission.STALE_PERM"] = {
            "capability": "stale.cap",
            "tier": "P",
            "granted_in": [],
            "test_refs": ["ci/tests/test_policy_check.py"],
        }
        fails2 = pc.check_privapp_allowlist(
            self.root, self.priv_list, json.dumps(stale), self.overlay_xmls
        )
        self.assertTrue(any("STALE_PERM" in f and "stale" in f for f in fails2), fails2)

    def test_path_traversal_and_non_test_ref_fails(self):
        for bad_ref in ("/etc/hostname", "../../../../etc/passwd", "README.md"):
            bad = json.loads(json.dumps(self.cap_map))
            bad["permissions"]["android.permission.DEVICE_POWER"]["test_refs"] = [bad_ref]
            fails = pc.check_privapp_allowlist(
                self.root, self.priv_list, json.dumps(bad), self.overlay_xmls
            )
            self.assertTrue(any("escapes repo, or is not a test file" in f for f in fails), (bad_ref, fails))

    def test_arbitrary_or_empty_package_in_privapp_xml_fails(self):
        for pkg in ("", "com.evil.app"):
            xml = (
                '<?xml version="1.0" encoding="utf-8"?>\n'
                f'<permissions><privapp-permissions package="{pkg}">'
                '<permission name="android.permission.DEVICE_POWER" />'
                '</privapp-permissions></permissions>\n'
            )
            overlays = dict(self.overlay_xmls)
            rel = "image/overlays/fake/etc/permissions/privapp-permissions-evil.xml"
            overlays[rel] = xml
            cap = json.loads(json.dumps(self.cap_map))
            cap["permissions"]["android.permission.DEVICE_POWER"]["granted_in"] = [rel]
            fails = pc.check_privapp_allowlist(self.root, self.priv_list, json.dumps(cap), overlays)
            self.assertTrue(any(("empty package" if not pkg else "disallowed package") in f for f in fails), (pkg, fails))

    def test_malformed_capability_map_types_fail_cleanly(self):
        bad = json.loads(json.dumps(self.cap_map))
        bad["permissions"]["android.permission.DEVICE_POWER"]["capability"] = 5
        bad["permissions"]["android.permission.DEVICE_POWER"]["tier"] = 123
        bad["permissions"]["android.permission.DEVICE_POWER"]["granted_in"] = ["a", 7]
        fails = pc.check_privapp_allowlist(self.root, self.priv_list, json.dumps(bad), self.overlay_xmls)
        self.assertTrue(any("string capability" in f for f in fails), fails)
        self.assertTrue(any("invalid tier" in f for f in fails), fails)
        self.assertTrue(any("granted_in must be a list of strings" in f for f in fails), fails)

    def test_duplicate_json_key_duplicate_xml_grant_and_bad_xml_root_fail(self):
        dup_json = '{"permissions":{"a":{},"a":{}}}'
        fails_dup = pc.check_privapp_allowlist(self.root, ["a"], dup_json, {})
        self.assertTrue(any("duplicate JSON key" in f for f in fails_dup), fails_dup)

        dup_xml = (
            '<?xml version="1.0" encoding="utf-8"?>\n'
            '<permissions><privapp-permissions package="com.vos.actuator">'
            '<permission name="android.permission.DEVICE_POWER" />'
            '<permission name="android.permission.DEVICE_POWER" />'
            '</privapp-permissions></permissions>\n'
        )
        fails_xml = pc.check_privapp_allowlist(
            self.root, self.priv_list, json.dumps(self.cap_map), {"image/dup.xml": dup_xml}
        )
        self.assertTrue(any("duplicate permission" in f for f in fails_xml), fails_xml)

        bad_root = '<wrong-root><privapp-permissions package="com.vos.actuator" /></wrong-root>'
        fails_root = pc.check_privapp_allowlist(
            self.root, self.priv_list, json.dumps(self.cap_map), {"image/bad.xml": bad_root}
        )
        self.assertTrue(any("expected <permissions>" in f for f in fails_root), fails_root)


class AdrValidation(unittest.TestCase):
    def test_shipped_adrs_pass(self):
        self.assertEqual([], pc.check_adrs(CI.parent))

    def _make_valid_adr_tree(self, tmp):
        adr_dir = Path(tmp) / "docs" / "adr"
        adr_dir.mkdir(parents=True)
        (adr_dir / "0001-first-decision.md").write_text(
            "# ADR-0001: First Decision\n\n"
            "- **Status:** Accepted\n"
            "- **Date:** 2026-12-04\n\n"
            "## Context\nCtx.\n\n## Decision\nDec.\n\n## Consequences\nCons.\n",
            encoding="utf-8",
        )
        (adr_dir / "README.md").write_text(
            "# ADRs\n\n| ID | Title | Status | Date | File |\n|---|---|---|---|---|\n"
            "| ADR-0001 | First Decision | Accepted | 2026-12-04 | [0001-first-decision.md](0001-first-decision.md) |\n",
            encoding="utf-8",
        )
        return adr_dir

    def test_missing_index_entry_and_status_drift_fail(self):
        with tempfile.TemporaryDirectory() as tmp:
            adr_dir = self._make_valid_adr_tree(tmp)
            self.assertEqual([], pc.check_adrs(tmp))
            # Status mismatch between file and README index fails.
            (adr_dir / "README.md").write_text(
                "| ADR-0001 | First Decision | Proposed | 2026-12-04 | [0001-first-decision.md](0001-first-decision.md) |\n",
                encoding="utf-8",
            )
            fails = pc.check_adrs(tmp)
            self.assertTrue(any("Status 'Proposed'" in f for f in fails), fails)

            # Unlisted ADR file fails index parity.
            (adr_dir / "0002-second.md").write_text(
                "# ADR-0002: Second\n\n- **Status:** Proposed\n- **Date:** 2026-12-04\n\n"
                "## Context\nC.\n\n## Decision\nD.\n\n## Consequences\nE.\n",
                encoding="utf-8",
            )
            fails2 = pc.check_adrs(tmp)
            self.assertTrue(any("0002-second.md is missing from docs/adr/README.md" in f for f in fails2), fails2)

    def test_non_sequential_numbering_missing_section_and_bad_supersession_fail(self):
        with tempfile.TemporaryDirectory() as tmp:
            adr_dir = self._make_valid_adr_tree(tmp)
            # Gap in numbering (0001 -> 0003), missing ## Consequences, Superseded without Superseded-by.
            (adr_dir / "0003-gap.md").write_text(
                "# ADR-0003: Gap\n\n- **Status:** Superseded\n- **Date:** 2026-12-04\n\n"
                "## Context\nC.\n\n## Decision\nD.\n",
                encoding="utf-8",
            )
            (adr_dir / "README.md").write_text(
                "| ADR-0001 | First Decision | Accepted | 2026-12-04 | [0001-first-decision.md](0001-first-decision.md) |\n"
                "| ADR-0003 | Gap | Superseded | 2026-12-04 | [0003-gap.md](0003-gap.md) |\n",
                encoding="utf-8",
            )
            fails = pc.check_adrs(tmp)
            self.assertTrue(any("sequential" in f for f in fails), fails)
            self.assertTrue(any("missing required section '## Consequences'" in f for f in fails), fails)
            self.assertTrue(any("Superseded-by" in f for f in fails), fails)

    def test_dangling_superseded_by_target_fails(self):
        with tempfile.TemporaryDirectory() as tmp:
            adr_dir = self._make_valid_adr_tree(tmp)
            (adr_dir / "0001-first-decision.md").write_text(
                "# ADR-0001: First Decision\n\n"
                "- **Status:** Superseded\n"
                "- **Date:** 2026-12-04\n"
                "- **Superseded-by:** ADR-0099\n\n"
                "## Context\nCtx.\n\n## Decision\nDec.\n\n## Consequences\nCons.\n",
                encoding="utf-8",
            )
            (adr_dir / "README.md").write_text(
                "| ADR-0001 | First Decision | Superseded | 2026-12-04 | [0001-first-decision.md](0001-first-decision.md) |\n",
                encoding="utf-8",
            )
            fails = pc.check_adrs(tmp)
            self.assertTrue(any("nonexistent Superseded-by ADR-0099" in f for f in fails), fails)

    def test_stray_files_title_drift_bad_date_and_unexpected_superseded_by_fail(self):
        with tempfile.TemporaryDirectory() as tmp:
            adr_dir = self._make_valid_adr_tree(tmp)
            # Unexpected subdirectory and uppercase .MD file must fail.
            (adr_dir / "nested").mkdir()
            (adr_dir / "0002-bad.MD").write_text("# ADR-0002: Bad\n", encoding="utf-8")
            # Bad calendar date, title mismatch in README, and Superseded-by on Accepted ADR.
            (adr_dir / "0001-first-decision.md").write_text(
                "# ADR-0001: First Decision\n\n"
                "- **Status:** Accepted\n"
                "- **Date:** 2026-02-30\n"
                "- **Superseded-by:** ADR-0002\n\n"
                "## Context\nCtx.\n\n## Decision\nDec.\n\n## Consequences\nCons.\n",
                encoding="utf-8",
            )
            (adr_dir / "README.md").write_text(
                "| ADR-0001 | Wrong Title | Accepted | 2026-02-30 | [0001-first-decision.md](0001-first-decision.md) |\n"
                "| ADR-0009 | Stale Row | Accepted | 2026-12-04 | [0009-stale.md](0009-stale.md) |\n",
                encoding="utf-8",
            )
            fails = pc.check_adrs(tmp)
            self.assertTrue(any("unexpected non-file entry 'nested'" in f for f in fails), fails)
            self.assertTrue(any("0002-bad.MD does not match" in f for f in fails), fails)
            self.assertTrue(any("invalid calendar date '2026-02-30'" in f for f in fails), fails)
            self.assertTrue(any("has Superseded-by but Status is 'Accepted'" in f for f in fails), fails)
            self.assertTrue(any("has Title 'Wrong Title'" in f for f in fails), fails)
            self.assertTrue(any("stale entry ADR-0009" in f for f in fails), fails)


class RetiredNames(unittest.TestCase):
    def setUp(self):
        self.names = pc.read_list(CI / "retired-names.txt")
        self.assertTrue(self.names, "ci/retired-names.txt must list at least one name")

    def test_every_listed_name_is_caught(self):
        for name in self.names:
            text = f"package x;\n// moved from {name.upper()} here\n"
            fails = pc.check_retired({"session/src/X.java": text}, self.names)
            self.assertTrue(fails, name)
            self.assertIn("session/src/X.java:2", fails[0])

    def test_whole_token_match_only(self):
        self.assertEqual([], pc.check_retired({"a": "xfoobar foobarx"}, ["foobar"]))
        self.assertTrue(pc.check_retired({"a": "use foobar.thing"}, ["foobar"]))

    def test_scan_covers_code_build_and_ci_but_not_the_list_or_docs(self):
        with tempfile.TemporaryDirectory() as tmp:
            name = self.names[0]
            files = {
                "session/src/main/java/A.java": f"// {name}\n",
                ".github/workflows/ci.yml": f"name: {name}\n",
                "settings.gradle.kts": f'rootProject.name = "{name}"\n',
                "ci/retired-names.txt": f"{name}\n",
                "docs/TARGET-PLAN.md": f"Replaces {name}\n",
            }
            for rel, text in files.items():
                p = Path(tmp) / rel
                p.parent.mkdir(parents=True, exist_ok=True)
                p.write_text(text)
            texts = pc.retired_scan_texts(tmp, sorted(files))
            self.assertEqual({"session/src/main/java/A.java", ".github/workflows/ci.yml", "settings.gradle.kts"},
                             set(texts))
            self.assertEqual(3, len(pc.check_retired(texts, self.names)))


class Signing(unittest.TestCase):
    def test_release_sharing_debug_cert_fails(self):
        d = {(a, t): "ab" * 32 for a in pc.APPS for t in ("debug", "release")}
        fails, _ = pc.check_signers(d, require_signed_release=False)
        self.assertTrue(any("share signing cert" in x for x in fails))

    def test_split_release_signers_fail(self):
        d = {("actuator", "debug"): "aa" * 32, ("session", "debug"): "aa" * 32,
             ("actuator", "release"): "bb" * 32, ("session", "release"): "cc" * 32}
        fails, _ = pc.check_signers(d, require_signed_release=False)
        self.assertTrue(any("certs differ" in x for x in fails))

    def test_unsigned_release_fails_only_when_required(self):
        d = {("actuator", "debug"): "aa" * 32, ("session", "debug"): "aa" * 32,
             ("actuator", "release"): None, ("session", "release"): None}
        self.assertEqual([], pc.check_signers(d, require_signed_release=False)[0])
        self.assertTrue(pc.check_signers(d, require_signed_release=True)[0])

    def test_distinct_release_cert_passes(self):
        d = {("actuator", "debug"): "aa" * 32, ("session", "debug"): "aa" * 32,
             ("actuator", "release"): "bb" * 32, ("actuator", "tierP"): "bb" * 32,
             ("session", "release"): "bb" * 32}
        self.assertEqual([], pc.check_signers(d, require_signed_release=True)[0])

    def test_tier_p_signer_must_match_release_and_not_debug(self):
        base = {("actuator", "debug"): "aa" * 32, ("session", "debug"): "aa" * 32,
                ("actuator", "release"): "bb" * 32, ("session", "release"): "bb" * 32}
        d_diff = {**base, ("actuator", "tierP"): "cc" * 32}
        self.assertTrue(any("tierP and release certs differ" in x for x in pc.check_signers(d_diff, True)[0]))
        d_dbg = {**base, ("actuator", "tierP"): "aa" * 32}
        self.assertTrue(any("tierP and debug APKs share signing cert" in x for x in pc.check_signers(d_dbg, True)[0]))
        d_unsigned = {**base, ("actuator", "tierP"): None}
        self.assertTrue(any("tierP APK is unsigned" in x for x in pc.check_signers(d_unsigned, True)[0]))


GITLEAKS = pc.find_gitleaks(CI.parent)


@unittest.skipIf(GITLEAKS is None and os.environ.get("VOS_GITLEAKS") != "required",
                 "gitleaks not installed (ci/fetch-gitleaks.sh); CI sets VOS_GITLEAKS=required")
class Gitleaks(unittest.TestCase):
    def test_gitleaks_present_when_required(self):
        self.assertIsNotNone(GITLEAKS)

    def test_planted_token_is_found(self):
        alphabet = string.ascii_letters + string.digits
        token = "ghp_" + "".join(secrets.choice(alphabet) for _ in range(36))
        with tempfile.TemporaryDirectory() as tmp:
            (Path(tmp) / "dex-strings.txt").write_text(f"Lcom/vos/X;\nconst token = \"{token}\"\n")
            clean, _ = pc.run_gitleaks_dir(GITLEAKS, tmp)
            self.assertFalse(clean)

    def test_clean_dir_passes(self):
        with tempfile.TemporaryDirectory() as tmp:
            (Path(tmp) / "dex-strings.txt").write_text("Lcom/vos/session/MainActivity;\n")
            clean, out = pc.run_gitleaks_dir(GITLEAKS, tmp)
            self.assertTrue(clean, out)


if __name__ == "__main__":
    unittest.main()

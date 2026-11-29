import io
import json
import unittest
from contextlib import redirect_stdout
from dataclasses import replace

from eval.m4 import signature_tasks as m


class SignatureTasksTest(unittest.TestCase):
    def test_matrix_covers_all_11_signature_tasks_with_zero_comms_contact(self) -> None:
        errors = m.validate_matrix(m.REPO_ROOT)
        self.assertEqual([], errors, f"Unexpected M4-SIG-01 validation errors: {errors}")
        self.assertEqual(11, len(m.SIGNATURE_TASKS))
        by_id = {r.task_id: r for r in m.SIGNATURE_TASKS}
        self.assertTrue(by_id["sig.01_maps_traffic_duplex"].requires_sandboxed_play)
        self.assertEqual("M4-AUD-08", by_id["sig.01_maps_traffic_duplex"].gating_test)
        self.assertEqual("F-SEC-01", by_id["sig.08_read_flag_secure_screen"].gating_test)
        self.assertEqual("M2-SCREEN-01", by_id["sig.09_keep_screen_on_cooking"].gating_test)
        for row in m.SIGNATURE_TASKS:
            self.assertFalse(row.touches_phone_dialer_messaging)
            self.assertEqual("jvm_partial", row.tier_p_status)

    def test_validate_matrix_rejects_all_invalid_mutations(self) -> None:
        base = list(m.SIGNATURE_TASKS)

        bad_comms = list(base)
        bad_comms[0] = replace(bad_comms[0], touches_phone_dialer_messaging=True)
        self.assertTrue(
            any("forbids Phone/Dialer/Messaging" in e for e in m.validate_matrix(m.REPO_ROOT, bad_comms))
        )

        bad_play = list(base)
        bad_play[0] = replace(bad_play[0], requires_sandboxed_play=False)
        self.assertTrue(
            any("requires_sandboxed_play=True" in e for e in m.validate_matrix(m.REPO_ROOT, bad_play))
        )

        bad_sound = list(base)
        bad_sound[0] = replace(bad_sound[0], makes_sound=False)
        self.assertTrue(
            any("makes_sound=True" in e for e in m.validate_matrix(m.REPO_ROOT, bad_sound))
        )

        bad_gate = list(base)
        bad_gate[0] = replace(bad_gate[0], gating_test="free text gate")
        self.assertTrue(
            any("invalid gating_test token" in e for e in m.validate_matrix(m.REPO_ROOT, bad_gate))
        )

        bad_traversal = list(base)
        bad_traversal[0] = replace(bad_traversal[0], automated_refs=("../etc/passwd",))
        self.assertTrue(any("traversal" in e for e in m.validate_matrix(m.REPO_ROOT, bad_traversal)))

        bad_non_test = list(base)
        bad_non_test[0] = replace(bad_non_test[0], automated_refs=("README.md",))
        self.assertTrue(
            any("must be a test or eval script" in e for e in m.validate_matrix(m.REPO_ROOT, bad_non_test))
        )

        bad_status = list(base)
        bad_status[0] = replace(bad_status[0], tier_p_status="done")
        self.assertTrue(any("invalid tier_p_status" in e for e in m.validate_matrix(m.REPO_ROOT, bad_status)))

        missing_row = list(base[:-1])
        self.assertTrue(any("task set mismatch" in e for e in m.validate_matrix(m.REPO_ROOT, missing_row)))

    def test_cli_json_output_is_valid_and_exits_zero(self) -> None:
        buf = io.StringIO()
        with redirect_stdout(buf):
            rc = m.main(["--json"])
        self.assertEqual(0, rc)
        payload = json.loads(buf.getvalue())
        self.assertEqual("vos.eval.signature_tasks.v1", payload["schema"])
        self.assertEqual("M4-SIG-01", payload["test"])
        self.assertTrue(payload["report_only"])
        self.assertTrue(payload["valid"])
        self.assertEqual(11, payload["total_tasks"])
        self.assertEqual(0, payload["phone_dialer_messaging_contacts"])


if __name__ == "__main__":
    unittest.main()

import io
import json
import unittest
from contextlib import redirect_stdout
from dataclasses import replace

from eval.m4 import shell_contract_p as m


class ShellContractPTest(unittest.TestCase):
    def test_matrix_covers_all_22_tier_p_rows_and_excludes_rows_15_to_17(self) -> None:
        errors = m.validate_matrix(m.REPO_ROOT)
        self.assertEqual([], errors, f"Unexpected Tier-P validation errors: {errors}")
        rows = tuple(r.row for r in m.TIER_P_MATRIX)
        self.assertEqual(m.EXPECTED_TIER_P_ROWS, rows)
        self.assertEqual(22, len(rows))
        for excluded in (15, 16, 17):
            self.assertNotIn(excluded, rows)

    def test_sim_phone_rows_6_and_7_are_delayed_until_8a_and_duplex_maps_f6(self) -> None:
        by_row = {r.row: r for r in m.TIER_P_MATRIX}
        for sim_row in (6, 7):
            self.assertEqual("sim_phone", by_row[sim_row].device_gate)
            self.assertEqual("until_8a", by_row[sim_row].delayed_until)
            self.assertFalse(by_row[sim_row].emulator_verified)
        self.assertEqual("F6", by_row[8].tier_f_fallback)
        self.assertEqual("F6", by_row[19].tier_f_fallback)
        self.assertEqual("Must", by_row[18].priority)
        self.assertEqual("Must", by_row[19].priority)
        self.assertEqual("Must", by_row[20].priority)
        self.assertEqual("Should", by_row[21].priority)
        self.assertEqual("Must", by_row[22].priority)
        self.assertEqual("Must", by_row[23].priority)

    def test_validate_matrix_rejects_traversal_non_test_ref_and_delayed_emulator_flag(self) -> None:
        base = list(m.TIER_P_MATRIX)

        bad_traversal = list(base)
        bad_traversal[0] = replace(bad_traversal[0], automated_refs=("../etc/passwd",))
        self.assertTrue(
            any("traversal" in err for err in m.validate_matrix(m.REPO_ROOT, bad_traversal))
        )

        bad_non_test = list(base)
        bad_non_test[0] = replace(bad_non_test[0], automated_refs=("README.md",))
        self.assertTrue(
            any("must be a test or eval script" in err for err in m.validate_matrix(m.REPO_ROOT, bad_non_test))
        )

        bad_delayed_emu = list(base)
        idx_row6 = next(i for i, r in enumerate(bad_delayed_emu) if r.row == 6)
        bad_delayed_emu[idx_row6] = replace(bad_delayed_emu[idx_row6], emulator_verified=True)
        self.assertTrue(
            any("emulator_verified=False" in err for err in m.validate_matrix(m.REPO_ROOT, bad_delayed_emu))
        )

    def test_cli_json_output_is_valid_and_exits_zero(self) -> None:
        buf = io.StringIO()
        with redirect_stdout(buf):
            rc = m.main(["--json"])
        self.assertEqual(0, rc)
        payload = json.loads(buf.getvalue())
        self.assertEqual("vos.eval.shell_contract_p.v1", payload["schema"])
        self.assertEqual("M4-SHELL-nn", payload["test"])
        self.assertTrue(payload["valid"])
        self.assertEqual(22, payload["total_rows"])
        self.assertEqual([6, 7], payload["delayed_until_8a_rows"])


if __name__ == "__main__":
    unittest.main()

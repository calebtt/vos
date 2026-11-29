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

    def test_sim_phone_rows_6_and_7_are_delayed_and_tier_p_rows_are_honestly_partial(self) -> None:
        by_row = {r.row: r for r in m.TIER_P_MATRIX}
        for sim_row in (6, 7):
            self.assertEqual("sim_phone", by_row[sim_row].device_gate)
            self.assertEqual("until_8a", by_row[sim_row].delayed_until)
            self.assertEqual("delayed_until_8a", by_row[sim_row].tier_p_status)
            self.assertFalse(by_row[sim_row].emulator_verified)

        # Tier-P image rows must not falsely claim emulator verification before Pixel 7 image runs
        for row_num in (1, 8, 10, 11, 12, 18, 19, 20, 21, 22, 23):
            self.assertEqual("tier_p_image", by_row[row_num].device_gate)
            self.assertEqual("jvm_partial", by_row[row_num].tier_p_status)
            self.assertFalse(by_row[row_num].emulator_verified)

        self.assertEqual("F6", by_row[8].tier_f_fallback)
        self.assertEqual("F6", by_row[19].tier_f_fallback)
        self.assertEqual("Must", by_row[18].priority)
        self.assertEqual("Must", by_row[19].priority)
        self.assertEqual("Must", by_row[20].priority)
        self.assertEqual("Should", by_row[21].priority)
        self.assertEqual("Must", by_row[22].priority)
        self.assertEqual("Must", by_row[23].priority)

    def test_validate_matrix_rejects_all_invalid_mutations(self) -> None:
        base = list(m.TIER_P_MATRIX)

        # Path traversal & absolute path
        bad_traversal = list(base)
        bad_traversal[0] = replace(bad_traversal[0], automated_refs=("../etc/passwd",))
        self.assertTrue(any("traversal" in e for e in m.validate_matrix(m.REPO_ROOT, bad_traversal)))

        bad_abs = list(base)
        bad_abs[0] = replace(bad_abs[0], automated_refs=("/etc/passwd",))
        self.assertTrue(any("traversal" in e for e in m.validate_matrix(m.REPO_ROOT, bad_abs)))

        # Non-test ref & missing file
        bad_non_test = list(base)
        bad_non_test[0] = replace(bad_non_test[0], automated_refs=("README.md",))
        self.assertTrue(any("must be a test or eval script" in e for e in m.validate_matrix(m.REPO_ROOT, bad_non_test)))

        bad_missing = list(base)
        bad_missing[0] = replace(bad_missing[0], automated_refs=("eval/m4/does_not_exist.py",))
        self.assertTrue(any("missing ref file" in e for e in m.validate_matrix(m.REPO_ROOT, bad_missing)))

        # Invalid priority, device_gate, tier_f_fallback, sim_phone outside 6-7
        bad_prio = list(base)
        bad_prio[0] = replace(bad_prio[0], priority="Could")
        self.assertTrue(any("invalid priority" in e for e in m.validate_matrix(m.REPO_ROOT, bad_prio)))

        bad_gate = list(base)
        bad_gate[0] = replace(bad_gate[0], device_gate="root_shell")
        self.assertTrue(any("invalid device_gate" in e for e in m.validate_matrix(m.REPO_ROOT, bad_gate)))

        bad_f = list(base)
        bad_f[0] = replace(bad_f[0], tier_f_fallback="F99")
        self.assertTrue(any("invalid tier_f_fallback" in e for e in m.validate_matrix(m.REPO_ROOT, bad_f)))

        bad_sim = list(base)
        bad_sim[0] = replace(bad_sim[0], device_gate="sim_phone", delayed_until="until_8a", tier_p_status="delayed_until_8a")
        self.assertTrue(any("restricted to rows 6 and 7" in e for e in m.validate_matrix(m.REPO_ROOT, bad_sim)))

        # emulator_verified=True without device ref or on tier_p_image / delayed row
        idx_row2 = next(i for i, r in enumerate(base) if r.row == 2)
        bad_emu_no_device = list(base)
        bad_emu_no_device[idx_row2] = replace(
            bad_emu_no_device[idx_row2], emulator_verified=True, tier_p_status="verified_emulator"
        )
        self.assertTrue(
            any("requires at least one eval/ or androidTest/ ref" in e
                for e in m.validate_matrix(m.REPO_ROOT, bad_emu_no_device))
        )

        idx_row6 = next(i for i, r in enumerate(base) if r.row == 6)
        bad_delayed_emu = list(base)
        bad_delayed_emu[idx_row6] = replace(bad_delayed_emu[idx_row6], emulator_verified=True)
        self.assertTrue(any("emulator_verified=False" in e for e in m.validate_matrix(m.REPO_ROOT, bad_delayed_emu)))

        bad_sim_status = list(base)
        bad_sim_status[idx_row6] = replace(bad_sim_status[idx_row6], tier_p_status="jvm_partial")
        self.assertTrue(any("tier_p_status='delayed_until_8a'" in e for e in m.validate_matrix(m.REPO_ROOT, bad_sim_status)))

        bad_status = list(base)
        bad_status[0] = replace(bad_status[0], tier_p_status="unknown_status")
        self.assertTrue(any("invalid tier_p_status" in e for e in m.validate_matrix(m.REPO_ROOT, bad_status)))

        bad_tier_p_emu = list(base)
        bad_tier_p_emu[0] = replace(bad_tier_p_emu[0], emulator_verified=True, tier_p_status="verified_emulator")
        errs_tier_p = m.validate_matrix(m.REPO_ROOT, bad_tier_p_emu)
        self.assertTrue(any("device_gate='any_device'" in e for e in errs_tier_p))
        self.assertTrue(any("tier_p_status='jvm_partial'" in e for e in errs_tier_p))

        bad_status_mismatch = list(base)
        bad_status_mismatch[idx_row2] = replace(bad_status_mismatch[idx_row2], tier_p_status="verified_emulator")
        self.assertTrue(any("requires emulator_verified=True" in e for e in m.validate_matrix(m.REPO_ROOT, bad_status_mismatch)))

        # Duplicate row numbers
        dup = list(base) + [base[0]]
        self.assertTrue(any("duplicate row numbers" in e for e in m.validate_matrix(m.REPO_ROOT, dup)))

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
        self.assertEqual([5, 9, 13, 24, 25], payload["emulator_verified_rows"])
        self.assertEqual([6, 7], payload["delayed_until_8a_rows"])


if __name__ == "__main__":
    unittest.main()

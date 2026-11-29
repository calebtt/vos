"""Unit tests for eval/m3/shell_contract_s.py (M3-SHELL-S, #166)."""

from __future__ import annotations

import json
import subprocess
import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import shell_contract_s as sc  # noqa: E402


class ShellContractSTest(unittest.TestCase):
    def test_matrix_covers_all_required_tier_s_rows_and_paths_exist(self) -> None:
        errors = sc.validate_matrix(sc.REPO_ROOT)
        self.assertEqual([], errors, f"Unexpected matrix errors: {errors}")

    def test_sim_phone_rows_are_explicitly_delayed_until_8a(self) -> None:
        by_row = {r.row: r for r in sc.TIER_S_MATRIX}
        for sim_row in (6, 7):
            self.assertEqual("sim_phone", by_row[sim_row].device_gate)
            self.assertEqual("until_8a", by_row[sim_row].delayed_until)
        for non_sim_row in (1, 2, 3, 4, 5, 9, 10, 11, 24, 25):
            self.assertEqual("any_device", by_row[non_sim_row].device_gate)
            self.assertIsNone(by_row[non_sim_row].delayed_until)
            self.assertTrue(by_row[non_sim_row].emulator_verified)

    def test_cli_json_output_is_valid_and_exits_zero(self) -> None:
        proc = subprocess.run(
            [sys.executable, str(Path(__file__).resolve().parent / "shell_contract_s.py"), "--json"],
            check=False,
            capture_output=True,
            text=True,
        )
        self.assertEqual(0, proc.returncode, proc.stderr)
        data = json.loads(proc.stdout)
        self.assertTrue(data["valid"])
        self.assertEqual("M3-SHELL-S", data["test"])
        self.assertEqual(12, data["total_rows"])
        self.assertEqual([6, 7], data["delayed_until_8a_rows"])

    def test_validate_matrix_rejects_traversal_non_test_and_delayed_emulator_flag(self) -> None:
        bad_rows = list(sc.TIER_S_MATRIX)
        bad_rows[0] = sc.ShellContractRow(
            row=1,
            capability="Bad traversal",
            priority="Must",
            device_gate="any_device",
            delayed_until=None,
            automated_refs=("../etc/passwd", "docs/TARGET-PLAN.md"),
            emulator_verified=True,
            notes="",
        )
        bad_rows[5] = sc.ShellContractRow(
            row=6,
            capability="Bad delayed verified",
            priority="Must",
            device_gate="sim_phone",
            delayed_until="until_8a",
            automated_refs=("actuator/src/test/java/com/vos/actuator/comms/NotificationCommsTest.java",),
            emulator_verified=True,
            notes="",
        )
        errors = sc.validate_matrix(sc.REPO_ROOT, bad_rows)
        self.assertTrue(any("without traversal" in e for e in errors), errors)
        self.assertTrue(any("must be a test or eval script" in e for e in errors), errors)
        self.assertTrue(any("emulator_verified=False" in e for e in errors), errors)


if __name__ == "__main__":
    unittest.main()

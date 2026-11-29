#!/usr/bin/env python3
"""Unit tests for M3-IMG-01 (#91) desktop screenshot compression sweep harness."""

from __future__ import annotations

import json
import sys
import tempfile
import unittest
from pathlib import Path

from PIL import Image, ImageDraw

sys.path.insert(0, str(Path(__file__).resolve().parent))
import img_compression_sweep as sweep  # noqa: E402


class ImgCompressionSweepTest(unittest.TestCase):
    def test_format_spec_parsing(self) -> None:
        self.assertEqual(sweep.FormatSpec.parse("jpeg:75"), sweep.FormatSpec("jpeg:q75", "jpeg", 75))
        self.assertEqual(sweep.FormatSpec.parse("webp:80"), sweep.FormatSpec("webp:q80", "webp", 80))
        self.assertEqual(sweep.FormatSpec.parse("png"), sweep.FormatSpec("png", "png", None))
        self.assertEqual(sweep.FormatSpec.parse("png8"), sweep.FormatSpec("png8", "png8", None))
        with self.assertRaises(ValueError):
            sweep.FormatSpec.parse("gif:50")
        with self.assertRaises(ValueError):
            sweep.FormatSpec.parse("jpeg:120")

    def test_synthetic_sweep_and_recommendation(self) -> None:
        with tempfile.TemporaryDirectory(prefix="vos-sweep-test-") as tmp:
            frames = sweep.generate_synthetic_frames(Path(tmp))
            self.assertEqual(len(frames), 3)
            summaries = sweep.run_sweep(
                frames=frames,
                formats=[
                    sweep.FormatSpec.parse("jpeg:70"),
                    sweep.FormatSpec.parse("webp:70"),
                    sweep.FormatSpec.parse("png"),
                    sweep.FormatSpec.parse("png8"),
                ],
                long_edges=["720", "1000"],
                color_modes=["color", "gray"],
                variants=["full", "crop", "marks"],
                max_image_bytes=120_000,
            )
            self.assertEqual(len(summaries), 4 * 2 * 2 * 3)
            for cell in summaries:
                self.assertEqual(cell.frames, 3)
                self.assertGreater(cell.mean_bytes, 0)
                self.assertGreaterEqual(cell.mean_encode_ms, 0.0)
                if cell.fmt in ("png", "png8") or cell.fmt.startswith("webp:"):
                    self.assertEqual(cell.mask_intact_rate, 1.0, f"mask leaked in {cell}")

            rec = sweep.pick_recommended(summaries)
            self.assertIsNotNone(rec)
            assert rec is not None
            self.assertLessEqual(rec.max_bytes, 120_000)
            self.assertEqual(rec.mask_intact_rate, 1.0)

    def test_mask_integrity_detects_non_black_leak(self) -> None:
        img = Image.new("RGB", (200, 200), (255, 255, 255))
        draw = ImageDraw.Draw(img)
        draw.rectangle([40, 40, 120, 120], fill=(0, 0, 0))
        self.assertTrue(sweep.check_masks_intact(img, [(40, 40, 120, 120)], tolerance=10))

        # Corrupt a pixel inside the masked region — must be flagged as a leak.
        img.putpixel((80, 80), (200, 200, 200))
        self.assertFalse(sweep.check_masks_intact(img, [(40, 40, 120, 120)], tolerance=10))

    def test_cli_synthetic_outputs_json_and_markdown(self) -> None:
        with tempfile.TemporaryDirectory(prefix="vos-sweep-cli-") as tmp:
            json_out = Path(tmp) / "sweep.json"
            md_out = Path(tmp) / "sweep.md"
            rc = sweep.main(
                [
                    "--synthetic",
                    "--formats",
                    "webp:70,jpeg:75,png8",
                    "--long-edges",
                    "720,1000",
                    "--color-modes",
                    "color",
                    "--variants",
                    "full,marks",
                    "--json-out",
                    str(json_out),
                    "--md-out",
                    str(md_out),
                ]
            )
            self.assertEqual(rc, 0)
            data = json.loads(json_out.read_text(encoding="utf-8"))
            self.assertEqual(data["frames"], 3)
            self.assertEqual(len(data["cells"]), 3 * 2 * 1 * 2)
            self.assertIsNotNone(data["recommended"])
            md = md_out.read_text(encoding="utf-8")
            self.assertIn("M3-IMG-01 Screenshot Compression Sweep", md)
            self.assertIn("Recommended cheapest passing setting", md)


if __name__ == "__main__":
    unittest.main()

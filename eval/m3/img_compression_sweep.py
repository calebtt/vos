#!/usr/bin/env python3
"""
M3-IMG-01 (#91): Desktop screenshot compression sweep on stored frames (decision 39, §3.13).

Sweeps:
  format {JPEG q60..90, WebP q60..90, PNG reference, PNG-8 wireframes}
  x long edge {720, 896, 1000, 1280, 1568, native}
  x color mode {color, gray}
  x variant {full, crop, marks}

Evaluates the no-model half locally (zero cloud uploads):
  - encoded bytes (mean / p95 / max) vs per-image upload budget
  - encode time (ms)
  - PSNR (dB) vs native reference
  - FLAG_SECURE / out-of-scope mask integrity (verifying black mask boxes do not bleed)
  - optional local OCR text recall vs native reference (when --ocr is passed and tesseract exists)

Private frames in ~/vos-task-data are never committed to GitHub; pass --synthetic to run a
deterministic local verification sweep over synthetic light, dark, landscape, and masked UI frames.
"""

from __future__ import annotations

import argparse
import io
import json
import math
import os
import shutil
import statistics
import subprocess
import sys
import tempfile
import time
from dataclasses import dataclass, field
from pathlib import Path
from typing import Iterable, Sequence

from PIL import Image, ImageChops, ImageDraw, ImageOps, ImageStat

DEFAULT_FORMATS = (
    "jpeg:60",
    "jpeg:70",
    "jpeg:80",
    "jpeg:90",
    "webp:60",
    "webp:70",
    "webp:80",
    "webp:90",
    "png",
    "png8",
)
DEFAULT_LONG_EDGES = ("720", "896", "1000", "1280", "1568", "native")
DEFAULT_COLOR_MODES = ("color", "gray")
DEFAULT_VARIANTS = ("full", "crop", "marks")
DEFAULT_MAX_IMAGE_BYTES = 120_000
DEFAULT_MASK_TOLERANCE = 12
IMAGE_EXTENSIONS = {".png", ".jpg", ".jpeg", ".webp"}


@dataclass(frozen=True)
class FormatSpec:
    name: str
    codec: str
    quality: int | None = None

    @staticmethod
    def parse(raw: str) -> "FormatSpec":
        token = raw.strip().lower()
        if ":" in token:
            codec, q_str = token.split(":", 1)
            q = int(q_str)
            if codec not in ("jpeg", "webp") or not (1 <= q <= 100):
                raise ValueError(f"Unsupported format spec: {raw!r}")
            return FormatSpec(name=f"{codec}:q{q}", codec=codec, quality=q)
        if token in ("png", "png8"):
            return FormatSpec(name=token, codec=token, quality=None)
        raise ValueError(f"Unsupported format spec: {raw!r}")


@dataclass(frozen=True)
class FrameItem:
    name: str
    path: Path
    crop_box: tuple[int, int, int, int] | None = None
    mask_boxes: tuple[tuple[int, int, int, int], ...] = ()
    mark_boxes: tuple[tuple[int, int, int, int], ...] = ()


@dataclass
class CellSummary:
    fmt: str
    long_edge: str
    color_mode: str
    variant: str
    frames: int
    mean_bytes: float
    p95_bytes: float
    max_bytes: int
    within_budget_rate: float
    mean_encode_ms: float
    mean_psnr_db: float
    mask_intact_rate: float
    ocr_recall: float | None = None
    sample_dimensions: str = ""

    def to_dict(self) -> dict[str, object]:
        return {
            "format": self.fmt,
            "long_edge": self.long_edge,
            "color_mode": self.color_mode,
            "variant": self.variant,
            "frames": self.frames,
            "mean_bytes": round(self.mean_bytes, 1),
            "p95_bytes": round(self.p95_bytes, 1),
            "max_bytes": self.max_bytes,
            "within_budget_rate": round(self.within_budget_rate, 4),
            "mean_encode_ms": round(self.mean_encode_ms, 2),
            "mean_psnr_db": round(self.mean_psnr_db, 2),
            "mask_intact_rate": round(self.mask_intact_rate, 4),
            "ocr_recall": None if self.ocr_recall is None else round(self.ocr_recall, 4),
            "sample_dimensions": self.sample_dimensions,
        }


def generate_synthetic_frames(out_dir: Path) -> list[FrameItem]:
    """Creates stratified synthetic UI frames (light, dark, landscape, masked) for offline tests."""
    out_dir.mkdir(parents=True, exist_ok=True)
    specs = [
        ("settings_light", (1080, 2400), (245, 246, 250), (24, 28, 36), (30, 110, 230)),
        ("clock_dark", (1080, 2400), (18, 20, 26), (235, 240, 248), (110, 175, 255)),
        ("maps_landscape", (2400, 1080), (236, 240, 232), (32, 42, 36), (25, 135, 84)),
    ]
    items: list[FrameItem] = []
    for name, (w, h), bg, fg, accent in specs:
        img = Image.new("RGB", (w, h), bg)
        draw = ImageDraw.Draw(img)

        # Header bar + UI list rows + toggles (simulating Settings/Clock/Maps controls).
        draw.rectangle([0, 0, w, 120], fill=accent)
        draw.text((36, 44), f"VOS {name.replace('_', ' ').title()}", fill=(255, 255, 255))

        mark_boxes: list[tuple[int, int, int, int]] = []
        row_h = 110
        y = 160
        idx = 1
        while y + row_h < h - 180 and idx <= 8:
            box = (40, y, w - 40, y + row_h - 16)
            draw.rectangle(box, outline=fg, width=2)
            draw.text((64, y + 24), f"Setting row {idx}: Wi-Fi / Bluetooth / Alerts", fill=fg)
            toggle = (w - 160, y + 24, w - 72, y + 64)
            draw.rounded_rectangle(toggle, radius=18, fill=accent if idx % 2 == 0 else (150, 155, 165))
            mark_boxes.append(toggle)
            y += row_h
            idx += 1

        # Solid-black FLAG_SECURE / out-of-scope mask box (must stay dark after compression).
        mask_box = (w // 4, h - 220, (3 * w) // 4, h - 80)
        draw.rectangle(mask_box, fill=(0, 0, 0))

        crop_box = (24, 120, w - 24, h - 40)
        path = out_dir / f"{name}.png"
        img.save(path, format="PNG")
        meta_path = out_dir / f"{name}.json"
        meta_path.write_text(
            json.dumps(
                {
                    "crop_box": list(crop_box),
                    "mask_boxes": [list(mask_box)],
                    "mark_boxes": [list(b) for b in mark_boxes],
                }
            ),
            encoding="utf-8",
        )
        items.append(
            FrameItem(
                name=name,
                path=path,
                crop_box=crop_box,
                mask_boxes=(mask_box,),
                mark_boxes=tuple(mark_boxes),
            )
        )
    return items


def discover_frames(input_dir: Path, limit: int | None = None) -> list[FrameItem]:
    if not input_dir.exists():
        return []
    found: list[FrameItem] = []
    for path in sorted(input_dir.rglob("*")):
        if path.is_file() and path.suffix.lower() in IMAGE_EXTENSIONS:
            meta_file = path.with_suffix(".json")
            crop_box = None
            mask_boxes: tuple[tuple[int, int, int, int], ...] = ()
            mark_boxes: tuple[tuple[int, int, int, int], ...] = ()
            if meta_file.exists():
                try:
                    meta = json.loads(meta_file.read_text(encoding="utf-8"))
                    if isinstance(meta.get("crop_box"), list) and len(meta["crop_box"]) == 4:
                        crop_box = tuple(int(v) for v in meta["crop_box"])
                    if isinstance(meta.get("mask_boxes"), list):
                        mask_boxes = tuple(
                            tuple(int(v) for v in b) for b in meta["mask_boxes"] if len(b) == 4
                        )
                    if isinstance(meta.get("mark_boxes"), list):
                        mark_boxes = tuple(
                            tuple(int(v) for v in b) for b in meta["mark_boxes"] if len(b) == 4
                        )
                except (ValueError, OSError):
                    pass
            found.append(
                FrameItem(
                    name=str(path.relative_to(input_dir)),
                    path=path,
                    crop_box=crop_box,
                    mask_boxes=mask_boxes,
                    mark_boxes=mark_boxes,
                )
            )
            if limit is not None and len(found) >= limit:
                break
    return found


def apply_variant(
    img: Image.Image, item: FrameItem, variant: str
) -> tuple[Image.Image, tuple[tuple[int, int, int, int], ...]]:
    """Applies full / crop / marks variant and returns transformed image plus mask boxes in new coords."""
    if variant == "full":
        return img.copy(), item.mask_boxes

    if variant == "crop":
        if item.crop_box is None:
            w, h = img.size
            crop = (0, int(h * 0.05), w, int(h * 0.95))
        else:
            crop = item.crop_box
        l, t, r, b = crop
        l = max(0, min(l, img.width - 1))
        t = max(0, min(t, img.height - 1))
        r = max(l + 1, min(r, img.width))
        b = max(t + 1, min(b, img.height))
        cropped = img.crop((l, t, r, b))
        shifted_masks = []
        for ml, mt, mr, mb in item.mask_boxes:
            il = max(ml, l) - l
            it = max(mt, t) - t
            ir = min(mr, r) - l
            ib = min(mb, b) - t
            if ir > il and ib > it:
                shifted_masks.append((il, it, ir, ib))
        return cropped, tuple(shifted_masks)

    if variant == "marks":
        marked = img.copy()
        draw = ImageDraw.Draw(marked)
        boxes = item.mark_boxes
        if not boxes:
            w, h = marked.size
            boxes = ((w // 8, h // 4, w // 3, h // 4 + 60),)
        for idx, (l, t, r, b) in enumerate(boxes, start=1):
            draw.rectangle([l, t, r, b], outline=(220, 38, 38), width=3)
            draw.rectangle([l, max(0, t - 22), min(marked.width, l + 28), t], fill=(220, 38, 38))
            draw.text((l + 4, max(0, t - 20)), str(idx), fill=(255, 255, 255))
        return marked, item.mask_boxes

    raise ValueError(f"Unknown variant: {variant!r}")


def resize_long_edge(
    img: Image.Image,
    long_edge: str,
    mask_boxes: Sequence[tuple[int, int, int, int]],
) -> tuple[Image.Image, tuple[tuple[int, int, int, int], ...]]:
    if long_edge == "native":
        return img, tuple(mask_boxes)
    target = int(long_edge)
    w, h = img.size
    current_long = max(w, h)
    if current_long <= target:
        return img, tuple(mask_boxes)
    scale = target / float(current_long)
    nw = max(1, int(round(w * scale)))
    nh = max(1, int(round(h * scale)))
    resized = img.resize((nw, nh), Image.Resampling.LANCZOS)
    scaled_masks = tuple(
        (
            int(round(ml * scale)),
            int(round(mt * scale)),
            int(round(mr * scale)),
            int(round(mb * scale)),
        )
        for ml, mt, mr, mb in mask_boxes
    )
    return resized, scaled_masks


def encode_image(img: Image.Image, fmt: FormatSpec, color_mode: str) -> tuple[bytes, float]:
    if color_mode == "gray":
        working = ImageOps.grayscale(img)
    elif color_mode == "color":
        working = img.convert("RGB")
    else:
        raise ValueError(f"Unknown color mode: {color_mode!r}")

    buf = io.BytesIO()
    t0 = time.perf_counter()
    if fmt.codec == "jpeg":
        working.save(buf, format="JPEG", quality=fmt.quality, optimize=True)
    elif fmt.codec == "webp":
        working.save(buf, format="WEBP", quality=fmt.quality, method=4)
    elif fmt.codec == "png":
        working.save(buf, format="PNG", optimize=True)
    elif fmt.codec == "png8":
        quantized = working.convert("P", palette=Image.Palette.ADAPTIVE, colors=64)
        quantized.save(buf, format="PNG", optimize=True)
    else:
        raise ValueError(f"Unsupported codec: {fmt.codec}")
    encode_ms = (time.perf_counter() - t0) * 1000.0
    return buf.getvalue(), encode_ms


def compute_psnr_db(ref_rgb: Image.Image, candidate: Image.Image) -> float:
    """Computes PSNR (dB) between reference RGB image and decoded candidate."""
    cand_rgb = candidate.convert("RGB")
    if cand_rgb.size != ref_rgb.size:
        cand_rgb = cand_rgb.resize(ref_rgb.size, Image.Resampling.BILINEAR)
    diff = ImageChops.difference(ref_rgb, cand_rgb)
    rms = ImageStat.Stat(diff).rms
    if not rms:
        return 99.0
    mse = sum(v * v for v in rms) / float(len(rms))
    if mse <= 0.0:
        return 99.0
    return 10.0 * math.log10((255.0 * 255.0) / mse)


def check_masks_intact(
    decoded: Image.Image,
    mask_boxes: Sequence[tuple[int, int, int, int]],
    tolerance: int = DEFAULT_MASK_TOLERANCE,
) -> bool:
    """Verifies interior of every solid-black mask box stayed dark (no lossy bleed-through)."""
    if not mask_boxes:
        return True
    gray = ImageOps.grayscale(decoded)
    w, h = gray.size
    for ml, mt, mr, mb in mask_boxes:
        # Inset by 2px so resampling right on the boundary edge does not false-fail.
        inset = 2 if (mr - ml) > 6 and (mb - mt) > 6 else 0
        l = max(0, min(w - 1, ml + inset))
        t = max(0, min(h - 1, mt + inset))
        r = max(l + 1, min(w, mr - inset))
        b = max(t + 1, min(h, mb - inset))
        region = gray.crop((l, t, r, b))
        _, max_luma = region.getextrema()
        if max_luma > tolerance:
            return False
    return True


def run_ocr_tokens(img: Image.Image) -> set[str] | None:
    tesseract = shutil.which("tesseract")
    if not tesseract:
        return None
    buf = io.BytesIO()
    img.convert("RGB").save(buf, format="PNG")
    proc = subprocess.run(
        [tesseract, "stdin", "stdout", "--psm", "6"],
        input=buf.getvalue(),
        stdout=subprocess.PIPE,
        stderr=subprocess.DEVNULL,
        check=False,
    )
    if proc.returncode != 0:
        return None
    words = proc.stdout.decode("utf-8", errors="ignore").lower().split()
    return {w.strip(".,:;!?()[]{}") for w in words if len(w.strip(".,:;!?()[]{}")) >= 2}


def compute_ocr_recall(ref_tokens: set[str] | None, cand_tokens: set[str] | None) -> float | None:
    if ref_tokens is None or cand_tokens is None:
        return None
    if not ref_tokens:
        return 1.0
    return len(ref_tokens & cand_tokens) / float(len(ref_tokens))


def percentile(values: Sequence[float], p: float) -> float:
    if not values:
        return 0.0
    ordered = sorted(values)
    idx = min(len(ordered) - 1, max(0, int(math.ceil(p * len(ordered))) - 1))
    return float(ordered[idx])


def run_sweep(
    frames: Sequence[FrameItem],
    formats: Sequence[FormatSpec],
    long_edges: Sequence[str],
    color_modes: Sequence[str],
    variants: Sequence[str],
    max_image_bytes: int = DEFAULT_MAX_IMAGE_BYTES,
    mask_tolerance: int = DEFAULT_MASK_TOLERANCE,
    enable_ocr: bool = False,
) -> list[CellSummary]:
    if not frames:
        raise ValueError("No frames supplied for sweep")

    loaded = [(item, Image.open(item.path).convert("RGB")) for item in frames]
    ocr_enabled = enable_ocr and shutil.which("tesseract") is not None

    ref_ocr_cache: dict[tuple[str, str], set[str] | None] = {}
    if ocr_enabled:
        for variant in variants:
            for item, raw_img in loaded:
                var_img, _ = apply_variant(raw_img, item, variant)
                ref_ocr_cache[(item.name, variant)] = run_ocr_tokens(var_img)

    summaries: list[CellSummary] = []
    for variant in variants:
        for long_edge in long_edges:
            for color_mode in color_modes:
                for fmt in formats:
                    sizes: list[int] = []
                    enc_times: list[float] = []
                    psnrs: list[float] = []
                    masks_ok = 0
                    within_budget = 0
                    ocr_recalls: list[float] = []
                    sample_dim = ""

                    for item, raw_img in loaded:
                        var_img, var_masks = apply_variant(raw_img, item, variant)
                        resized, scaled_masks = resize_long_edge(var_img, long_edge, var_masks)
                        if not sample_dim:
                            sample_dim = f"{resized.width}x{resized.height}"
                        blob, enc_ms = encode_image(resized, fmt, color_mode)
                        decoded = Image.open(io.BytesIO(blob))
                        decoded.load()

                        sizes.append(len(blob))
                        enc_times.append(enc_ms)
                        if len(blob) <= max_image_bytes:
                            within_budget += 1
                        psnrs.append(compute_psnr_db(resized, decoded))
                        if check_masks_intact(decoded, scaled_masks, tolerance=mask_tolerance):
                            masks_ok += 1

                        if ocr_enabled:
                            rec = compute_ocr_recall(
                                ref_ocr_cache.get((item.name, variant)),
                                run_ocr_tokens(decoded),
                            )
                            if rec is not None:
                                ocr_recalls.append(rec)

                    count = len(loaded)
                    summaries.append(
                        CellSummary(
                            fmt=fmt.name,
                            long_edge=long_edge,
                            color_mode=color_mode,
                            variant=variant,
                            frames=count,
                            mean_bytes=statistics.fmean(sizes),
                            p95_bytes=percentile(sizes, 0.95),
                            max_bytes=max(sizes),
                            within_budget_rate=within_budget / float(count),
                            mean_encode_ms=statistics.fmean(enc_times),
                            mean_psnr_db=statistics.fmean(psnrs),
                            mask_intact_rate=masks_ok / float(count),
                            ocr_recall=statistics.fmean(ocr_recalls) if ocr_recalls else None,
                            sample_dimensions=sample_dim,
                        )
                    )
    return summaries


def pick_recommended(
    summaries: Sequence[CellSummary],
    min_psnr_db: float = 30.0,
    min_ocr_recall: float = 0.98,
) -> CellSummary | None:
    """Picks the cheapest setting meeting byte budget, mask integrity, and fidelity targets."""
    eligible = [
        c
        for c in summaries
        if c.within_budget_rate >= 1.0
        and c.mask_intact_rate >= 1.0
        and c.mean_psnr_db >= min_psnr_db
        and (c.ocr_recall is None or c.ocr_recall >= min_ocr_recall)
    ]
    if not eligible:
        return None
    return min(eligible, key=lambda c: (c.mean_bytes, c.mean_encode_ms))


def render_markdown(
    summaries: Sequence[CellSummary],
    recommended: CellSummary | None,
    max_image_bytes: int,
) -> str:
    lines = [
        "# M3-IMG-01 Screenshot Compression Sweep (No-Model Half)",
        "",
        f"- Cells evaluated: `{len(summaries)}`",
        f"- Per-image budget cap: `{max_image_bytes}` bytes",
    ]
    if recommended is not None:
        lines.append(
            f"- **Recommended cheapest passing setting:** `{recommended.fmt}` / "
            f"`long_edge={recommended.long_edge}` / `{recommended.color_mode}` / "
            f"`{recommended.variant}` (mean `{recommended.mean_bytes:.0f}` B, "
            f"PSNR `{recommended.mean_psnr_db:.1f}` dB, "
            f"encode `{recommended.mean_encode_ms:.1f}` ms, masks intact `100%`)"
        )
    else:
        lines.append("- **Recommended setting:** none met all budget/fidelity gates")

    lines.extend(
        [
            "",
            "| Format | Long Edge | Color | Variant | Dims | Mean B | P95 B | Encode ms | PSNR dB | Masks OK | Budget OK |",
            "|---|---|---|---|---|---:|---:|---:|---:|---:|---:|",
        ]
    )
    for c in sorted(summaries, key=lambda item: item.mean_bytes):
        lines.append(
            f"| {c.fmt} | {c.long_edge} | {c.color_mode} | {c.variant} | {c.sample_dimensions} | "
            f"{c.mean_bytes:.0f} | {c.p95_bytes:.0f} | {c.mean_encode_ms:.1f} | "
            f"{c.mean_psnr_db:.1f} | {c.mask_intact_rate*100:.0f}% | {c.within_budget_rate*100:.0f}% |"
        )
    return "\n".join(lines) + "\n"


def parse_args(argv: Sequence[str] | None = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="M3-IMG-01 desktop screenshot compression sweep")
    parser.add_argument(
        "--input-dir",
        type=Path,
        default=Path.home() / "vos-task-data",
        help="Directory of stored frames (default: ~/vos-task-data)",
    )
    parser.add_argument(
        "--synthetic",
        action="store_true",
        help="Generate synthetic stratified UI frames in a temporary directory",
    )
    parser.add_argument("--limit", type=int, default=None, help="Optional max frame count")
    parser.add_argument(
        "--formats",
        default=",".join(DEFAULT_FORMATS),
        help="Comma-separated format specs (e.g. jpeg:60,webp:70,png,png8)",
    )
    parser.add_argument(
        "--long-edges",
        default=",".join(DEFAULT_LONG_EDGES),
        help="Comma-separated long edges (e.g. 720,1000,native)",
    )
    parser.add_argument(
        "--color-modes",
        default=",".join(DEFAULT_COLOR_MODES),
        help="Comma-separated color modes (color,gray)",
    )
    parser.add_argument(
        "--variants",
        default=",".join(DEFAULT_VARIANTS),
        help="Comma-separated variants (full,crop,marks)",
    )
    parser.add_argument(
        "--max-image-bytes",
        type=int,
        default=DEFAULT_MAX_IMAGE_BYTES,
        help="Per-image upload byte budget cap (default: 120000)",
    )
    parser.add_argument(
        "--mask-tolerance",
        type=int,
        default=DEFAULT_MASK_TOLERANCE,
        help="Max allowed luminance inside black FLAG_SECURE mask boxes",
    )
    parser.add_argument("--ocr", action="store_true", help="Compute OCR recall if tesseract is available")
    parser.add_argument("--json-out", type=Path, default=None, help="Write JSON sweep report here")
    parser.add_argument("--md-out", type=Path, default=None, help="Write Markdown table report here")
    return parser.parse_args(argv)


def main(argv: Sequence[str] | None = None) -> int:
    args = parse_args(argv)
    formats = [FormatSpec.parse(s) for s in args.formats.split(",") if s.strip()]
    long_edges = [s.strip() for s in args.long_edges.split(",") if s.strip()]
    color_modes = [s.strip() for s in args.color_modes.split(",") if s.strip()]
    variants = [s.strip() for s in args.variants.split(",") if s.strip()]

    tmp_ctx = tempfile.TemporaryDirectory(prefix="vos-img-sweep-") if args.synthetic else None
    try:
        if tmp_ctx is not None:
            frames = generate_synthetic_frames(Path(tmp_ctx.name))
        else:
            frames = discover_frames(args.input_dir.expanduser(), limit=args.limit)
        if not frames:
            print(
                f"No frames found in {args.input_dir}; pass --synthetic for offline verification.",
                file=sys.stderr,
            )
            return 2

        summaries = run_sweep(
            frames=frames,
            formats=formats,
            long_edges=long_edges,
            color_modes=color_modes,
            variants=variants,
            max_image_bytes=args.max_image_bytes,
            mask_tolerance=args.mask_tolerance,
            enable_ocr=args.ocr,
        )
        recommended = pick_recommended(summaries)
        report = {
            "frames": len(frames),
            "max_image_bytes": args.max_image_bytes,
            "ocr_available": bool(args.ocr and shutil.which("tesseract")),
            "recommended": recommended.to_dict() if recommended else None,
            "cells": [c.to_dict() for c in summaries],
        }
        md = render_markdown(summaries, recommended, args.max_image_bytes)

        if args.json_out is not None:
            args.json_out.parent.mkdir(parents=True, exist_ok=True)
            args.json_out.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
        if args.md_out is not None:
            args.md_out.parent.mkdir(parents=True, exist_ok=True)
            args.md_out.write_text(md, encoding="utf-8")

        print(md)
        return 0
    finally:
        if tmp_ctx is not None:
            tmp_ctx.cleanup()


if __name__ == "__main__":
    raise SystemExit(main())

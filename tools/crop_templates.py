#!/usr/bin/env python3
"""
Automated template cropper & APK profile (.zip) builder for ms-library-farmer.

Reads test_fixtures/crop_plan.json mapping each TemplateId to:
    {
      "START_QUEST_BTN": {
        "source_image": "04_confirm_deck.png",
        "x": 270, "y": 1410, "w": 540, "h": 150
      },
      ...
    }
(Also accepts an envelope JSON with top-level "templates", optional "profileName",
"settings", and "tapPoints".)

Outputs:
  1. Cropped PNGs in test_fixtures/templates/<TEMPLATE_ID>.png
  2. Normalized ROI JSON in test_fixtures/templates/metadata.json
     (exact schema used by TemplateRepository & VisionEngine)
  3. Importable APK profile archive at debug_out/auto_calibrated_profile.zip
     (exact schema used by ProfileArchiveManager.importFromZip)

Works with Python 3 standard library only (uses Pillow if installed).
"""

from __future__ import annotations

import argparse
import json
import struct
import sys
import time
import zipfile
import zlib
from pathlib import Path
from typing import Any, Dict, List, Optional, Sequence, Tuple

try:
    from PIL import Image as _PilImage  # type: ignore
except ImportError:
    _PilImage = None


REPO_ROOT = Path(__file__).resolve().parent.parent
DEFAULT_PLAN_PATH = REPO_ROOT / "test_fixtures" / "crop_plan.json"
DEFAULT_TEMPLATES_DIR = REPO_ROOT / "test_fixtures" / "templates"
DEFAULT_OUTPUT_ZIP = REPO_ROOT / "debug_out" / "auto_calibrated_profile.zip"
DEFAULT_ASSETS_TEMPLATES_DIR = REPO_ROOT / "app" / "src" / "main" / "assets" / "default_templates"

# Exact TemplateId enum entries from TemplateModels.kt
REQUIRED_CORE_TEMPLATES = (
    "LIBRARY_HEADER",
    "SOLO_PLAY_BTN",
    "HELPER_SCREEN_HEADER",
    "START_QUEST_BTN",
    "TURN_INDICATOR",
    "RESULT_OK_BTN",
)

VALID_TEMPLATE_IDS = set(REQUIRED_CORE_TEMPLATES) | {
    "GIVE_UP_BTN",
    # Efficiency Boosters
    "CLEARED_STAMP",
    "SELF_HELPER_TAB",
    "SS_READY_BADGE",
    "STAR5_RESTRICTION_BADGE",
    "BATTLE_MENU_BTN",
    "RETIRE_QUEST_BTN",
    # Safety Guardrails
    "LOW_STAMINA_POPUP",
    "USE_STAMINA_MIN_BTN",
    "BOX_FULL_POPUP",
    "INSUFFICIENT_POINTS_POPUP",
    "FRIEND_REQUEST_CANCEL_BTN",
    "NETWORK_ERROR_RETRY_BTN",
    # Auxiliary
    "CONFIRM_YES_BTN",
    "BACK_TO_LIST_BTN",
    "DATE_CHANGE_POPUP",
    "NO_QUESTS_LEFT",
    "CONTINUE_POPUP",
    "CLEAR_BANNER",
    "DIFFICULTY_BTN",
    "DIFFICULTY_DETAIL_BTN",
    "MODAL_OK_BTN",
    "HOME_ADVENTURE_BTN",
    "ADVENTURE_LIBRARY_BTN",
    "USE_GOLDEN_BELL_BTN",
    "GOLDEN_BELL_ZERO_PT_OPTION",
    "CLEAR_SUMMARY_OK_LEFT",
    "BATTLE_LABEL_ANCHOR",
    "EXTRA_CHANCE_GIVE_UP_BTN",
    "EXTRA_CHANCE_FINAL_CONFIRM_BTN",
}

# Exact TapPointId defaults from TemplateModels.kt
DEFAULT_TAP_POINTS: Dict[str, Dict[str, float]] = {
    "QUEST_ROW_1": {"x": 0.13, "y": 0.52},
    "QUEST_ROW_2": {"x": 0.50, "y": 0.50},
    "QUEST_ROW_3": {"x": 0.50, "y": 0.66},
    "DIFFICULTY_TOP_SLOT": {"x": 0.42, "y": 0.47},
    "DIFFICULTY_BOTTOM_SLOT": {"x": 0.42, "y": 0.68},
    "HELPER_FIRST_SLOT": {"x": 0.40, "y": 0.51},
}

# Exact AppSettings defaults from AppSettings.kt / ProfileArchiveManager.kt
DEFAULT_SETTINGS: Dict[str, Any] = {
    "libraryViewMode": "GRID_5COL",
    "difficultyRoutingMode": "AUTO_SMART",
    "helperSelectionMode": "SELF_HELPER_FIRST",
    "combatAimingStrategy": "SMART_ALLY_AIM",
    "turn1OpeningAngleDeg": 55,
    "turn2OpeningAngleDeg": 125,
    "autoUseSS": True,
    "ssMinTurn": 5,
    "maxTurnsPerQuest": 30,
    "maxSecondsPerQuest": 360,
    "skipStar5Restricted": True,
    "staminaMode": "USE_STAMINA_MIN",
    "autoUseGoldenBell": True,
    "pauseOnBoxFull": True,
    "autoRetryNetwork": True,
    "dateResetGuard": True,
    "maxRuns": 0,
    "orbsPerClear": 1,
    "matchThreshold": 0.85,
    "tapDurationMs": 105,
    "dragDurationMs": 410,
}


# ---------------------------------------------------------------------------
# Pure-Python PNG decode / crop / encode (fallback when Pillow is absent)
# ---------------------------------------------------------------------------

PNG_SIGNATURE = b"\x89PNG\r\n\x1a\n"


def _png_chunk(chunk_type: bytes, data: bytes) -> bytes:
    crc = zlib.crc32(chunk_type)
    crc = zlib.crc32(data, crc) & 0xFFFFFFFF
    return struct.pack(">I", len(data)) + chunk_type + data + struct.pack(">I", crc)


def _paeth_predictor(a: int, b: int, c: int) -> int:
    p = a + b - c
    pa = abs(p - a)
    pb = abs(p - b)
    pc = abs(p - c)
    if pa <= pb and pa <= pc:
        return a
    if pb <= pc:
        return b
    return c


def load_png_rgba(path: Path) -> Tuple[int, int, bytes]:
    """Load a PNG file into (width, height, rgba_bytes)."""
    if _PilImage is not None:
        with _PilImage.open(path) as img:
            rgba_img = img.convert("RGBA")
            return rgba_img.width, rgba_img.height, rgba_img.tobytes()

    data = path.read_bytes()
    if not data.startswith(PNG_SIGNATURE):
        raise ValueError(f"{path} is not a valid PNG file")

    pos = 8
    width = height = bit_depth = color_type = interlace = 0
    idat_parts: List[bytes] = []

    while pos + 8 <= len(data):
        length, ctype = struct.unpack(">I4s", data[pos : pos + 8])
        pos += 8
        cdata = data[pos : pos + length]
        pos += length + 4
        if ctype == b"IHDR":
            width, height, bit_depth, color_type, _comp, _filt, interlace = struct.unpack(
                ">IIBBBBB", cdata
            )
        elif ctype == b"IDAT":
            idat_parts.append(cdata)
        elif ctype == b"IEND":
            break

    if bit_depth != 8 or interlace != 0 or color_type not in (0, 2, 4, 6):
        raise ValueError(
            f"Unsupported PNG format in {path} "
            f"(bit_depth={bit_depth}, color_type={color_type}, interlace={interlace})"
        )

    bpp_map = {0: 1, 2: 3, 4: 2, 6: 4}
    bpp = bpp_map[color_type]
    stride = width * bpp
    decompressed = zlib.decompress(b"".join(idat_parts))

    recon = bytearray(height * stride)
    src_pos = 0
    for y in range(height):
        filt = decompressed[src_pos]
        src_pos += 1
        row_start = y * stride
        prev_start = (y - 1) * stride
        for x in range(stride):
            raw_b = decompressed[src_pos + x]
            a = recon[row_start + x - bpp] if x >= bpp else 0
            b = recon[prev_start + x] if y > 0 else 0
            c = recon[prev_start + x - bpp] if (x >= bpp and y > 0) else 0
            if filt == 0:
                val = raw_b
            elif filt == 1:
                val = (raw_b + a) & 0xFF
            elif filt == 2:
                val = (raw_b + b) & 0xFF
            elif filt == 3:
                val = (raw_b + ((a + b) >> 1)) & 0xFF
            elif filt == 4:
                val = (raw_b + _paeth_predictor(a, b, c)) & 0xFF
            else:
                raise ValueError(f"Unknown PNG filter type {filt} in {path}")
            recon[row_start + x] = val
        src_pos += stride

    if color_type == 6:
        return width, height, bytes(recon)

    rgba = bytearray(width * height * 4)
    dst = 0
    if color_type == 2:
        for i in range(0, len(recon), 3):
            rgba[dst] = recon[i]
            rgba[dst + 1] = recon[i + 1]
            rgba[dst + 2] = recon[i + 2]
            rgba[dst + 3] = 255
            dst += 4
    elif color_type == 0:
        for v in recon:
            rgba[dst] = v
            rgba[dst + 1] = v
            rgba[dst + 2] = v
            rgba[dst + 3] = 255
            dst += 4
    elif color_type == 4:
        for i in range(0, len(recon), 2):
            v = recon[i]
            rgba[dst] = v
            rgba[dst + 1] = v
            rgba[dst + 2] = v
            rgba[dst + 3] = recon[i + 1]
            dst += 4
    return width, height, bytes(rgba)


def crop_rgba(
    width: int, height: int, rgba: bytes, x: int, y: int, w: int, h: int
) -> bytes:
    """Crop a sub-rectangle [x:x+w, y:y+h] from raw RGBA8888 bytes."""
    if w <= 0 or h <= 0:
        raise ValueError(f"Crop width/height must be positive, got w={w}, h={h}")
    if x < 0 or y < 0 or x + w > width or y + h > height:
        raise ValueError(
            f"Crop box ({x}, {y}, {w}, {h}) out of bounds for {width}x{height} image"
        )
    src_stride = width * 4
    row_bytes = w * 4
    out = bytearray(h * row_bytes)
    mv = memoryview(rgba)
    for row in range(h):
        src_start = (y + row) * src_stride + x * 4
        dst_start = row * row_bytes
        out[dst_start : dst_start + row_bytes] = mv[src_start : src_start + row_bytes]
    return bytes(out)


def encode_rgba_to_png(width: int, height: int, rgba: bytes) -> bytes:
    """Encode raw RGBA8888 bytes to a standard PNG byte stream."""
    if _PilImage is not None:
        import io

        img = _PilImage.frombytes("RGBA", (width, height), rgba)
        buf = io.BytesIO()
        img.save(buf, format="PNG")
        return buf.getvalue()

    stride = width * 4
    raw_rows = bytearray()
    mv = memoryview(rgba)
    for y in range(height):
        raw_rows.append(0)
        start = y * stride
        raw_rows.extend(mv[start : start + stride])

    ihdr = struct.pack(">IIBBBBB", width, height, 8, 6, 0, 0, 0)
    idat = zlib.compress(bytes(raw_rows), level=6)
    return (
        PNG_SIGNATURE
        + _png_chunk(b"IHDR", ihdr)
        + _png_chunk(b"IDAT", idat)
        + _png_chunk(b"IEND", b"")
    )


# ---------------------------------------------------------------------------
# Crop plan parsing & profile packaging
# ---------------------------------------------------------------------------


def resolve_source_image(source_ref: str, plan_path: Path) -> Path:
    ref = Path(source_ref)
    candidates = [
        ref if ref.is_absolute() else (REPO_ROOT / ref),
        plan_path.parent / ref,
        plan_path.parent / "raw" / ref,
    ]
    for cand in candidates:
        if cand.is_file():
            return cand.resolve()
    raise FileNotFoundError(
        f"Source image '{source_ref}' not found (checked: {', '.join(str(c) for c in candidates)})"
    )


def parse_crop_plan(raw_data: Dict[str, Any]) -> Tuple[str, Dict[str, Any], Dict[str, Dict[str, float]], Dict[str, Dict[str, Any]]]:
    """
    Supports both:
      1) Flat mapping: { "START_QUEST_BTN": { "source_image": ..., "x": ..., "y": ..., "w": ..., "h": ... } }
      2) Structured envelope: { "profileName": "...", "settings": {...}, "tapPoints": {...}, "templates": {...} }
    """
    if "templates" in raw_data and isinstance(raw_data["templates"], dict):
        profile_name = str(raw_data.get("profileName", "AutoCalibratedProfile"))
        settings = dict(DEFAULT_SETTINGS)
        if isinstance(raw_data.get("settings"), dict):
            settings.update(raw_data["settings"])
        tap_points = {k: dict(v) for k, v in DEFAULT_TAP_POINTS.items()}
        if isinstance(raw_data.get("tapPoints"), dict):
            for k, v in raw_data["tapPoints"].items():
                if k in tap_points and isinstance(v, dict) and "x" in v and "y" in v:
                    tap_points[k] = {
                        "x": max(0.0, min(1.0, float(v["x"]))),
                        "y": max(0.0, min(1.0, float(v["y"]))),
                    }
        templates_spec = raw_data["templates"]
    else:
        profile_name = "AutoCalibratedProfile"
        settings = dict(DEFAULT_SETTINGS)
        tap_points = {k: dict(v) for k, v in DEFAULT_TAP_POINTS.items()}
        templates_spec = raw_data

    return profile_name, settings, tap_points, templates_spec


def run_crop_and_package(
    plan_path: Path,
    templates_dir: Path,
    output_zip: Path,
    profile_name_override: Optional[str] = None,
    allow_unknown: bool = False,
    assets_templates_dir: Optional[Path] = DEFAULT_ASSETS_TEMPLATES_DIR,
) -> int:
    if not plan_path.is_file():
        raise FileNotFoundError(f"Crop plan not found: {plan_path}")

    raw_data = json.loads(plan_path.read_text(encoding="utf-8"))
    if not isinstance(raw_data, dict):
        raise ValueError(f"Crop plan root must be a JSON object: {plan_path}")

    profile_name, settings, tap_points, templates_spec = parse_crop_plan(raw_data)
    if profile_name_override:
        profile_name = profile_name_override

    if not templates_spec:
        raise ValueError("Crop plan contains no template entries.")

    templates_dir.mkdir(parents=True, exist_ok=True)
    output_zip.parent.mkdir(parents=True, exist_ok=True)

    image_cache: Dict[Path, Tuple[int, int, bytes]] = {}
    metadata_map: Dict[str, Dict[str, Any]] = {}
    cropped_pngs: Dict[str, bytes] = {}
    now_ms = int(time.time() * 1000)

    for template_id, spec in templates_spec.items():
        if not allow_unknown and template_id not in VALID_TEMPLATE_IDS:
            raise ValueError(
                f"Unknown TemplateId '{template_id}'. Valid IDs: {', '.join(sorted(VALID_TEMPLATE_IDS))}"
            )
        if not isinstance(spec, dict):
            raise ValueError(f"Entry for '{template_id}' must be a JSON object.")

        for field in ("source_image", "x", "y", "w", "h"):
            if field not in spec:
                raise ValueError(f"Entry for '{template_id}' is missing required field '{field}'.")

        src_path = resolve_source_image(str(spec["source_image"]), plan_path)
        if src_path not in image_cache:
            image_cache[src_path] = load_png_rgba(src_path)
        src_w, src_h, src_rgba = image_cache[src_path]

        x = int(round(float(spec["x"])))
        y = int(round(float(spec["y"])))
        w = int(round(float(spec["w"])))
        h = int(round(float(spec["h"])))

        crop_bytes = crop_rgba(src_w, src_h, src_rgba, x, y, w, h)
        png_bytes = encode_rgba_to_png(w, h, crop_bytes)

        out_png = templates_dir / f"{template_id}.png"
        out_png.write_bytes(png_bytes)
        cropped_pngs[template_id] = png_bytes

        left = max(0.0, min(1.0, x / float(src_w)))
        top = max(0.0, min(1.0, y / float(src_h)))
        right = max(0.0, min(1.0, (x + w) / float(src_w)))
        bottom = max(0.0, min(1.0, (y + h) / float(src_h)))
        if not (right > left and bottom > top):
            raise ValueError(f"Invalid normalized ROI for '{template_id}': ({left}, {top}, {right}, {bottom})")

        metadata_map[template_id] = {
            "left": round(left, 6),
            "top": round(top, 6),
            "right": round(right, 6),
            "bottom": round(bottom, 6),
            "sourceWidth": src_w,
            "sourceHeight": src_h,
            "updatedAtMs": now_ms,
        }
        print(
            f"[crop_templates] {template_id:26s} <- {src_path.name} "
            f"px=({x},{y},{w}x{h}) roi=({left:.4f},{top:.4f},{right:.4f},{bottom:.4f})",
            flush=True,
        )

    # 1. Write TemplateRepository-compatible metadata.json
    metadata_path = templates_dir / "metadata.json"
    metadata_path.write_text(
        json.dumps(metadata_map, indent=2, ensure_ascii=False) + "\n",
        encoding="utf-8",
    )

    # 2. Build ProfileArchiveManager-compatible profile.json & .zip archive
    profile_payload = {
        "schemaVersion": 2,
        "profileName": profile_name,
        "settings": settings,
        "tapPoints": tap_points,
        "templates": metadata_map,
    }
    profile_json_bytes = (
        json.dumps(profile_payload, indent=2, ensure_ascii=False) + "\n"
    ).encode("utf-8")

    with zipfile.ZipFile(output_zip, mode="w", compression=zipfile.ZIP_DEFLATED) as zf:
        zf.writestr("profile.json", profile_json_bytes)
        for template_id, png_bytes in cropped_pngs.items():
            zf.writestr(f"templates/{template_id}.png", png_bytes)

    # 3. Sync all cropped PNGs into APK bundled default_templates/ assets
    if assets_templates_dir is not None:
        assets_templates_dir.mkdir(parents=True, exist_ok=True)
        for template_id, png_bytes in cropped_pngs.items():
            (assets_templates_dir / f"{template_id}.png").write_bytes(png_bytes)

    missing_core = [tid for tid in REQUIRED_CORE_TEMPLATES if tid not in metadata_map]
    print(f"\n[crop_templates] Cropped {len(metadata_map)} template(s) -> {templates_dir}", flush=True)
    print(f"[crop_templates] Wrote ROI metadata -> {metadata_path}", flush=True)
    print(f"[crop_templates] Packaged APK profile -> {output_zip}", flush=True)
    if assets_templates_dir is not None:
        print(
            f"[crop_templates] Synced {len(cropped_pngs)} template(s) -> {assets_templates_dir}",
            flush=True,
        )
    if missing_core:
        print(
            f"[crop_templates] Note: missing required core template(s): {', '.join(missing_core)}",
            flush=True,
        )
    else:
        print("[crop_templates] All 6 required core templates are present!", flush=True)
    return 0


def build_arg_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="Crop UI templates from test_fixtures/crop_plan.json and build APK profile .zip."
    )
    parser.add_argument(
        "--plan",
        type=Path,
        default=DEFAULT_PLAN_PATH,
        help=f"Path to crop_plan.json (default: {DEFAULT_PLAN_PATH}).",
    )
    parser.add_argument(
        "--templates-dir",
        type=Path,
        default=DEFAULT_TEMPLATES_DIR,
        help=f"Output directory for cropped PNGs & metadata.json (default: {DEFAULT_TEMPLATES_DIR}).",
    )
    parser.add_argument(
        "--output-zip",
        type=Path,
        default=DEFAULT_OUTPUT_ZIP,
        help=f"Output APK profile .zip path (default: {DEFAULT_OUTPUT_ZIP}).",
    )
    parser.add_argument(
        "--profile-name",
        type=str,
        help="Override profileName stored in profile.json.",
    )
    parser.add_argument(
        "--allow-unknown",
        action="store_true",
        help="Allow template IDs not listed in TemplateModels.kt.",
    )
    parser.add_argument(
        "--assets-dir",
        type=Path,
        default=DEFAULT_ASSETS_TEMPLATES_DIR,
        help=f"APK bundled default_templates directory to sync (default: {DEFAULT_ASSETS_TEMPLATES_DIR}).",
    )
    parser.add_argument(
        "--no-sync-assets",
        action="store_true",
        help="Skip syncing cropped PNGs into app/src/main/assets/default_templates/.",
    )
    return parser


def main(argv: Optional[Sequence[str]] = None) -> int:
    parser = build_arg_parser()
    args = parser.parse_args(argv)
    return run_crop_and_package(
        plan_path=args.plan,
        templates_dir=args.templates_dir,
        output_zip=args.output_zip,
        profile_name_override=args.profile_name,
        allow_unknown=args.allow_unknown,
        assets_templates_dir=None if args.no_sync_assets else args.assets_dir,
    )


if __name__ == "__main__":
    sys.exit(main())

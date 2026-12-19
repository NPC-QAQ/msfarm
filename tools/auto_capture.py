#!/usr/bin/env python3
"""
Autonomous ADB screen watcher and step-by-step capture helper for ms-library-farmer.

Works with Python 3 standard library only (uses Pillow if installed, otherwise pure-Python
raw `adb exec-out screencap` RGBA + zlib/struct PNG encoder/decoder).

Modes:
  Option A (Auto-Watch):
      python tools/auto_capture.py --watch --duration 120
      Polls the screen every 0.4s and saves settled, deduplicated PNGs to
      test_fixtures/raw/cap_001.png, cap_002.png, ...
      Stops on timeout, Ctrl+C, or when test_fixtures/.stop appears.

  Option B (Agent-Driven Autopilot):
      python tools/auto_capture.py --snap debug_out/live_latest.png
      python tools/auto_capture.py --step-tap 540 1200 --snap debug_out/live_latest.png
      python tools/auto_capture.py --step-swipe 540 1400 540 900 400 --snap after_shot
"""

from __future__ import annotations

import argparse
import os
import re
import shutil
import struct
import subprocess
import sys
import time
import zlib
from pathlib import Path
from typing import List, Optional, Sequence, Tuple

try:
    from PIL import Image as _PilImage  # type: ignore
except ImportError:
    _PilImage = None


REPO_ROOT = Path(__file__).resolve().parent.parent
DEFAULT_RAW_DIR = REPO_ROOT / "test_fixtures" / "raw"
DEFAULT_STOP_FILE = REPO_ROOT / "test_fixtures" / ".stop"
DEFAULT_DEBUG_DIR = REPO_ROOT / "debug_out"


# ---------------------------------------------------------------------------
# Pure-Python PNG / RGBA helpers (no external dependencies required)
# ---------------------------------------------------------------------------

PNG_SIGNATURE = b"\x89PNG\r\n\x1a\n"


def _png_chunk(chunk_type: bytes, data: bytes) -> bytes:
    crc = zlib.crc32(chunk_type)
    crc = zlib.crc32(data, crc) & 0xFFFFFFFF
    return struct.pack(">I", len(data)) + chunk_type + data + struct.pack(">I", crc)


def encode_rgba_to_png(width: int, height: int, rgba: bytes) -> bytes:
    """Encode raw RGBA8888 bytes to a standard PNG byte stream."""
    if _PilImage is not None:
        import io

        img = _PilImage.frombytes("RGBA", (width, height), rgba)
        buf = io.BytesIO()
        img.save(buf, format="PNG")
        return buf.getvalue()

    stride = width * 4
    if len(rgba) < stride * height:
        raise ValueError(
            f"RGBA buffer too small: got {len(rgba)}, expected at least {stride * height}"
        )

    raw_rows = bytearray()
    mv = memoryview(rgba)
    for y in range(height):
        raw_rows.append(0)  # PNG filter type 0 (None)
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


def decode_png_to_rgba(png_bytes: bytes) -> Tuple[int, int, bytes]:
    """Decode an 8-bit non-interlaced RGB or RGBA PNG into (width, height, rgba_bytes)."""
    if _PilImage is not None:
        import io

        img = _PilImage.open(io.BytesIO(png_bytes)).convert("RGBA")
        return img.width, img.height, img.tobytes()

    if not png_bytes.startswith(PNG_SIGNATURE):
        raise ValueError("Invalid PNG signature")

    pos = 8
    width = height = bit_depth = color_type = interlace = 0
    idat_parts: List[bytes] = []

    while pos + 8 <= len(png_bytes):
        length, ctype = struct.unpack(">I4s", png_bytes[pos : pos + 8])
        pos += 8
        cdata = png_bytes[pos : pos + length]
        pos += length + 4  # skip CRC
        if ctype == b"IHDR":
            width, height, bit_depth, color_type, _comp, _filt, interlace = struct.unpack(
                ">IIBBBBB", cdata
            )
        elif ctype == b"IDAT":
            idat_parts.append(cdata)
        elif ctype == b"IEND":
            break

    if bit_depth != 8 or interlace != 0 or color_type not in (2, 6):
        raise ValueError(
            f"Unsupported PNG format (bit_depth={bit_depth}, color_type={color_type}, interlace={interlace})"
        )

    bpp = 4 if color_type == 6 else 3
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
                raise ValueError(f"Unknown PNG filter type: {filt}")
            recon[row_start + x] = val
        src_pos += stride

    if color_type == 6:
        return width, height, bytes(recon)

    # Expand RGB -> RGBA
    rgba = bytearray(width * height * 4)
    dst = 0
    for i in range(0, len(recon), 3):
        rgba[dst] = recon[i]
        rgba[dst + 1] = recon[i + 1]
        rgba[dst + 2] = recon[i + 2]
        rgba[dst + 3] = 255
        dst += 4
    return width, height, bytes(rgba)


def sample_rgba_grid(
    width: int, height: int, rgba: bytes, cols: int = 24, rows: int = 36
) -> List[float]:
    """
    Downsample an RGBA frame onto a uniform RGB grid normalized to [0.0, 1.0].
    Mirrors VisionEngine's FrameDiffDetector sampling strategy.
    """
    c_count = min(cols, max(1, width))
    r_count = min(rows, max(1, height))
    out: List[float] = []
    stride = width * 4
    inv255 = 1.0 / 255.0

    for r in range(r_count):
        y = min(height - 1, int((r + 0.5) * height / r_count))
        row_off = y * stride
        for c in range(c_count):
            x = min(width - 1, int((c + 0.5) * width / c_count))
            idx = row_off + x * 4
            out.append(rgba[idx] * inv255)
            out.append(rgba[idx + 1] * inv255)
            out.append(rgba[idx + 2] * inv255)
    return out


def compute_sample_diff(a: Sequence[float], b: Sequence[float]) -> float:
    """Mean absolute RGB difference in [0.0, 1.0]."""
    if len(a) != len(b) or not a:
        return 1.0
    total = 0.0
    for va, vb in zip(a, b):
        total += abs(va - vb)
    return total / len(a)


# ---------------------------------------------------------------------------
# ADB discovery and device communication
# ---------------------------------------------------------------------------


def find_adb_executable(explicit_path: Optional[str] = None) -> str:
    """Resolve the adb executable from CLI arg, PATH, env vars, or local.properties."""
    candidates: List[Path] = []
    if explicit_path:
        candidates.append(Path(explicit_path))

    on_path = shutil.which("adb")
    if on_path:
        candidates.append(Path(on_path))

    exe_name = "adb.exe" if os.name == "nt" else "adb"

    for env_key in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        val = os.environ.get(env_key)
        if val:
            candidates.append(Path(val) / "platform-tools" / exe_name)

    local_props = REPO_ROOT / "local.properties"
    if local_props.exists():
        for line in local_props.read_text(encoding="utf-8", errors="ignore").splitlines():
            line = line.strip()
            if line.startswith("sdk.dir="):
                raw_sdk = line.split("=", 1)[1].strip()
                # Unescape Java .properties escaping (e.g. C\:\\Users\\...)
                sdk_path = raw_sdk.replace("\\\\", "\\").replace("\\:", ":")
                candidates.append(Path(sdk_path) / "platform-tools" / exe_name)

    if os.name == "nt":
        local_app = os.environ.get("LOCALAPPDATA")
        if local_app:
            candidates.append(Path(local_app) / "Android" / "Sdk" / "platform-tools" / "adb.exe")

    for cand in candidates:
        if cand.is_file():
            return str(cand)

    raise FileNotFoundError(
        "Could not locate adb executable. Add Android platform-tools to PATH or pass --adb <path>."
    )


class AdbClient:
    def __init__(self, adb_path: str, serial: Optional[str] = None) -> None:
        self.adb_path = adb_path
        self.serial = serial or self._auto_select_device()

    def _base_cmd(self, with_serial: bool = True) -> List[str]:
        cmd = [self.adb_path]
        if with_serial and self.serial:
            cmd.extend(["-s", self.serial])
        return cmd

    def _auto_select_device(self) -> str:
        proc = subprocess.run(
            [self.adb_path, "devices"],
            capture_output=True,
            text=True,
            check=True,
        )
        devices: List[str] = []
        for line in proc.stdout.splitlines()[1:]:
            line = line.strip()
            if not line:
                continue
            parts = line.split()
            if len(parts) >= 2 and parts[1] == "device":
                devices.append(parts[0])

        if not devices:
            raise RuntimeError(
                "No online ADB devices detected. Start your emulator or connect a phone with USB debugging."
            )
        if len(devices) > 1:
            raise RuntimeError(
                f"Multiple ADB devices detected ({', '.join(devices)}). Please specify --serial <id>."
            )
        return devices[0]

    def shell(self, *args: str) -> str:
        proc = subprocess.run(
            self._base_cmd() + ["shell", *args],
            capture_output=True,
            text=True,
            check=True,
        )
        return proc.stdout.strip()

    def get_device_info(self) -> Tuple[str, str]:
        size_out = self.shell("wm", "size")
        density_out = self.shell("wm", "density")
        return size_out.replace("\n", " | "), density_out.replace("\n", " | ")

    def screencap_rgba(self) -> Tuple[int, int, bytes]:
        """
        Capture raw RGBA frame via `adb exec-out screencap` (fast, zero device-side PNG overhead).
        Falls back to `adb exec-out screencap -p` if raw format is unsupported.
        """
        proc = subprocess.run(
            self._base_cmd() + ["exec-out", "screencap"],
            capture_output=True,
            check=True,
        )
        data = proc.stdout
        if len(data) >= 16:
            w, h, fmt = struct.unpack_from("<III", data, 0)
            expected_pixels = w * h * 4
            if w > 0 and h > 0 and fmt == 1:
                if len(data) == 16 + expected_pixels:
                    return w, h, data[16:]
                if len(data) == 12 + expected_pixels:
                    return w, h, data[12:]

        # Fallback to PNG capture
        proc_png = subprocess.run(
            self._base_cmd() + ["exec-out", "screencap", "-p"],
            capture_output=True,
            check=True,
        )
        return decode_png_to_rgba(proc_png.stdout)

    def tap(self, x: int, y: int) -> None:
        subprocess.run(
            self._base_cmd() + ["shell", "input", "tap", str(x), str(y)],
            check=True,
        )

    def swipe(self, x1: int, y1: int, x2: int, y2: int, duration_ms: int) -> None:
        subprocess.run(
            self._base_cmd()
            + ["shell", "input", "swipe", str(x1), str(y1), str(x2), str(y2), str(duration_ms)],
            check=True,
        )


# ---------------------------------------------------------------------------
# Watch & Autopilot execution modes
# ---------------------------------------------------------------------------


def next_capture_index(out_dir: Path) -> int:
    max_idx = 0
    pattern = re.compile(r"^cap_(\d+)\.png$")
    if out_dir.exists():
        for item in out_dir.iterdir():
            m = pattern.match(item.name)
            if m:
                max_idx = max(max_idx, int(m.group(1)))
    return max_idx + 1


def resolve_snap_path(label: str) -> Path:
    p = Path(label)
    if p.is_absolute():
        out = p
    elif p.parent != Path(".") or label.lower().endswith(".png"):
        out = REPO_ROOT / p
        if out.suffix.lower() != ".png":
            out = out.with_suffix(".png")
    else:
        out = DEFAULT_DEBUG_DIR / f"{label}.png"
    out.parent.mkdir(parents=True, exist_ok=True)
    return out


def run_watch_mode(
    client: AdbClient,
    out_dir: Path,
    stop_file: Path,
    duration: float,
    interval: float,
    change_threshold: float,
    settle_threshold: float,
    clean: bool,
) -> int:
    out_dir.mkdir(parents=True, exist_ok=True)
    if clean:
        for old in out_dir.glob("cap_*.png"):
            old.unlink()

    if stop_file.exists():
        stop_file.unlink()
        print(f"[auto_capture] Removed stale stop file: {stop_file}", flush=True)

    next_idx = next_capture_index(out_dir)
    saved_count = 0
    last_poll_sample: Optional[List[float]] = None
    last_saved_sample: Optional[List[float]] = None

    start_ts = time.monotonic()
    deadline = start_ts + duration if duration > 0 else float("inf")

    print(
        f"[auto_capture] Watching {client.serial} every {interval:.2f}s "
        f"(duration={duration:.0f}s, change>{change_threshold:.3f}, settle<={settle_threshold:.3f})",
        flush=True,
    )
    print(f"[auto_capture] Output dir : {out_dir}", flush=True)
    print(f"[auto_capture] Stop early : Ctrl+C or create {stop_file}", flush=True)

    try:
        while time.monotonic() < deadline:
            if stop_file.exists():
                print(f"[auto_capture] Stop file detected ({stop_file}). Exiting.", flush=True)
                break

            loop_start = time.monotonic()
            try:
                w, h, rgba = client.screencap_rgba()
            except subprocess.CalledProcessError as exc:
                print(f"[auto_capture] WARN: screencap failed ({exc}); retrying...", flush=True)
                time.sleep(interval)
                continue

            curr_sample = sample_rgba_grid(w, h, rgba)

            if last_poll_sample is not None:
                poll_diff = compute_sample_diff(curr_sample, last_poll_sample)
                settled = poll_diff <= settle_threshold
                if settled:
                    saved_diff = (
                        1.0
                        if last_saved_sample is None
                        else compute_sample_diff(curr_sample, last_saved_sample)
                    )
                    if saved_diff >= change_threshold:
                        out_path = out_dir / f"cap_{next_idx:03d}.png"
                        out_path.write_bytes(encode_rgba_to_png(w, h, rgba))
                        elapsed = time.monotonic() - start_ts
                        print(
                            f"[auto_capture] Saved {out_path.name} "
                            f"({w}x{h}, t={elapsed:5.1f}s, diff_prev={poll_diff:.4f}, diff_saved={saved_diff:.4f})",
                            flush=True,
                        )
                        next_idx += 1
                        saved_count += 1
                        last_saved_sample = curr_sample

            last_poll_sample = curr_sample

            elapsed_loop = time.monotonic() - loop_start
            sleep_for = interval - elapsed_loop
            if sleep_for > 0:
                time.sleep(sleep_for)
    except KeyboardInterrupt:
        print("\n[auto_capture] Interrupted by Ctrl+C.", flush=True)

    print(f"[auto_capture] Done. Saved {saved_count} settled frame(s) to {out_dir}", flush=True)
    return 0


def run_step_mode(
    client: AdbClient,
    step_tap: Optional[Tuple[int, int]],
    step_swipe: Optional[Tuple[int, int, int, int, int]],
    snap_label: Optional[str],
    wait_seconds: float,
) -> int:
    did_input = False

    if step_tap is not None:
        x, y = step_tap
        print(f"[auto_capture] Tap ({x}, {y}) on {client.serial}", flush=True)
        client.tap(x, y)
        did_input = True

    if step_swipe is not None:
        x1, y1, x2, y2, ms = step_swipe
        print(
            f"[auto_capture] Swipe ({x1}, {y1}) -> ({x2}, {y2}) in {ms}ms on {client.serial}",
            flush=True,
        )
        client.swipe(x1, y1, x2, y2, ms)
        did_input = True

    if did_input and wait_seconds > 0:
        time.sleep(wait_seconds)

    if snap_label is not None:
        out_path = resolve_snap_path(snap_label)
        w, h, rgba = client.screencap_rgba()
        out_path.write_bytes(encode_rgba_to_png(w, h, rgba))
        print(f"[auto_capture] Snapped {out_path} ({w}x{h})", flush=True)

    return 0


def build_arg_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="Smart change-detecting ADB screen watcher & step-input capture tool."
    )
    parser.add_argument("--serial", help="ADB device serial (auto-selected if omitted).")
    parser.add_argument("--adb", help="Explicit path to adb executable.")

    # Option A: Watch mode
    parser.add_argument(
        "--watch",
        action="store_true",
        help="Run hands-free change-detecting watcher and save settled frames.",
    )
    parser.add_argument(
        "--duration",
        type=float,
        default=90.0,
        help="Watch duration in seconds (default: 90, 0 = unlimited until stop).",
    )
    parser.add_argument(
        "--interval",
        type=float,
        default=0.4,
        help="Polling interval in seconds (default: 0.4).",
    )
    parser.add_argument(
        "--change-threshold",
        type=float,
        default=0.04,
        help="Min RGB diff vs last saved frame to trigger save (default: 0.04).",
    )
    parser.add_argument(
        "--settle-threshold",
        type=float,
        default=0.008,
        help="Max RGB diff between consecutive polls to consider frame settled (default: 0.008).",
    )
    parser.add_argument(
        "--out-dir",
        type=Path,
        default=DEFAULT_RAW_DIR,
        help=f"Output directory for watch captures (default: {DEFAULT_RAW_DIR}).",
    )
    parser.add_argument(
        "--stop-file",
        type=Path,
        default=DEFAULT_STOP_FILE,
        help=f"Stop watcher cleanly when this file appears (default: {DEFAULT_STOP_FILE}).",
    )
    parser.add_argument(
        "--clean",
        action="store_true",
        help="Clear existing cap_*.png files in --out-dir before watching.",
    )

    # Option B: Agent-driven autopilot step mode
    parser.add_argument(
        "--step-tap",
        nargs=2,
        type=int,
        metavar=("X", "Y"),
        help="Send a single ADB tap at pixel (X, Y), then wait --wait seconds.",
    )
    parser.add_argument(
        "--step-swipe",
        nargs=5,
        type=int,
        metavar=("X1", "Y1", "X2", "Y2", "MS"),
        help="Send a single ADB swipe from (X1, Y1) to (X2, Y2) over MS ms, then wait --wait seconds.",
    )
    parser.add_argument(
        "--snap",
        type=str,
        metavar="LABEL_OR_PATH",
        help="Capture screenshot to debug_out/<label>.png (or exact .png path).",
    )
    parser.add_argument(
        "--wait",
        type=float,
        default=1.8,
        help="Seconds to wait after --step-tap / --step-swipe before snapping (default: 1.8).",
    )

    return parser


def main(argv: Optional[Sequence[str]] = None) -> int:
    parser = build_arg_parser()
    args = parser.parse_args(argv)

    if not args.watch and not args.step_tap and not args.step_swipe and not args.snap:
        parser.error("Specify --watch or at least one of --step-tap, --step-swipe, --snap.")

    adb_path = find_adb_executable(args.adb)
    client = AdbClient(adb_path=adb_path, serial=args.serial)

    size_info, density_info = client.get_device_info()
    print(f"[auto_capture] ADB       : {adb_path}", flush=True)
    print(f"[auto_capture] Device    : {client.serial}", flush=True)
    print(f"[auto_capture] Resolution: {size_info}", flush=True)
    print(f"[auto_capture] Density   : {density_info}", flush=True)

    if args.watch:
        return run_watch_mode(
            client=client,
            out_dir=args.out_dir,
            stop_file=args.stop_file,
            duration=args.duration,
            interval=args.interval,
            change_threshold=args.change_threshold,
            settle_threshold=args.settle_threshold,
            clean=args.clean,
        )

    return run_step_mode(
        client=client,
        step_tap=tuple(args.step_tap) if args.step_tap else None,
        step_swipe=tuple(args.step_swipe) if args.step_swipe else None,
        snap_label=args.snap,
        wait_seconds=args.wait,
    )


if __name__ == "__main__":
    sys.exit(main())

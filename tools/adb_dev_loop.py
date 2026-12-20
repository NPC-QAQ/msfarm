#!/usr/bin/env python3
"""
ADB live deployment & logcat helper for ms-library-farmer.

Usage:
    python tools/adb_dev_loop.py deploy [--serial <id>]
    python tools/adb_dev_loop.py logs --clear [--serial <id>]
    python tools/adb_dev_loop.py logs [--tail 120] [--serial <id>]
"""

from __future__ import annotations

import argparse
import os
import shutil
import subprocess
import sys
from pathlib import Path
from typing import List, Optional, Sequence

REPO_ROOT = Path(__file__).resolve().parent.parent
APP_PACKAGE = "com.msfarmer.library"
ACCESSIBILITY_COMPONENT = f"{APP_PACKAGE}/{APP_PACKAGE}.accessibility.AutoFarmAccessibilityService"
DEBUG_APK_PATH = REPO_ROOT / "app" / "build" / "outputs" / "apk" / "debug" / "app-debug.apk"
DEFAULT_PROFILE_ZIP = REPO_ROOT / "debug_out" / "auto_calibrated_profile.zip"
REMOTE_PROFILE_ZIP = "/sdcard/Download/auto_calibrated_profile.zip"


def find_adb(explicit: Optional[str] = None) -> str:
    candidates: List[Path] = []
    if explicit:
        candidates.append(Path(explicit))
    on_path = shutil.which("adb")
    if on_path:
        candidates.append(Path(on_path))
    exe = "adb.exe" if os.name == "nt" else "adb"
    for env_key in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        val = os.environ.get(env_key)
        if val:
            candidates.append(Path(val) / "platform-tools" / exe)
    local_props = REPO_ROOT / "local.properties"
    if local_props.exists():
        for line in local_props.read_text(encoding="utf-8", errors="ignore").splitlines():
            if line.strip().startswith("sdk.dir="):
                raw_sdk = line.split("=", 1)[1].strip()
                sdk_path = raw_sdk.replace("\\\\", "\\").replace("\\:", ":")
                candidates.append(Path(sdk_path) / "platform-tools" / exe)
    if os.name == "nt":
        local_app = os.environ.get("LOCALAPPDATA")
        if local_app:
            candidates.append(Path(local_app) / "Android" / "Sdk" / "platform-tools" / "adb.exe")
    for cand in candidates:
        if cand.is_file():
            return str(cand)
    raise FileNotFoundError("Could not locate adb executable.")


def find_java_home() -> Optional[str]:
    existing = os.environ.get("JAVA_HOME")
    if existing and Path(existing).is_dir():
        return existing
    if os.name == "nt":
        local_app = os.environ.get("LOCALAPPDATA", "")
        jdk17_root = Path(local_app) / "Android" / "jdk-17"
        if jdk17_root.is_dir():
            for child in sorted(jdk17_root.iterdir()):
                if (child / "bin" / "java.exe").is_file():
                    return str(child)
        studio_jbr = Path(r"C:\Program Files\Android\Android Studio\jbr")
        if (studio_jbr / "bin" / "java.exe").is_file():
            return str(studio_jbr)
    return None


def list_online_devices(adb: str) -> List[str]:
    proc = subprocess.run([adb, "devices"], capture_output=True, text=True, check=True)
    devices: List[str] = []
    for line in proc.stdout.splitlines()[1:]:
        parts = line.strip().split()
        if len(parts) >= 2 and parts[1] == "device":
            devices.append(parts[0])
    return devices


def select_device(adb: str, serial: Optional[str]) -> str:
    if serial:
        return serial
    devices = list_online_devices(adb)
    if not devices:
        raise RuntimeError("No online ADB devices detected.")
    if len(devices) > 1:
        raise RuntimeError(f"Multiple ADB devices detected ({', '.join(devices)}); pass --serial or --all.")
    return devices[0]


def select_devices(adb: str, serial: Optional[str], all_devices: bool) -> List[str]:
    if all_devices:
        devices = list_online_devices(adb)
        if not devices:
            raise RuntimeError("No online ADB devices detected.")
        return devices
    return [select_device(adb, serial)]


def adb_cmd(adb: str, serial: str, *args: str, check: bool = True) -> subprocess.CompletedProcess:
    return subprocess.run([adb, "-s", serial, *args], capture_output=True, text=True, check=check)


def build_debug_apk() -> None:
    gradle_cmd = [str(REPO_ROOT / ("gradlew.bat" if os.name == "nt" else "gradlew")), "assembleDebug"]
    env = dict(os.environ)
    java_home = find_java_home()
    if java_home:
        env["JAVA_HOME"] = java_home
        print(f"[adb_dev_loop] JAVA_HOME={java_home}", flush=True)
    print(f"[adb_dev_loop] Building debug APK...", flush=True)
    subprocess.run(gradle_cmd, cwd=str(REPO_ROOT), env=env, check=True)


def push_profile_to_device(adb: str, serial: str, profile_zip: Path) -> str:
    if not profile_zip.is_file():
        return "missing"
    res = adb_cmd(adb, serial, "push", str(profile_zip), REMOTE_PROFILE_ZIP, check=False)
    return "pushed" if res.returncode == 0 else f"fail({res.returncode})"


def deploy_to_device(adb: str, serial: str, profile_zip: Path) -> dict:
    print(f"\n[adb_dev_loop] === Deploying to {serial} ===", flush=True)
    install = adb_cmd(adb, serial, "install", "-r", "-g", str(DEBUG_APK_PATH), check=False)
    if install.returncode != 0:
        print(f"[adb_dev_loop] install -r -g failed ({install.stderr.strip()}); retrying install -r...", flush=True)
        install = adb_cmd(adb, serial, "install", "-r", str(DEBUG_APK_PATH), check=True)
    print(f"[adb_dev_loop] Install output: {install.stdout.strip()}", flush=True)

    # Grant Overlay permission
    adb_cmd(adb, serial, "shell", "appops", "set", APP_PACKAGE, "SYSTEM_ALERT_WINDOW", "allow", check=False)
    # Grant POST_NOTIFICATIONS (Android 13+, best-effort)
    adb_cmd(adb, serial, "shell", "pm", "grant", APP_PACKAGE, "android.permission.POST_NOTIFICATIONS", check=False)

    # Enable AccessibilityService cleanly (preserve existing enabled services)
    cur = adb_cmd(adb, serial, "shell", "settings", "get", "secure", "enabled_accessibility_services", check=False)
    existing = cur.stdout.strip()
    if existing in ("null", "None", ""):
        services = [ACCESSIBILITY_COMPONENT]
    else:
        services = [s for s in existing.split(":") if s]
        if ACCESSIBILITY_COMPONENT not in services:
            services.append(ACCESSIBILITY_COMPONENT)
    joined = ":".join(services)
    adb_cmd(adb, serial, "shell", "settings", "put", "secure", "enabled_accessibility_services", joined, check=True)
    adb_cmd(adb, serial, "shell", "settings", "put", "secure", "accessibility_enabled", "1", check=True)

    profile_status = push_profile_to_device(adb, serial, profile_zip)
    wm_size_raw = adb_cmd(adb, serial, "shell", "wm", "size", check=False).stdout.strip().splitlines()
    wm_size = wm_size_raw[-1].replace("Physical size:", "").replace("Override size:", "").strip() if wm_size_raw else "unknown"
    verify_acc = adb_cmd(adb, serial, "shell", "settings", "get", "secure", "enabled_accessibility_services", check=False).stdout.strip()
    verify_ov = adb_cmd(adb, serial, "shell", "appops", "get", APP_PACKAGE, "SYSTEM_ALERT_WINDOW", check=False).stdout.strip()
    acc_ok = "ON" if ACCESSIBILITY_COMPONENT in verify_acc else "OFF"
    ov_ok = "ALLOW" if "allow" in verify_ov.lower() else verify_ov or "UNKNOWN"
    print(f"[adb_dev_loop] Overlay op     : {verify_ov}", flush=True)
    print(f"[adb_dev_loop] Accessibility  : {verify_acc}", flush=True)
    print(f"[adb_dev_loop] Profile zip    : {profile_status} -> {REMOTE_PROFILE_ZIP}", flush=True)
    return {
        "serial": serial,
        "wm_size": wm_size,
        "overlay": ov_ok,
        "accessibility": acc_ok,
        "profile": profile_status,
    }


def cmd_deploy(adb: str, serials: List[str], skip_build: bool, profile_zip: Path) -> int:
    if not skip_build:
        build_debug_apk()

    if not DEBUG_APK_PATH.is_file():
        raise FileNotFoundError(f"Debug APK not found: {DEBUG_APK_PATH}")

    rows = [deploy_to_device(adb, s, profile_zip) for s in serials]

    print("\n[adb_dev_loop] Deployment Summary:", flush=True)
    header = f"{'SERIAL':18s} | {'WM SIZE':10s} | {'OVERLAY':8s} | {'ACCESSIBILITY':13s} | {'PROFILE':10s}"
    print(header, flush=True)
    print("-" * len(header), flush=True)
    for r in rows:
        print(
            f"{r['serial']:18s} | {r['wm_size']:10s} | {r['overlay']:8s} | {r['accessibility']:13s} | {r['profile']:10s}",
            flush=True,
        )
    return 0


def cmd_push_profile(adb: str, serials: List[str], profile_zip: Path) -> int:
    if not profile_zip.is_file():
        raise FileNotFoundError(f"Profile zip not found: {profile_zip}")
    for s in serials:
        status = push_profile_to_device(adb, s, profile_zip)
        print(f"[adb_dev_loop] {s:18s} -> {REMOTE_PROFILE_ZIP} ({status})", flush=True)
    return 0


def cmd_logs(adb: str, serial: str, clear: bool, tail: int) -> int:
    if clear:
        adb_cmd(adb, serial, "logcat", "-c", check=True)
        print(f"[adb_dev_loop] Cleared logcat on {serial}.", flush=True)
        return 0
    proc = adb_cmd(adb, serial, "logcat", "-d", "-s", "MSFarmer:D", "AndroidRuntime:E", "-t", str(tail), check=True)
    print(proc.stdout)
    return 0


def cmd_snap(adb: str, serial: str, out_path: str) -> int:
    script = REPO_ROOT / "tools" / "auto_capture.py"
    subprocess.run(
        [sys.executable, str(script), "--adb", adb, "--serial", serial, "--snap", out_path],
        cwd=str(REPO_ROOT),
        check=True,
    )
    return 0


def cmd_pull_shots(adb: str, serial: str, out_dir: str) -> int:
    remote_dir = f"/sdcard/Android/data/{APP_PACKAGE}/files/shot_debug"
    local_dir = (REPO_ROOT / out_dir) if not Path(out_dir).is_absolute() else Path(out_dir)
    local_dir.mkdir(parents=True, exist_ok=True)

    ls_proc = adb_cmd(adb, serial, "shell", "ls", remote_dir, check=False)
    files = [line.strip() for line in ls_proc.stdout.splitlines() if line.strip().endswith(".jpg")]
    if not files:
        print(f"[adb_dev_loop] No shot snapshots found in {remote_dir}", flush=True)
        return 0

    for name in sorted(files):
        adb_cmd(adb, serial, "pull", f"{remote_dir}/{name}", str(local_dir / name), check=True)
        print(f"[adb_dev_loop] Pulled {name} -> {local_dir / name}", flush=True)
    print(f"[adb_dev_loop] Pulled {len(files)} shot snapshot(s) into {local_dir}", flush=True)
    return 0


def main(argv: Optional[Sequence[str]] = None) -> int:
    parser = argparse.ArgumentParser(description="ADB deploy, push-profile, snap, pull-shots & logcat helper for ms-library-farmer.")
    parser.add_argument("--serial", help="ADB device serial.")
    parser.add_argument("--all", dest="all_devices", action="store_true", help="Target all online ADB devices (for deploy / push-profile).")
    parser.add_argument("--adb", help="Explicit path to adb executable.")
    sub = parser.add_subparsers(dest="command", required=True)

    p_deploy = sub.add_parser("deploy", help="Build debug APK once, install, grant Overlay + Accessibility, and push profile.")
    p_deploy.add_argument("--skip-build", action="store_true", help="Skip Gradle build and install existing APK.")
    p_deploy.add_argument("--all", dest="sub_all_devices", action="store_true", help="Deploy to all online ADB devices.")
    p_deploy.add_argument("--profile", type=Path, default=DEFAULT_PROFILE_ZIP, help=f"Profile zip to push (default: {DEFAULT_PROFILE_ZIP}).")

    p_push = sub.add_parser("push-profile", help="Push auto_calibrated_profile.zip to /sdcard/Download/.")
    p_push.add_argument("--all", dest="sub_all_devices", action="store_true", help="Push profile to all online ADB devices.")
    p_push.add_argument("--profile", type=Path, default=DEFAULT_PROFILE_ZIP, help=f"Profile zip to push (default: {DEFAULT_PROFILE_ZIP}).")

    p_logs = sub.add_parser("logs", help="Clear or dump logcat.")
    p_logs.add_argument("--clear", action="store_true", help="Clear logcat buffer.")
    p_logs.add_argument("--tail", type=int, default=120, help="Lines to dump when not clearing.")

    p_snap = sub.add_parser("snap", help="Capture live device screenshot to debug_out/live_latest.png.")
    p_snap.add_argument("--out", default="debug_out/live_latest.png", help="Output PNG path.")

    p_pull = sub.add_parser("pull-shots", help="Pull live annotated shot_debug/*.jpg into debug_out/live_shots/.")
    p_pull.add_argument("--out-dir", default="debug_out/live_shots", help="Local destination folder.")

    args = parser.parse_args(argv)
    adb = find_adb(args.adb)
    use_all = bool(args.all_devices or getattr(args, "sub_all_devices", False))

    if args.command == "deploy":
        serials = select_devices(adb, args.serial, all_devices=use_all)
        print(f"[adb_dev_loop] Target device(s): {', '.join(serials)} ({adb})", flush=True)
        return cmd_deploy(adb, serials, skip_build=args.skip_build, profile_zip=args.profile)
    if args.command == "push-profile":
        serials = select_devices(adb, args.serial, all_devices=use_all)
        print(f"[adb_dev_loop] Target device(s): {', '.join(serials)} ({adb})", flush=True)
        return cmd_push_profile(adb, serials, profile_zip=args.profile)

    serial = select_device(adb, args.serial)
    print(f"[adb_dev_loop] Device: {serial} ({adb})", flush=True)

    if args.command == "logs":
        return cmd_logs(adb, serial, clear=args.clear, tail=args.tail)
    if args.command == "snap":
        return cmd_snap(adb, serial, out_path=args.out)
    if args.command == "pull-shots":
        return cmd_pull_shots(adb, serial, out_dir=args.out_dir)
    return 1


if __name__ == "__main__":
    sys.exit(main())

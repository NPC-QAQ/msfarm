#!/usr/bin/env python3
"""
Automated 5-10 Run Live Sample Collector & Bottleneck Analyzer for ms-library-farmer.

Usage:
    python tools/collect_session_samples.py --target-runs 8 [--max-minutes 18] [--serial <id>]
    python tools/collect_session_samples.py --self-test
"""

from __future__ import annotations

import argparse
import datetime as dt
import json
import os
import queue
import re
import shutil
import subprocess
import sys
import tempfile
import threading
import time
from collections import defaultdict
from pathlib import Path
from typing import Any, Dict, List, Optional, Sequence, Tuple

REPO_ROOT = Path(__file__).resolve().parent.parent
APP_PACKAGE = "com.msfarmer.library"
REMOTE_SHOT_DIR = f"/sdcard/Android/data/{APP_PACKAGE}/files/shot_debug"

TRACKED_STATES = [
    "LIBRARY_LIST",
    "SELECT_DIFFICULTY",
    "SELECT_MODE",
    "PRE_ENTRY_GUARDRAILS",
    "SELECT_HELPER",
    "CONFIRM_DECK",
    "IN_COMBAT",
    "POST_QUEST_RESULTS",
]

# Regexes for logcat -v time lines and structured markers
RE_LOGCAT_TIME = re.compile(r"^(\d{2}-\d{2})\s+(\d{2}:\d{2}:\d{2}\.\d{3})\s+([VDIWEF])/([^\s(]+)\(\s*\d+\):\s*(.*)$")
RE_STATE = re.compile(r"\[STATE\]\s+from=([A-Z_]+)\s+to=([A-Z_]+)")
RE_SHOT = re.compile(
    r"\[SHOT\]\s+run=(\d+)\s+turn=(\d+)\s+slot=(\d+)\s+mode=([A-Z]+)\s+conf=([0-9.]+)\s+angle=([-0-9.]+)\s+dispatched=(true|false)"
)
RE_SHOT_RESULT = re.compile(r"\[SHOT_RESULT\]\s+launched=(true|false)\s+spike=([0-9.]+)")
RE_RUN_DONE = re.compile(r"\[RUN_DONE\]\s+runs=(\d+)\s+clearSec=([0-9.]+)\s+turns=(\d+)")
RE_ANOMALY = re.compile(r"\[ANOMALY\]\s+state=([A-Z_]+)\s+reason=([^\s\]]+)")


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


def select_device(adb: str, serial: Optional[str]) -> str:
    if serial:
        return serial
    proc = subprocess.run([adb, "devices"], capture_output=True, text=True, check=True)
    devices = []
    for line in proc.stdout.splitlines()[1:]:
        parts = line.strip().split()
        if len(parts) >= 2 and parts[1] == "device":
            devices.append(parts[0])
    if not devices:
        raise RuntimeError("No online ADB devices detected.")
    if len(devices) > 1:
        raise RuntimeError(f"Multiple ADB devices detected ({', '.join(devices)}); pass --serial.")
    return devices[0]


def adb_cmd(adb: str, serial: str, *args: str, check: bool = True) -> subprocess.CompletedProcess:
    return subprocess.run(
        [adb, "-s", serial, *args],
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="replace",
        check=check,
    )


def sanitize_filename_token(text: str) -> str:
    cleaned = re.sub(r"[^A-Za-z0-9_-]+", "_", text.strip())
    return cleaned.strip("_")[:40] or "event"


def parse_logcat_timestamp_sec(mmdd: str, hhmmss_ms: str, year: Optional[int] = None) -> float:
    y = year or dt.datetime.now().year
    parsed = dt.datetime.strptime(f"{y}-{mmdd} {hhmmss_ms}", "%Y-%m-%d %H:%M:%S.%f")
    return parsed.timestamp()


class SnapWorker:
    """Non-blocking ADB screencap worker rate-limited to max 1 snap per min_interval_s."""

    def __init__(self, adb: str, serial: str, live_snaps_dir: Path, min_interval_s: float = 2.5) -> None:
        self.adb = adb
        self.serial = serial
        self.live_snaps_dir = live_snaps_dir
        self.min_interval_s = min_interval_s
        self._queue: "queue.Queue[Optional[Tuple[str, bool]]]" = queue.Queue(maxsize=32)
        self._last_snap_at = 0.0
        self._counter = 0
        self._saved_files: List[Path] = []
        self._lock = threading.Lock()
        self._thread = threading.Thread(target=self._run, name="SnapWorker", daemon=True)
        self._thread.start()

    def request_snap(self, filename: str, bypass_rate_limit: bool = False) -> None:
        try:
            self._queue.put_nowait((filename, bypass_rate_limit))
        except queue.Full:
            pass

    def request_anomaly_snap(self, state: str, reason: str) -> None:
        with self._lock:
            self._counter += 1
            idx = self._counter
        fname = f"anomaly_{idx:03d}_{sanitize_filename_token(state)}_{sanitize_filename_token(reason)}.png"
        self.request_snap(fname, bypass_rate_limit=False)

    def stop_and_drain(self, timeout_s: float = 6.0) -> List[Path]:
        try:
            self._queue.put(None, timeout=1.0)
        except queue.Full:
            pass
        self._thread.join(timeout=timeout_s)
        with self._lock:
            return list(self._saved_files)

    def _run(self) -> None:
        while True:
            item = self._queue.get()
            if item is None:
                break
            filename, bypass_rate_limit = item
            now = time.monotonic()
            if not bypass_rate_limit and (now - self._last_snap_at) < self.min_interval_s:
                continue
            self._last_snap_at = now
            out_path = self.live_snaps_dir / filename
            try:
                proc = subprocess.run(
                    [self.adb, "-s", self.serial, "exec-out", "screencap", "-p"],
                    capture_output=True,
                    check=True,
                    timeout=8.0,
                )
                if proc.stdout and proc.stdout.startswith(b"\x89PNG"):
                    out_path.write_bytes(proc.stdout)
                    with self._lock:
                        self._saved_files.append(out_path)
            except Exception:
                pass


def parse_session_logcat(
    log_text: str,
    raw_anomalies: Optional[List[str]] = None,
    live_snaps: Optional[List[str]] = None,
    shots_pulled: Optional[List[str]] = None,
) -> Dict[str, Any]:
    """Parses session_logcat.txt into structured metrics for session_report.json & session_summary.md."""
    raw_anomalies = sorted(raw_anomalies or [])
    live_snaps = sorted(live_snaps or [])
    shots_pulled = sorted(shots_pulled or [])

    first_ts: Optional[float] = None
    last_ts: Optional[float] = None
    current_state: Optional[str] = None
    current_state_ts: Optional[float] = None

    # Track per-run state durations (run_index -> state -> total seconds in that run)
    run_idx = 0
    per_run_state_sec: Dict[int, Dict[str, float]] = defaultdict(lambda: defaultdict(float))
    total_state_sec: Dict[str, float] = defaultdict(float)

    completed_runs = 0
    run_records: List[Dict[str, Any]] = []
    shots: List[Dict[str, Any]] = []
    shot_results: List[Dict[str, Any]] = []
    anomalies: List[Dict[str, Any]] = []
    crashes = 0
    pauses = 0
    force_resume_count = 0

    for raw_line in log_text.splitlines():
        line = raw_line.strip()
        if not line:
            continue
        m_log = RE_LOGCAT_TIME.match(line)
        ts: Optional[float] = None
        tag = ""
        msg = line
        if m_log:
            mmdd, hhmmss_ms, _lvl, tag, msg = m_log.groups()
            try:
                ts = parse_logcat_timestamp_sec(mmdd, hhmmss_ms)
            except ValueError:
                ts = None
            if ts is not None:
                if first_ts is None:
                    first_ts = ts
                last_ts = ts

        if tag == "AndroidRuntime" or "FATAL EXCEPTION" in msg:
            crashes += 1
            anomalies.append({"ts": ts, "state": current_state or "UNKNOWN", "reason": "android_runtime_crash", "line": msg[:160]})
            continue

        m_state = RE_STATE.search(msg)
        if m_state:
            from_state, to_state = m_state.group(1), m_state.group(2)
            if ts is not None and current_state is not None and current_state_ts is not None:
                delta = max(0.0, ts - current_state_ts)
                # Guard against clock jumps
                if delta < 600.0:
                    per_run_state_sec[run_idx][current_state] += delta
                    total_state_sec[current_state] += delta
            if to_state == "PAUSED":
                pauses += 1
            current_state = to_state
            current_state_ts = ts

        m_shot = RE_SHOT.search(msg)
        if m_shot:
            shots.append({
                "ts": ts,
                "run": int(m_shot.group(1)),
                "turn": int(m_shot.group(2)),
                "slot": int(m_shot.group(3)),
                "mode": m_shot.group(4),
                "conf": float(m_shot.group(5)),
                "angle": float(m_shot.group(6)),
                "dispatched": m_shot.group(7) == "true",
                "launched": None,
                "spike": None,
            })

        m_res = RE_SHOT_RESULT.search(msg)
        if m_res:
            launched = m_res.group(1) == "true"
            spike = float(m_res.group(2))
            shot_results.append({"ts": ts, "launched": launched, "spike": spike})
            # Attach to most recent shot without result
            for s in reversed(shots):
                if s["launched"] is None:
                    s["launched"] = launched
                    s["spike"] = spike
                    break

        m_done = RE_RUN_DONE.search(msg)
        if m_done:
            completed_runs = max(completed_runs, int(m_done.group(1)))
            run_records.append({
                "run": int(m_done.group(1)),
                "clearSec": float(m_done.group(2)),
                "turns": int(m_done.group(3)),
            })
            run_idx += 1

        m_anom = RE_ANOMALY.search(msg)
        if m_anom:
            a_state, a_reason = m_anom.group(1), m_anom.group(2)
            if a_reason == "force_resume_combat":
                force_resume_count += 1
            anomalies.append({"ts": ts, "state": a_state, "reason": a_reason, "line": msg[:160]})
        elif "Shot did not trigger motion" in msg and not m_anom:
            anomalies.append({"ts": ts, "state": current_state or "IN_COMBAT", "reason": "shot_no_motion", "line": msg[:160]})

    # Close final state span
    if last_ts is not None and current_state is not None and current_state_ts is not None:
        delta = max(0.0, last_ts - current_state_ts)
        if delta < 600.0:
            per_run_state_sec[run_idx][current_state] += delta
            total_state_sec[current_state] += delta

    total_duration_sec = max(0.0, (last_ts - first_ts)) if (first_ts is not None and last_ts is not None) else 0.0
    denom_runs = max(1, completed_runs)
    avg_sec_per_run = (total_duration_sec / completed_runs) if completed_runs > 0 else 0.0
    est_orbs_per_hr = (completed_runs / (total_duration_sec / 3600.0)) if (completed_runs > 0 and total_duration_sec > 0.0) else 0.0

    # Per-state breakdown across tracked states
    state_breakdown: Dict[str, Dict[str, float]] = {}
    for st in TRACKED_STATES:
        per_run_vals = [
            per_run_state_sec[r].get(st, 0.0)
            for r in range(max(len(per_run_state_sec), completed_runs))
            if per_run_state_sec[r].get(st, 0.0) > 0.0
        ]
        tot = total_state_sec.get(st, 0.0)
        avg_s = tot / denom_runs
        max_s = max(per_run_vals) if per_run_vals else 0.0
        state_breakdown[st] = {
            "totalSec": round(tot, 2),
            "avgSecPerRun": round(avg_s, 2),
            "maxSecPerRun": round(max_s, 2),
            "sharePct": round((tot / total_duration_sec * 100.0) if total_duration_sec > 0 else 0.0, 1),
        }

    top_3_time_sinks = sorted(
        [(st, info["avgSecPerRun"], info["sharePct"]) for st, info in state_breakdown.items() if info["totalSec"] > 0.0],
        key=lambda x: x[1],
        reverse=True,
    )[:3]

    def summarize_shots(subset: List[Dict[str, Any]]) -> Dict[str, Any]:
        total = len(subset)
        smart = sum(1 for s in subset if s["mode"] == "SMART")
        fixed = sum(1 for s in subset if s["mode"] == "FIXED")
        fallback = sum(1 for s in subset if s["mode"] == "FALLBACK")
        avg_conf = (sum(s["conf"] for s in subset) / total) if total > 0 else 0.0
        failed_launch = sum(1 for s in subset if s["launched"] is False)
        dispatch_failed = sum(1 for s in subset if not s["dispatched"])
        return {
            "totalShots": total,
            "smartCount": smart,
            "fixedCount": fixed,
            "fallbackCount": fallback,
            "smartRatePct": round((smart / total * 100.0) if total > 0 else 0.0, 1),
            "fallbackRatePct": round((fallback / total * 100.0) if total > 0 else 0.0, 1),
            "avgConfidence": round(avg_conf, 3),
            "launchedFalseCount": failed_launch,
            "dispatchFailedCount": dispatch_failed,
        }

    overall_aim = summarize_shots(shots)
    overall_aim["forceResumeCombatCount"] = force_resume_count
    # Also capture any unattached launched=false results
    total_launched_false = sum(1 for r in shot_results if not r["launched"])
    overall_aim["launchedFalseCount"] = max(overall_aim["launchedFalseCount"], total_launched_false)

    per_slot_aim: Dict[str, Dict[str, Any]] = {}
    for slot in (1, 2, 3, 4):
        per_slot_aim[f"{slot}P"] = summarize_shots([s for s in shots if s["slot"] == slot])

    return {
        "overview": {
            "completedRuns": completed_runs,
            "totalDurationSec": round(total_duration_sec, 1),
            "avgSecPerRun": round(avg_sec_per_run, 1),
            "estimatedOrbsPerHour": round(est_orbs_per_hr, 1),
            "crashesCount": crashes,
            "pausesCount": pauses,
            "anomaliesCount": len(anomalies),
            "shotsPulledCount": len(shots_pulled),
            "rawAnomaliesCount": len(raw_anomalies),
            "liveSnapsCount": len(live_snaps),
        },
        "runs": run_records,
        "stateBreakdown": state_breakdown,
        "top3TimeSinks": [
            {"state": st, "avgSecPerRun": avg_s, "sharePct": pct} for st, avg_s, pct in top_3_time_sinks
        ],
        "combatAiming": {
            "overall": overall_aim,
            "perSlot": per_slot_aim,
        },
        "anomalies": anomalies,
        "artifacts": {
            "rawAnomalies": raw_anomalies,
            "liveSnaps": live_snaps,
            "shots": shots_pulled,
        },
    }


def render_summary_markdown(report: Dict[str, Any], session_dir: Path) -> str:
    ov = report["overview"]
    aim_all = report["combatAiming"]["overall"]
    per_slot = report["combatAiming"]["perSlot"]
    lines: List[str] = [
        f"# Live Session Report — `{session_dir.name}`",
        "",
        "## 1. Session Overview",
        f"- **Completed Runs:** {ov['completedRuns']}",
        f"- **Total Duration:** {ov['totalDurationSec']}s ({ov['totalDurationSec'] / 60.0:.1f} min)",
        f"- **Average Seconds / Run:** {ov['avgSecPerRun']}s",
        f"- **Estimated Orbs / hr:** {ov['estimatedOrbsPerHour']}",
        f"- **Crashes / Pauses / Anomalies:** {ov['crashesCount']} crashes | {ov['pausesCount']} pauses | {ov['anomaliesCount']} anomalies",
        f"- **Captured Files:** {ov['shotsPulledCount']} shot JPEGs | {ov['rawAnomaliesCount']} raw anomaly PNGs | {ov['liveSnapsCount']} live snaps",
        "",
        "## 2. Per-State Time Breakdown (Top 3 Time Sinks Highlighted)",
    ]

    top3 = report.get("top3TimeSinks", [])
    if top3:
        lines.append(
            "**Top 3 Time Sinks:** "
            + ", ".join(f"`{t['state']}` ({t['avgSecPerRun']}s/run, {t['sharePct']}%)" for t in top3)
        )
        lines.append("")

    lines.extend([
        "| State | Avg s/Run | Max s/Run | Total s | Share % |",
        "|---|---:|---:|---:|---:|",
    ])
    for st in TRACKED_STATES:
        info = report["stateBreakdown"][st]
        lines.append(
            f"| `{st}` | {info['avgSecPerRun']:.2f} | {info['maxSecPerRun']:.2f} | {info['totalSec']:.2f} | {info['sharePct']:.1f}% |"
        )

    lines.extend([
        "",
        "## 3. Combat Aiming Scorecard",
        f"- **Overall:** {aim_all['totalShots']} shots | SMART={aim_all['smartRatePct']}% ({aim_all['smartCount']}) | "
        f"FALLBACK={aim_all['fallbackRatePct']}% ({aim_all['fallbackCount']}) | Avg Conf={aim_all['avgConfidence']:.3f} | "
        f"`launched=false` retries={aim_all['launchedFalseCount']} | `forceResumeCombat`={aim_all['forceResumeCombatCount']}",
        "",
        "| Slot | Shots | SMART % | FALLBACK % | Avg Conf | `launched=false` | Dispatch Fail |",
        "|---|---:|---:|---:|---:|---:|---:|",
    ])
    for slot_key in ("1P", "2P", "3P", "4P"):
        s = per_slot[slot_key]
        lines.append(
            f"| **{slot_key}** | {s['totalShots']} | {s['smartRatePct']:.1f}% ({s['smartCount']}) | "
            f"{s['fallbackRatePct']:.1f}% ({s['fallbackCount']}) | {s['avgConfidence']:.3f} | "
            f"{s['launchedFalseCount']} | {s['dispatchFailedCount']} |"
        )

    lines.extend(["", "## 4. Anomaly Index"])
    raw_files = report["artifacts"]["rawAnomalies"]
    snap_files = report["artifacts"]["liveSnaps"]
    if not raw_files and not snap_files:
        lines.append("- No anomaly PNGs or live snaps captured.")
    else:
        if raw_files:
            lines.append("### Raw Anomaly Frames (`raw_anomalies/`)")
            for p in raw_files:
                lines.append(f"- `{p}`")
        if snap_files:
            lines.append("### Event-Triggered Live Snaps (`live_snaps/`)")
            for p in snap_files:
                lines.append(f"- `{p}`")

    return "\n".join(lines) + "\n"


def pull_remote_shot_debug(adb: str, serial: str, shots_dir: Path, raw_dir: Path) -> Tuple[List[str], List[str]]:
    ls_proc = adb_cmd(adb, serial, "shell", "ls", REMOTE_SHOT_DIR, check=False)
    names = [line.strip() for line in ls_proc.stdout.splitlines() if line.strip()]
    pulled_shots: List[str] = []
    pulled_raw: List[str] = []
    for name in sorted(names):
        if name.endswith(".jpg"):
            dest = shots_dir / name
            res = adb_cmd(adb, serial, "pull", f"{REMOTE_SHOT_DIR}/{name}", str(dest), check=False)
            if res.returncode == 0 and dest.is_file():
                pulled_shots.append(str(dest))
        elif name.endswith(".png"):
            dest = raw_dir / name
            res = adb_cmd(adb, serial, "pull", f"{REMOTE_SHOT_DIR}/{name}", str(dest), check=False)
            if res.returncode == 0 and dest.is_file():
                pulled_raw.append(str(dest))
    return pulled_shots, pulled_raw


def write_status_heartbeat(
    status_path: Path,
    runs_done: int,
    target_runs: int,
    state: str,
    shots: int,
    anomalies: int,
    finished: bool,
    stop_reason: Optional[str] = None,
) -> Dict[str, Any]:
    payload: Dict[str, Any] = {
        "runsDone": runs_done,
        "targetRuns": target_runs,
        "state": state,
        "shots": shots,
        "anomalies": anomalies,
        "finished": finished,
        "stopReason": stop_reason,
        "updatedAt": dt.datetime.now().strftime("%Y-%m-%d %H:%M:%S"),
    }
    status_path.write_text(json.dumps(payload, indent=2, ensure_ascii=False), encoding="utf-8")
    return payload


def evaluate_stream_stop(
    to_state: str,
    has_started: bool,
    stop_on_pause: bool,
    paused_duration_s: float = 0.0,
    max_pause_s: float = 120.0,
) -> Optional[str]:
    """Decides whether a live stream should exit early on STOPPED or prolonged PAUSED."""
    if not has_started:
        return None
    if to_state == "STOPPED":
        return "bot_stopped"
    if to_state == "PAUSED":
        if stop_on_pause:
            return "bot_paused"
        if paused_duration_s > max_pause_s:
            return "bot_paused_timeout"
    return None


def run_live_collection(args: argparse.Namespace) -> int:
    adb = find_adb(args.adb)
    serial = select_device(adb, args.serial)

    out_root = (REPO_ROOT / args.out_root) if not Path(args.out_root).is_absolute() else Path(args.out_root)
    stamp = dt.datetime.now().strftime("session_%Y%m%d_%H%M%S")
    session_dir = out_root / stamp
    shots_dir = session_dir / "shots"
    raw_dir = session_dir / "raw_anomalies"
    snaps_dir = session_dir / "live_snaps"
    for d in (shots_dir, raw_dir, snaps_dir):
        d.mkdir(parents=True, exist_ok=True)
    status_path = session_dir / "status.json"

    print(f"[collector] Device       : {serial} ({adb})", flush=True)
    print(f"[collector] Session dir  : {session_dir}", flush=True)
    print(f"[collector] Target runs  : {args.target_runs} (max {args.max_minutes} min)", flush=True)

    # Clear old remote shot_debug files and clear logcat
    adb_cmd(adb, serial, "shell", "rm", "-f", f"{REMOTE_SHOT_DIR}/*.jpg", f"{REMOTE_SHOT_DIR}/*.png", check=False)
    adb_cmd(adb, serial, "logcat", "-c", check=True)
    write_status_heartbeat(status_path, 0, args.target_runs, "IDLE", 0, 0, finished=False, stop_reason=None)
    print("[collector] Cleared remote shot_debug and logcat. Press Play on the floating HUD!", flush=True)

    snap_worker = SnapWorker(adb=adb, serial=serial, live_snaps_dir=snaps_dir, min_interval_s=2.5)
    log_path = session_dir / "session_logcat.txt"

    cmd = [adb, "-s", serial, "logcat", "-v", "time", "-s", "MSFarmer:D", "AndroidRuntime:E"]
    proc = subprocess.Popen(
        cmd,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
        encoding="utf-8",
        errors="replace",
        bufsize=1,
    )

    deadline = time.monotonic() + args.max_minutes * 60.0
    runs_done = 0
    current_state = "IDLE"
    shots_count = 0
    anomalies_count = 0
    reward_snaps_taken = 0
    has_started = False
    paused_since: Optional[float] = None
    stop_reason = "completed"
    state_lock = threading.Lock()

    def watchdog_timer() -> None:
        nonlocal stop_reason
        while proc.poll() is None:
            now_mono = time.monotonic()
            if now_mono >= deadline:
                stop_reason = f"timeout_{args.max_minutes}m"
                try:
                    proc.terminate()
                except Exception:
                    pass
                break
            with state_lock:
                p_since = paused_since
                started = has_started
            if started and p_since is not None and (now_mono - p_since) > 120.0:
                stop_reason = "bot_paused_timeout"
                print("\n[collector] Bot remained PAUSED for >120s; stopping collection.", flush=True)
                try:
                    proc.terminate()
                except Exception:
                    pass
                break
            time.sleep(1.0)

    timer_thread = threading.Thread(target=watchdog_timer, daemon=True)
    timer_thread.start()

    try:
        with log_path.open("w", encoding="utf-8") as log_file:
            assert proc.stdout is not None
            for line in proc.stdout:
                log_file.write(line)
                log_file.flush()
                stripped = line.strip()
                if not stripped:
                    continue

                heartbeat_dirty = False
                m_state = RE_STATE.search(stripped)
                if m_state:
                    _from_s, to_s = m_state.group(1), m_state.group(2)
                    current_state = to_s
                    heartbeat_dirty = True
                    with state_lock:
                        if to_s not in ("IDLE", "STOPPED", "PAUSED"):
                            has_started = True
                            paused_since = None
                        elif to_s == "PAUSED" and has_started and paused_since is None:
                            paused_since = time.monotonic()
                        p_dur = (time.monotonic() - paused_since) if paused_since is not None else 0.0
                        started_now = has_started

                    if to_s == "POST_QUEST_RESULTS" and reward_snaps_taken < 3:
                        reward_snaps_taken += 1
                        snap_worker.request_snap(f"reward_run{reward_snaps_taken:02d}.png", bypass_rate_limit=True)

                    early = evaluate_stream_stop(
                        to_state=to_s,
                        has_started=started_now,
                        stop_on_pause=args.stop_on_pause,
                        paused_duration_s=p_dur,
                    )
                    if early is not None:
                        stop_reason = early
                        print(f"\n[collector] Bot entered {to_s} ({early}); stopping collection.", flush=True)
                        break

                m_shot = RE_SHOT.search(stripped)
                if m_shot:
                    shots_count += 1
                    heartbeat_dirty = True
                    if m_shot.group(4) == "FALLBACK":
                        anomalies_count += 1
                        snap_worker.request_anomaly_snap(current_state, f"fallback_t{m_shot.group(2)}_{m_shot.group(3)}P")

                m_done = RE_RUN_DONE.search(stripped)
                if m_done:
                    new_runs = int(m_done.group(1))
                    if new_runs > runs_done:
                        runs_done = new_runs
                        heartbeat_dirty = True
                        now_str = dt.datetime.now().strftime("%H:%M:%S")
                        print(
                            f"\n[collector] [{now_str}] Completed run {runs_done}/{args.target_runs} "
                            f"(clearSec={m_done.group(2)}s, turns={m_done.group(3)}, shots={shots_count}, anomalies={anomalies_count})",
                            flush=True,
                        )

                # Event-triggered anomaly snaps
                m_anom = RE_ANOMALY.search(stripped)
                if m_anom:
                    anomalies_count += 1
                    heartbeat_dirty = True
                    snap_worker.request_anomaly_snap(m_anom.group(1), m_anom.group(2))
                elif any(
                    tok in stripped
                    for tok in ("Shot did not trigger motion", "看門狗", "自動暫停", "派發失敗", "AndroidRuntime")
                ):
                    anomalies_count += 1
                    heartbeat_dirty = True
                    reason_tok = "crash" if "AndroidRuntime" in stripped else "event"
                    snap_worker.request_anomaly_snap(current_state, reason_tok)

                if heartbeat_dirty:
                    write_status_heartbeat(
                        status_path,
                        runs_done,
                        args.target_runs,
                        current_state,
                        shots_count,
                        anomalies_count,
                        finished=False,
                        stop_reason=None,
                    )

                print(
                    f"\r[Run {runs_done}/{args.target_runs} | State={current_state:<20} | Shots={shots_count:<3} | Anomalies={anomalies_count:<2}]",
                    end="",
                    flush=True,
                )

                if runs_done >= args.target_runs:
                    stop_reason = "target_runs_reached"
                    print(f"\n[collector] Reached target {runs_done}/{args.target_runs} runs!", flush=True)
                    break
    except KeyboardInterrupt:
        stop_reason = "ctrl_c"
        print("\n[collector] Interrupted by user (Ctrl+C). Finalizing report...", flush=True)
    finally:
        if proc.poll() is None:
            proc.terminate()
            try:
                proc.wait(timeout=3.0)
            except subprocess.TimeoutExpired:
                proc.kill()

    saved_snaps = [str(p) for p in snap_worker.stop_and_drain()]
    print(f"[collector] Pulling remote shot_debug files ({stop_reason})...", flush=True)
    pulled_shots, pulled_raw = pull_remote_shot_debug(adb, serial, shots_dir, raw_dir)

    log_text = log_path.read_text(encoding="utf-8", errors="replace") if log_path.exists() else ""
    report = parse_session_logcat(
        log_text=log_text,
        raw_anomalies=pulled_raw,
        live_snaps=saved_snaps,
        shots_pulled=pulled_shots,
    )
    report["stopReason"] = stop_reason

    report_json_path = session_dir / "session_report.json"
    summary_md_path = session_dir / "session_summary.md"
    report_json_path.write_text(json.dumps(report, indent=2, ensure_ascii=False), encoding="utf-8")
    summary_md = render_summary_markdown(report, session_dir)
    summary_md_path.write_text(summary_md, encoding="utf-8")
    write_status_heartbeat(
        status_path,
        runs_done,
        args.target_runs,
        current_state,
        shots_count,
        anomalies_count,
        finished=True,
        stop_reason=stop_reason,
    )

    print(f"\n[collector] Saved JSON report : {report_json_path}", flush=True)
    print(f"[collector] Saved MD summary  : {summary_md_path}", flush=True)
    print(f"[collector] Updated heartbeat : {status_path} (finished=true)", flush=True)
    return 0


def run_self_test() -> int:
    """Runs synthetic logcat parser & report-generation unit tests."""
    synthetic_log = "\n".join([
        "12-19 13:00:00.000 D/MSFarmer( 1234): [LIST] IDLE -> LIST：開始 [STATE] from=IDLE to=LIBRARY_LIST",
        "12-19 13:00:02.000 D/MSFarmer( 1234): [DIFF] LIST -> DIFF：進入難易度 [STATE] from=LIBRARY_LIST to=SELECT_DIFFICULTY",
        "12-19 13:00:03.500 D/MSFarmer( 1234): [MODE] DIFF -> MODE：等待單人 [STATE] from=SELECT_DIFFICULTY to=SELECT_MODE",
        "12-19 13:00:04.500 D/MSFarmer( 1234): [GUARD] MODE -> GUARD：檢查 [STATE] from=SELECT_MODE to=PRE_ENTRY_GUARDRAILS",
        "12-19 13:00:05.000 D/MSFarmer( 1234): [HELP] GUARD -> HELP：幫手 [STATE] from=PRE_ENTRY_GUARDRAILS to=SELECT_HELPER",
        "12-19 13:00:06.500 D/MSFarmer( 1234): [DECK] HELP -> DECK：出擊 [STATE] from=SELECT_HELPER to=CONFIRM_DECK",
        "12-19 13:00:08.000 D/MSFarmer( 1234): [BTL] DECK -> BTL：進入戰鬥 [STATE] from=CONFIRM_DECK to=IN_COMBAT",
        "12-19 13:00:11.000 D/MSFarmer( 1234): [BTL] T1 [1P|SMART|c=0.91] 彈射 5° [SHOT] run=1 turn=1 slot=1 mode=SMART conf=0.91 angle=5.0 dispatched=true",
        "12-19 13:00:11.300 D/MSFarmer( 1234): [BTL] 發射確認 [SHOT_RESULT] launched=true spike=28.4",
        "12-19 13:00:18.000 D/MSFarmer( 1234): [BTL] T2 [2P|SMART|c=0.86] 彈射 32° [SHOT] run=1 turn=2 slot=2 mode=SMART conf=0.86 angle=32.0 dispatched=true",
        "12-19 13:00:18.600 W/MSFarmer( 1234): [BTL] Shot did not trigger motion [SHOT_RESULT] launched=false spike=2.1",
        "12-19 13:00:21.000 W/MSFarmer( 1234): [BTL] 場地特效持續動畫超過 4s [ANOMALY] state=IN_COMBAT reason=force_resume_combat",
        "12-19 13:00:22.000 D/MSFarmer( 1234): [BTL] T2 [4P|FALLBACK|c=0.45] 彈射 35° [SHOT] run=1 turn=2 slot=4 mode=FALLBACK conf=0.45 angle=35.0 dispatched=true",
        "12-19 13:00:22.300 D/MSFarmer( 1234): [BTL] 發射確認 [SHOT_RESULT] launched=true spike=35.2",
        "12-19 13:00:28.000 D/MSFarmer( 1234): [RES] BTL -> RES：極速結算 [STATE] from=IN_COMBAT to=POST_QUEST_RESULTS",
        "12-19 13:00:36.000 D/MSFarmer( 1234): [RES] 通關成功 [RUN_DONE] runs=1 clearSec=28.0 turns=2",
        "12-19 13:00:36.050 D/MSFarmer( 1234): [LIST] RES -> LIST：返回 [STATE] from=POST_QUEST_RESULTS to=LIBRARY_LIST",
        "12-19 13:00:38.050 D/MSFarmer( 1234): [BTL] LIST -> BTL：進入戰鬥 [STATE] from=LIBRARY_LIST to=IN_COMBAT",
        "12-19 13:00:46.050 D/MSFarmer( 1234): [BTL] T1 [4P|SMART|c=0.89] 彈射 254° [SHOT] run=2 turn=1 slot=4 mode=SMART conf=0.89 angle=254.0 dispatched=true",
        "12-19 13:00:46.300 D/MSFarmer( 1234): [BTL] 發射確認 [SHOT_RESULT] launched=true spike=41.0",
        "12-19 13:00:52.050 D/MSFarmer( 1234): [RES] BTL -> RES：極速結算 [STATE] from=IN_COMBAT to=POST_QUEST_RESULTS",
        "12-19 13:01:00.050 D/MSFarmer( 1234): [RES] 通關成功 [RUN_DONE] runs=2 clearSec=22.0 turns=1",
        "12-19 13:01:00.100 D/MSFarmer( 1234): [STOP] 停止 [STATE] from=POST_QUEST_RESULTS to=STOPPED",
    ])

    report = parse_session_logcat(
        log_text=synthetic_log,
        raw_anomalies=["raw_anomalies/raw_003_t2_4P_FALLBACK.png"],
        live_snaps=["live_snaps/anomaly_001_IN_COMBAT_force_resume_combat.png"],
        shots_pulled=["shots/shot_001.jpg", "shots/shot_002.jpg", "shots/shot_003.jpg", "shots/shot_004.jpg"],
    )

    assert report["overview"]["completedRuns"] == 2, report["overview"]
    assert abs(report["overview"]["totalDurationSec"] - 60.1) < 0.2, report["overview"]
    assert report["combatAiming"]["overall"]["totalShots"] == 4, report["combatAiming"]
    assert report["combatAiming"]["overall"]["smartCount"] == 3, report["combatAiming"]
    assert report["combatAiming"]["overall"]["fallbackCount"] == 1, report["combatAiming"]
    assert report["combatAiming"]["overall"]["launchedFalseCount"] == 1, report["combatAiming"]
    assert report["combatAiming"]["overall"]["forceResumeCombatCount"] == 1, report["combatAiming"]
    assert report["combatAiming"]["perSlot"]["4P"]["totalShots"] == 2, report["combatAiming"]["perSlot"]
    assert report["combatAiming"]["perSlot"]["4P"]["smartCount"] == 1, report["combatAiming"]["perSlot"]
    assert report["combatAiming"]["perSlot"]["4P"]["fallbackCount"] == 1, report["combatAiming"]["perSlot"]
    assert report["top3TimeSinks"][0]["state"] == "IN_COMBAT", report["top3TimeSinks"]
    assert report["top3TimeSinks"][1]["state"] == "POST_QUEST_RESULTS", report["top3TimeSinks"]

    with tempfile.TemporaryDirectory() as tmp:
        tmp_dir = Path(tmp) / "session_test"
        tmp_dir.mkdir(parents=True, exist_ok=True)
        md = render_summary_markdown(report, tmp_dir)
        assert "## 2. Per-State Time Breakdown" in md
        assert "## 3. Combat Aiming Scorecard" in md
        assert "raw_003_t2_4P_FALLBACK.png" in md
        assert "anomaly_001_IN_COMBAT_force_resume_combat.png" in md

        # Verify status.json heartbeat schema & transient PAUSED behavior
        st_path = tmp_dir / "status.json"
        hb1 = write_status_heartbeat(st_path, 1, 8, "PAUSED", 5, 1, finished=False, stop_reason=None)
        assert hb1["finished"] is False and hb1["stopReason"] is None
        loaded1 = json.loads(st_path.read_text(encoding="utf-8"))
        assert loaded1["runsDone"] == 1 and loaded1["targetRuns"] == 8 and loaded1["finished"] is False

        # Transient PAUSED (< 120s, stop_on_pause=False) must NOT abort collection
        assert evaluate_stream_stop("PAUSED", has_started=True, stop_on_pause=False, paused_duration_s=15.0) is None
        # Prolonged PAUSED (> 120s) or explicit --stop-on-pause or STOPPED DOES abort cleanly
        assert evaluate_stream_stop("PAUSED", has_started=True, stop_on_pause=False, paused_duration_s=125.0) == "bot_paused_timeout"
        assert evaluate_stream_stop("PAUSED", has_started=True, stop_on_pause=True, paused_duration_s=0.0) == "bot_paused"
        assert evaluate_stream_stop("STOPPED", has_started=True, stop_on_pause=False, paused_duration_s=0.0) == "bot_stopped"

        hb2 = write_status_heartbeat(st_path, 8, 8, "LIBRARY_LIST", 56, 2, finished=True, stop_reason="target_runs_reached")
        assert hb2["finished"] is True and hb2["stopReason"] == "target_runs_reached"

    print("[self-test] PASS: all parser, scorecard, bottleneck, heartbeat & pause assertions passed!", flush=True)
    return 0


def main(argv: Optional[Sequence[str]] = None) -> int:
    parser = argparse.ArgumentParser(description="Automated 5-10 run ADB live sample collector & bottleneck analyzer.")
    parser.add_argument("--target-runs", type=int, default=8, help="Number of completed runs before auto-stop (default: 8).")
    parser.add_argument("--max-minutes", type=float, default=18.0, help="Hard safety timeout in minutes (default: 18).")
    parser.add_argument("--stop-on-pause", action="store_true", help="Stop immediately when bot enters PAUSED (default: wait up to 120s for resume).")
    parser.add_argument("--serial", help="Optional ADB device serial.")
    parser.add_argument("--adb", help="Optional explicit path to adb executable.")
    parser.add_argument("--out-root", default="debug_out/sessions", help="Output root directory (default: debug_out/sessions).")
    parser.add_argument("--self-test", action="store_true", help="Run built-in parser/report unit tests and exit.")
    args = parser.parse_args(argv)

    if args.self_test:
        return run_self_test()
    return run_live_collection(args)


if __name__ == "__main__":
    sys.exit(main())

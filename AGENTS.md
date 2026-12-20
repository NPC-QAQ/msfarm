# Project Agent Instructions (`ms-library-farmer`)

## Autonomous ADB Capture & Calibration Workflow

This project includes two hands-free workflows for capturing real Monster Strike (怪物彈珠) 追憶書庫 screens, cropping UI templates, and building an importable APK profile (`debug_out/auto_calibrated_profile.zip`).

### Option A — Auto-Watch (Recommended: User Plays 1 Run)
When the user says **"start watching"**:
1. Start the change-detecting ADB watcher in the background (or terminal):
   ```bash
   python tools/auto_capture.py --watch --duration 120
   ```
2. Tell the user to play **1 追憶書庫 run** while the watcher captures settled, deduplicated frames into `test_fixtures/raw/cap_001.png`, `cap_002.png`, etc.
3. Once the user says **"done"**:
   - Stop the watcher cleanly (create `test_fixtures/.stop` or stop the background task).
   - Visually inspect all captured PNGs in `test_fixtures/raw/`.
   - Copy the cleanest representative frame for each screen into `test_fixtures/` with descriptive names (e.g., `01_library_list.png`, `02_quest_selected.png`, `03_difficulty_drawer.png`, `04_mode_select.png`, `05_helper_select.png`, `06_confirm_deck.png`, `07_in_combat.png`, `08_clear_result.png`).
   - Delete redundant frames from `test_fixtures/raw/`.
   - Write `test_fixtures/crop_plan.json` based on exact visual button bounds (`{ "<TEMPLATE_ID>": { "source_image": "...", "x": ..., "y": ..., "w": ..., "h": ... } }`).
   - Run the automated template cropper and profile packager:
     ```bash
     python tools/crop_templates.py
     ```
     This generates:
     - `test_fixtures/templates/<TEMPLATE_ID>.png`
     - `test_fixtures/templates/metadata.json` (normalized ROI schema for `TemplateRepository` / `VisionEngine`)
     - `debug_out/auto_calibrated_profile.zip` (importable directly into the APK via `ProfileArchiveManager`)
   - Immediately run the vision replay harness test to verify every template match and slingshot vector in `debug_out/`:
     ```bash
     ./gradlew testDebugUnitTest --tests "*VisionReplayHarnessTest*"
     ```
     *(On Windows PowerShell: `.\gradlew.bat testDebugUnitTest --tests "*VisionReplayHarnessTest*"`)*

### Option B — Full Autopilot (Agent-Driven Step Capture)
**ONLY** if the user explicitly asks to **"autopilot capture"**:
1. First snap the live screen:
   ```bash
   python tools/auto_capture.py --snap debug_out/live_latest.png
   ```
2. **Visually inspect `debug_out/live_latest.png` before EVERY single `adb` tap or swipe** (`--step-tap <x> <y> --snap debug_out/live_latest.png` or `--step-swipe <x1> <y1> <x2> <y2> <ms> --snap debug_out/live_latest.png`).
3. **Strict Safety Rules (NON-NEGOTIABLE):**
   - **NEVER** tap any button containing `寶珠`, `接關`, `回復體力` (with Orbs), or `擴充怪物箱`.
   - If any unfamiliar popup or Orb prompt appears, immediately save a copy to `test_fixtures/` and **stop immediately** to ask the user.
   - Cap autopilot runs to **1 single quest clear (max 25 actions)**.

## Template IDs & Profile Schema Reference

- **Required Core Templates (6):** `LIBRARY_HEADER`, `SOLO_PLAY_BTN`, `HELPER_SCREEN_HEADER`, `START_QUEST_BTN`, `TURN_INDICATOR`, `RESULT_OK_BTN`
- **Efficiency Boosters (6):** `CLEARED_STAMP`, `SELF_HELPER_TAB`, `SS_READY_BADGE`, `STAR5_RESTRICTION_BADGE`, `BATTLE_MENU_BTN`, `RETIRE_QUEST_BTN`
- **Safety Guardrails (6):** `LOW_STAMINA_POPUP`, `USE_STAMINA_MIN_BTN`, `BOX_FULL_POPUP`, `INSUFFICIENT_POINTS_POPUP`, `FRIEND_REQUEST_CANCEL_BTN`, `NETWORK_ERROR_RETRY_BTN`
- **Auxiliary (7):** `CONFIRM_YES_BTN`, `BACK_TO_LIST_BTN`, `DATE_CHANGE_POPUP`, `NO_QUESTS_LEFT`, `CONTINUE_POPUP`, `CLEAR_BANNER`, `DIFFICULTY_BTN`, `DIFFICULTY_DETAIL_BTN`
- **Profile Archive Format:** `debug_out/auto_calibrated_profile.zip` contains `profile.json` (`schemaVersion: 2`) and `templates/<TEMPLATE_ID>.png`, matching `ProfileArchiveManager.importFromZip`.

## 5–10 Run Empirical Sampling & Tuning
When the user says **"collect 5 runs"** (or **8 / 10 runs**):
1. Verify ADB is connected and deploy the latest build (`python tools/adb_dev_loop.py deploy`).
2. Start `python tools/collect_session_samples.py --target-runs <N>` in the terminal and tell the user to set `Max Runs = <N>` in the app and press **Play** on the floating HUD.
3. **Do NOT stop waiting after 5 terminal poll checks while `collect_session_samples.py` is still running (`"finished": false` in `status.json`)!** Poll `<session_dir>/status.json` (e.g., every 20–30 seconds up to `--max-minutes`, or wait for the background task completion notification) until `"finished": true` or `runsDone >= targetRuns`, and only read `session_summary.md` and inspect anomaly images after the collector exits cleanly.
4. Visually inspect the worst `4P`, `FALLBACK`, and `live_snaps/anomaly_*.png` images.
5. Promote any new failure/popup frames from `raw_anomalies/` or `live_snaps/` into `test_fixtures/` so future offline `VisionReplayHarnessTest` runs permanently guard against those regressions.
6. Summarize concrete findings (top latency bottlenecks + aiming failure causes) before proposing code changes.

## Always Deploy Latest APK to All Emulators Rule
- After EVERY verified code, asset, or template update to this project, you MUST build the latest debug APK and deploy it (plus `debug_out/auto_calibrated_profile.zip`) to **all** currently connected ADB emulators via:
  ```bash
  python tools/adb_dev_loop.py --all deploy
  ```
- Print the final per-emulator deployment verification table (serial, screen size, install status, Overlay & Accessibility status).

## GitHub Sync Rule
- After every verified code/template update to this project, commit the changes with a clear message and push to `https://github.com/NPC-QAQ/msfarm.git` (`origin`).

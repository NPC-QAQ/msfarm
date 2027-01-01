package com.msfarmer.library.vision

import com.msfarmer.library.data.ProfileArchiveManager
import com.msfarmer.library.engine.AutomationEngine
import com.msfarmer.library.model.FarmState
import com.msfarmer.library.model.MatchResult
import com.msfarmer.library.model.NormalizedPoint
import com.msfarmer.library.model.NormalizedRect
import com.msfarmer.library.model.TapPointId
import com.msfarmer.library.model.TemplateId
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.Inflater
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

class VisionReplayHarnessTest {

    private fun resolveRepoRoot(): File {
        val cwd = File(System.getProperty("user.dir") ?: ".")
        return if (File(cwd, "test_fixtures").exists()) cwd else cwd.parentFile ?: cwd
    }

    @Test
    fun replayAllCapturedFixturesAndAnnotateDebugOut() {
        val root = resolveRepoRoot()
        val fixturesDir = File(root, "test_fixtures")
        val templatesDir = File(fixturesDir, "templates")
        val debugOutDir = File(root, "debug_out").apply { mkdirs() }

        assumeTrue(
            "test_fixtures/templates/metadata.json not found",
            File(templatesDir, "metadata.json").exists()
        )

        // Verify APK profile zip imports cleanly via ProfileArchiveManager
        val profileZip = File(debugOutDir, "auto_calibrated_profile.zip")
        if (profileZip.exists()) {
            val bundle = profileZip.inputStream().use { ProfileArchiveManager.importFromZip(it) }
            assertTrue("Imported profile zip must contain templates", bundle.templateMetadata.isNotEmpty())
            println("[Replay] Verified profile zip: ${bundle.profileName} (${bundle.templateMetadata.size} templates)")
        }

        val templates = loadTemplates(templatesDir)
        assertTrue("Expected calibrated templates in $templatesDir", templates.isNotEmpty())

        val engine = VisionEngine()
        val combatVision = CombatVision()
        val threshold = 0.85f

        val expectedByScreen: Map<String, Set<TemplateId>> = linkedMapOf(
            "01_library_list.png" to setOf(TemplateId.LIBRARY_HEADER),
            "01_library_grid.png" to setOf(TemplateId.LIBRARY_HEADER),
            "03_difficulty_drawer.png" to setOf(TemplateId.LIBRARY_HEADER, TemplateId.DIFFICULTY_DETAIL_BTN),
            "04_mode_select.png" to setOf(TemplateId.SOLO_PLAY_BTN),
            "05_helper_select.png" to setOf(TemplateId.HELPER_SCREEN_HEADER),
            "05_helper_select_no_search.png" to setOf(TemplateId.HELPER_SCREEN_HEADER),
            "06_confirm_deck.png" to setOf(TemplateId.START_QUEST_BTN),
            "07_in_combat.png" to setOf(TemplateId.IN_BATTLE_ANCHOR, TemplateId.BATTLE_LABEL_ANCHOR, TemplateId.BATTLE_MENU_BTN),
            "08_clear_result.png" to setOf(TemplateId.RESULT_OK_BTN, TemplateId.CLEAR_SUMMARY_OK_LEFT),
            "08_clear_result_with_hud.png" to setOf(TemplateId.CLEAR_SUMMARY_OK_LEFT),
            "08_clear_victory_tip_modal.png" to setOf(
                TemplateId.MODAL_OK_BTN,
                TemplateId.IN_BATTLE_ANCHOR,
                TemplateId.BATTLE_LABEL_ANCHOR,
                TemplateId.BATTLE_MENU_BTN
            ),
            // Live capture where floating HUD covers BATTLE_MENU_BTN: IN_BATTLE_ANCHOR + BATTLE_LABEL_ANCHOR confirm IN_COMBAT
            "09_in_combat_idle_t1.png" to setOf(TemplateId.IN_BATTLE_ANCHOR, TemplateId.BATTLE_LABEL_ANCHOR),
            // Live capture where 1P SS golden glow washes out HP bar: BATTLE_LABEL_ANCHOR still confirms IN_COMBAT!
            "09_in_combat_1p_ss_glow.png" to setOf(TemplateId.BATTLE_LABEL_ANCHOR),
            "10_home_screen.png" to setOf(TemplateId.HOME_ADVENTURE_BTN),
            "11_adventure_hub.png" to setOf(TemplateId.ADVENTURE_LIBRARY_BTN),
            "12_ex_stage_popup.png" to setOf(TemplateId.EXTRA_CHANCE_GIVE_UP_BTN, TemplateId.EXTRA_CHANCE_FINAL_CONFIRM_BTN),
            "13_ex_stage_confirm_give_up.png" to setOf(TemplateId.EXTRA_CHANCE_GIVE_UP_BTN, TemplateId.EXTRA_CHANCE_FINAL_CONFIRM_BTN),
            "14_in_combat_4p_top_wall.png" to setOf(TemplateId.IN_BATTLE_ANCHOR, TemplateId.BATTLE_LABEL_ANCHOR),
            "15_popup_box_full.png" to setOf(TemplateId.BOX_FULL_POPUP),
            "16_popup_low_stamina.png" to setOf(TemplateId.LOW_STAMINA_POPUP, TemplateId.USE_STAMINA_MIN_BTN),
            "17_popup_confirm_yes.png" to setOf(TemplateId.CONFIRM_YES_BTN),
            // STAGE CLEAR banner overlays the battle playfield while bottom HUD anchors are still visible;
            // CLEAR_BANNER has higher priority in inferScreenState() so state resolves to POST_QUEST_RESULTS.
            "18_in_combat_stage_clear_banner.png" to setOf(
                TemplateId.CLEAR_BANNER,
                TemplateId.IN_BATTLE_ANCHOR,
                TemplateId.BATTLE_LABEL_ANCHOR,
                TemplateId.BATTLE_MENU_BTN
            ),
            "23_battle_menu_retire.png" to setOf(
                TemplateId.RETIRE_QUEST_BTN
            ),
            "25_cleared_stamp.png" to setOf(
                TemplateId.LIBRARY_HEADER,
                TemplateId.DIFFICULTY_DETAIL_BTN,
                TemplateId.CLEARED_STAMP
            ),
            "30_golden_bell_menu.png" to setOf(
                TemplateId.LIBRARY_HEADER,
                TemplateId.GOLDEN_BELL_ZERO_PT_OPTION
            ),
            "26_popup_miracle_can.png" to setOf(
                TemplateId.MIRACLE_CAN_POPUP,
                TemplateId.CONFIRM_YES_BTN,
                TemplateId.IN_BATTLE_ANCHOR,
                TemplateId.BATTLE_LABEL_ANCHOR,
                TemplateId.BATTLE_MENU_BTN
            ),
            "27_popup_continue_defeat.png" to setOf(
                TemplateId.CONTINUE_POPUP,
                TemplateId.CONFIRM_YES_BTN,
                TemplateId.IN_BATTLE_ANCHOR,
                TemplateId.BATTLE_LABEL_ANCHOR,
                TemplateId.BATTLE_MENU_BTN
            ),
            "28_popup_continue_can.png" to setOf(
                TemplateId.CONTINUE_CAN_POPUP,
                TemplateId.CONFIRM_YES_BTN,
                TemplateId.IN_BATTLE_ANCHOR,
                TemplateId.BATTLE_LABEL_ANCHOR,
                TemplateId.BATTLE_MENU_BTN
            ),
            "29_popup_stage_tip.png" to setOf(
                TemplateId.STAGE_TIP_POPUP,
                TemplateId.MODAL_OK_BTN,
                TemplateId.IN_BATTLE_ANCHOR,
                TemplateId.BATTLE_LABEL_ANCHOR,
                TemplateId.BATTLE_MENU_BTN
            ),
            "31_popup_insufficient_points.png" to setOf(
                TemplateId.INSUFFICIENT_POINTS_POPUP,
                TemplateId.USE_GOLDEN_BELL_BTN,
                TemplateId.MODAL_OK_BTN
            ),
            "32_popup_ex_final_confirm.png" to setOf(
                TemplateId.EXTRA_CHANCE_GIVE_UP_BTN,
                TemplateId.EXTRA_CHANCE_FINAL_CONFIRM_BTN
            )
        )

        val expectedStateByScreen: Map<String, FarmState> = mapOf(
            "01_library_list.png" to FarmState.LIBRARY_LIST,
            "01_library_grid.png" to FarmState.LIBRARY_LIST,
            "03_difficulty_drawer.png" to FarmState.SELECT_DIFFICULTY,
            "04_mode_select.png" to FarmState.SELECT_MODE,
            "05_helper_select.png" to FarmState.SELECT_HELPER,
            "05_helper_select_no_search.png" to FarmState.SELECT_HELPER,
            "06_confirm_deck.png" to FarmState.CONFIRM_DECK,
            "07_in_combat.png" to FarmState.IN_COMBAT,
            "08_clear_result.png" to FarmState.POST_QUEST_RESULTS,
            "08_clear_result_with_hud.png" to FarmState.POST_QUEST_RESULTS,
            "08_clear_victory_tip_modal.png" to FarmState.POST_QUEST_RESULTS,
            "09_in_combat_idle_t1.png" to FarmState.IN_COMBAT,
            "09_in_combat_1p_ss_glow.png" to FarmState.IN_COMBAT,
            "10_home_screen.png" to FarmState.POST_QUEST_RESULTS,
            "11_adventure_hub.png" to FarmState.POST_QUEST_RESULTS,
            "12_ex_stage_popup.png" to FarmState.POST_QUEST_RESULTS,
            "13_ex_stage_confirm_give_up.png" to FarmState.POST_QUEST_RESULTS,
            "14_in_combat_4p_top_wall.png" to FarmState.IN_COMBAT,
            "18_in_combat_stage_clear_banner.png" to FarmState.POST_QUEST_RESULTS,
            "25_cleared_stamp.png" to FarmState.SELECT_DIFFICULTY,
            "30_golden_bell_menu.png" to FarmState.LIBRARY_LIST,
            "26_popup_miracle_can.png" to FarmState.IN_COMBAT,
            "27_popup_continue_defeat.png" to FarmState.IN_COMBAT,
            "28_popup_continue_can.png" to FarmState.IN_COMBAT,
            "29_popup_stage_tip.png" to FarmState.IN_COMBAT,
            "32_popup_ex_final_confirm.png" to FarmState.POST_QUEST_RESULTS
        )

        // Optional manifest.json mapping fixture filename -> expectedSlot (1..4)
        val manifestSlots = loadManifestExpectedSlots(File(fixturesDir, "manifest.json"))

        val failures = mutableListOf<String>()

        for ((fileName, expectedIds) in expectedByScreen) {
            val fixtureFile = File(fixturesDir, fileName)
            if (!fixtureFile.exists()) continue

            val rawFrame = PurePng.decode(fixtureFile.readBytes())
            val prepared = engine.prepareFrame(rawFrame)
            val results = linkedMapOf<TemplateId, MatchResult>()

            println("\n=== Fixture: $fileName (${rawFrame.width}x${rawFrame.height} -> ${prepared.width}x${prepared.height}) ===")
            for ((tid, tpl) in templates) {
                val res = engine.matchTemplate(prepared, tpl, threshold = threshold)
                results[tid] = res
                val mark = when {
                    res.matched && tid in expectedIds -> "OK   "
                    res.matched && tid !in expectedIds -> "FP!! "
                    !res.matched && tid in expectedIds -> "MISS!"
                    else -> "     "
                }
                println(
                    "  $mark %-24s matched=%-5s score=%.3f ncc=%.3f color=%.3f center=(%.3f,%.3f)"
                        .format(
                            tid.name,
                            res.matched,
                            res.score,
                            res.nccScore,
                            res.colorDistance,
                            res.centerNormX,
                            res.centerNormY
                        )
                )

                if (tid in expectedIds && !res.matched) {
                    failures.add(
                        "$fileName MISSED expected ${tid.name} " +
                            "(score=${"%.3f".format(res.score)}, ncc=${"%.3f".format(res.nccScore)}, color=${"%.3f".format(res.colorDistance)})"
                    )
                }
                if (tid !in expectedIds && res.matched) {
                    failures.add(
                        "$fileName FALSE POSITIVE on ${tid.name} " +
                            "(score=${"%.3f".format(res.score)}, ncc=${"%.3f".format(res.nccScore)}, color=${"%.3f".format(res.colorDistance)})"
                    )
                }
            }

            val inferredState = AutomationEngine.inferScreenState(results)
            val expectedState = expectedStateByScreen[fileName]
            println("  [FSM] inferredState=$inferredState (expected=$expectedState)")
            if (expectedState != null && inferredState != expectedState) {
                failures.add("$fileName predicted state $inferredState, expected $expectedState")
            }

            if (fileName == "16_popup_low_stamina.png") {
                val staminaScore = results[TemplateId.USE_STAMINA_MIN_BTN]?.score ?: 0f
                if (staminaScore < AutomationEngine.STAMINA_MIN_HIGH_CONFIDENCE) {
                    failures.add(
                        "$fileName USE_STAMINA_MIN_BTN score=${"%.3f".format(staminaScore)} < ${AutomationEngine.STAMINA_MIN_HIGH_CONFIDENCE}"
                    )
                }
            }

            if (fileName == "26_popup_miracle_can.png") {
                val taps = mutableListOf<NormalizedPoint>()
                val fakeDispatcher = object : com.msfarmer.library.accessibility.GestureDispatcher {
                    override fun isReady(): Boolean = true
                    override suspend fun tap(point: NormalizedPoint, durationMs: Long): Boolean {
                        taps.add(point); return true
                    }
                    override suspend fun longPress(point: NormalizedPoint, durationMs: Long): Boolean {
                        taps.add(point); return true
                    }
                    override suspend fun swipe(start: NormalizedPoint, end: NormalizedPoint, durationMs: Long): Boolean = true
                    override suspend fun slingshotDrag(start: NormalizedPoint, end: NormalizedPoint, durationMs: Long): Boolean = true
                }
                val miracleEngine = AutomationEngine(
                    frameProvider = { rawFrame },
                    templatesProvider = { templates },
                    settingsProvider = { com.msfarmer.library.model.AppSettings() },
                    tapPointsProvider = { TapPointId.entries.associateWith { it.defaultPoint } },
                    gestureDispatcherProvider = { fakeDispatcher },
                    frameMatcher = com.msfarmer.library.engine.FrameMatcher { _, _, _ -> results.toMap() },
                    logRepository = com.msfarmer.library.data.LogRepository(),
                    onAlert = { _, _ -> },
                    sleeper = { _ -> }
                )
                val stField = AutomationEngine::class.java.getDeclaredField("currentState").apply { isAccessible = true }
                stField.set(miracleEngine, FarmState.IN_COMBAT)
                kotlinx.coroutines.runBlocking { miracleEngine.runSingleTick() }
                val expectedNo = AutomationEngine.MIRACLE_CAN_NO_TAP_POINT
                if (taps.size != 1 || abs(taps[0].x - expectedNo.x) > 0.01f || abs(taps[0].y - expectedNo.y) > 0.01f) {
                    failures.add("$fileName expected exactly 1 tap on NO $expectedNo, got $taps")
                }
            }

            if (fileName == "28_popup_continue_can.png") {
                val taps = mutableListOf<NormalizedPoint>()
                val fakeDispatcher = object : com.msfarmer.library.accessibility.GestureDispatcher {
                    override fun isReady(): Boolean = true
                    override suspend fun tap(point: NormalizedPoint, durationMs: Long): Boolean {
                        taps.add(point); return true
                    }
                    override suspend fun longPress(point: NormalizedPoint, durationMs: Long): Boolean {
                        taps.add(point); return true
                    }
                    override suspend fun swipe(start: NormalizedPoint, end: NormalizedPoint, durationMs: Long): Boolean = true
                    override suspend fun slingshotDrag(start: NormalizedPoint, end: NormalizedPoint, durationMs: Long): Boolean = true
                }
                val engine28 = AutomationEngine(
                    frameProvider = { rawFrame },
                    templatesProvider = { templates },
                    settingsProvider = { com.msfarmer.library.model.AppSettings() },
                    tapPointsProvider = { TapPointId.entries.associateWith { it.defaultPoint } },
                    gestureDispatcherProvider = { fakeDispatcher },
                    frameMatcher = com.msfarmer.library.engine.FrameMatcher { _, _, _ -> results.toMap() },
                    logRepository = com.msfarmer.library.data.LogRepository(),
                    onAlert = { _, _ -> },
                    sleeper = { _ -> }
                )
                val stField = AutomationEngine::class.java.getDeclaredField("currentState").apply { isAccessible = true }
                stField.set(engine28, FarmState.IN_COMBAT)
                kotlinx.coroutines.runBlocking { engine28.runSingleTick() }
                val expectedNo = AutomationEngine.CONTINUE_CAN_NO_TAP_POINT
                if (taps.size != 1 || abs(taps[0].x - expectedNo.x) > 0.01f || abs(taps[0].y - expectedNo.y) > 0.01f) {
                    failures.add("$fileName expected exactly 1 tap on NO $expectedNo, got $taps")
                }
            }

            if (fileName == "29_popup_stage_tip.png") {
                val taps = mutableListOf<NormalizedPoint>()
                val fakeDispatcher = object : com.msfarmer.library.accessibility.GestureDispatcher {
                    override fun isReady(): Boolean = true
                    override suspend fun tap(point: NormalizedPoint, durationMs: Long): Boolean {
                        taps.add(point); return true
                    }
                    override suspend fun longPress(point: NormalizedPoint, durationMs: Long): Boolean {
                        taps.add(point); return true
                    }
                    override suspend fun swipe(start: NormalizedPoint, end: NormalizedPoint, durationMs: Long): Boolean = true
                    override suspend fun slingshotDrag(start: NormalizedPoint, end: NormalizedPoint, durationMs: Long): Boolean = true
                }
                val engine29 = AutomationEngine(
                    frameProvider = { rawFrame },
                    templatesProvider = { templates },
                    settingsProvider = { com.msfarmer.library.model.AppSettings() },
                    tapPointsProvider = { TapPointId.entries.associateWith { it.defaultPoint } },
                    gestureDispatcherProvider = { fakeDispatcher },
                    frameMatcher = com.msfarmer.library.engine.FrameMatcher { _, _, _ -> results.toMap() },
                    logRepository = com.msfarmer.library.data.LogRepository(),
                    onAlert = { _, _ -> },
                    sleeper = { _ -> }
                )
                val stField = AutomationEngine::class.java.getDeclaredField("currentState").apply { isAccessible = true }
                stField.set(engine29, FarmState.IN_COMBAT)
                kotlinx.coroutines.runBlocking { engine29.runSingleTick() }
                val expectedOk = results[TemplateId.MODAL_OK_BTN]?.takeIf { it.matched }
                    ?.let { NormalizedPoint(it.centerNormX, it.centerNormY) }
                    ?: AutomationEngine.STAGE_TIP_OK_TAP_POINT
                if (taps.size != 1 || abs(taps[0].x - expectedOk.x) > 0.01f || abs(taps[0].y - expectedOk.y) > 0.01f) {
                    failures.add("$fileName expected exactly 1 tap on OK $expectedOk, got $taps")
                }
                if (engine29.snapshot.value.state != FarmState.IN_COMBAT) {
                    failures.add("$fileName expected to stay in IN_COMBAT, got ${engine29.snapshot.value.state}")
                }
            }

            if (fileName == "27_popup_continue_defeat.png") {
                val continueScore = results[TemplateId.CONTINUE_POPUP]?.score ?: 0f
                val confirmYesMatch = results[TemplateId.CONFIRM_YES_BTN]
                val confirmYesScore = confirmYesMatch?.score ?: 0f
                if (continueScore < 0.88f) {
                    failures.add("$fileName CONTINUE_POPUP score=${"%.3f".format(continueScore)} < 0.880")
                }
                if (confirmYesScore < 0.88f) {
                    failures.add("$fileName CONFIRM_YES_BTN score=${"%.3f".format(confirmYesScore)} < 0.880")
                }
                val taps = mutableListOf<NormalizedPoint>()
                val fakeDispatcher = object : com.msfarmer.library.accessibility.GestureDispatcher {
                    override fun isReady(): Boolean = true
                    override suspend fun tap(point: NormalizedPoint, durationMs: Long): Boolean {
                        taps.add(point); return true
                    }
                    override suspend fun longPress(point: NormalizedPoint, durationMs: Long): Boolean {
                        taps.add(point); return true
                    }
                    override suspend fun swipe(start: NormalizedPoint, end: NormalizedPoint, durationMs: Long): Boolean = true
                    override suspend fun slingshotDrag(start: NormalizedPoint, end: NormalizedPoint, durationMs: Long): Boolean = true
                }
                val defeatEngine = AutomationEngine(
                    frameProvider = { rawFrame },
                    templatesProvider = { templates },
                    settingsProvider = { com.msfarmer.library.model.AppSettings() },
                    tapPointsProvider = { TapPointId.entries.associateWith { it.defaultPoint } },
                    gestureDispatcherProvider = { fakeDispatcher },
                    frameMatcher = com.msfarmer.library.engine.FrameMatcher { _, _, _ -> results.toMap() },
                    logRepository = com.msfarmer.library.data.LogRepository(),
                    onAlert = { _, _ -> },
                    sleeper = { _ -> }
                )
                val stField = AutomationEngine::class.java.getDeclaredField("currentState").apply { isAccessible = true }
                stField.set(defeatEngine, FarmState.IN_COMBAT)
                kotlinx.coroutines.runBlocking { defeatEngine.runSingleTick() }
                if (confirmYesMatch == null || taps.size != 1 ||
                    abs(taps[0].x - confirmYesMatch.centerNormX) > 0.01f ||
                    abs(taps[0].y - confirmYesMatch.centerNormY) > 0.01f
                ) {
                    failures.add("$fileName expected exactly 1 tap on CONFIRM_YES_BTN (${confirmYesMatch?.centerNormX},${confirmYesMatch?.centerNormY}), got $taps")
                }
            }

            if (fileName == "15_popup_box_full.png") {
                // Verify AutomationEngine immediately pauses with ZERO taps when BOX_FULL_POPUP matches!
                val tapCount = java.util.concurrent.atomic.AtomicInteger(0)
                val alerts = mutableListOf<Pair<String, String>>()
                val fakeDispatcher = object : com.msfarmer.library.accessibility.GestureDispatcher {
                    override fun isReady(): Boolean = true
                    override suspend fun tap(point: NormalizedPoint, durationMs: Long): Boolean {
                        tapCount.incrementAndGet(); return true
                    }
                    override suspend fun longPress(point: NormalizedPoint, durationMs: Long): Boolean {
                        tapCount.incrementAndGet(); return true
                    }
                    override suspend fun swipe(start: NormalizedPoint, end: NormalizedPoint, durationMs: Long): Boolean {
                        tapCount.incrementAndGet(); return true
                    }
                    override suspend fun slingshotDrag(start: NormalizedPoint, end: NormalizedPoint, durationMs: Long): Boolean {
                        tapCount.incrementAndGet(); return true
                    }
                }
                val boxEngine = AutomationEngine(
                    frameProvider = { rawFrame },
                    templatesProvider = { templates },
                    settingsProvider = { com.msfarmer.library.model.AppSettings() },
                    tapPointsProvider = { TapPointId.entries.associateWith { it.defaultPoint } },
                    gestureDispatcherProvider = { fakeDispatcher },
                    frameMatcher = com.msfarmer.library.engine.FrameMatcher { _, _, _ -> results.toMap() },
                    logRepository = com.msfarmer.library.data.LogRepository(),
                    onAlert = { t, m -> alerts.add(t to m) },
                    sleeper = { _ -> }
                )
                val stField = AutomationEngine::class.java.getDeclaredField("currentState").apply { isAccessible = true }
                stField.set(boxEngine, FarmState.LIBRARY_LIST)
                kotlinx.coroutines.runBlocking { boxEngine.runSingleTick() }
                if (!boxEngine.snapshot.value.isPaused || tapCount.get() != 0 || alerts.none { it.second.contains("怪物箱已滿") }) {
                    failures.add(
                        "$fileName expected immediate pauseWithAlert and 0 taps, got isPaused=${boxEngine.snapshot.value.isPaused} taps=${tapCount.get()} alerts=$alerts"
                    )
                }
            }

            if (fileName == "01_library_grid.png") {
                for (row in 0 until AutomationEngine.GRID_5COL_ROWS) {
                    for (col in 0 until AutomationEngine.GRID_5COL_COUNT) {
                        val rect = AutomationEngine.gridQuestTileRect(col, row)
                        val stats = com.msfarmer.library.vision.PerceptualHash.computeTileStats(rawFrame, rect)
                        if (!AutomationEngine.isValidQuestTile(stats)) {
                            failures.add(
                                "$fileName grid tile (row=$row, col=$col) failed isValidQuestTile " +
                                    "(std=${"%.1f".format(stats.lumaStdDev)}, chroma=${"%.1f".format(stats.meanChroma)})"
                            )
                        }
                    }
                }
                for ((headerLabel, headerY) in listOf("黎絕" to 0.458f, "轟絕" to 0.724f)) {
                    for (col in 0 until AutomationEngine.GRID_5COL_COUNT) {
                        val tap = AutomationEngine.gridQuestTapPoint(col, 0)
                        val headerRect = NormalizedRect(
                            left = (tap.x - AutomationEngine.GRID_5COL_TILE_HALF_W).coerceIn(0f, 1f),
                            top = (headerY - AutomationEngine.GRID_5COL_TILE_HALF_H).coerceIn(0f, 1f),
                            right = (tap.x + AutomationEngine.GRID_5COL_TILE_HALF_W).coerceIn(0f, 1f),
                            bottom = (headerY + AutomationEngine.GRID_5COL_TILE_HALF_H).coerceIn(0f, 1f)
                        )
                        val stats = com.msfarmer.library.vision.PerceptualHash.computeTileStats(rawFrame, headerRect)
                        if (AutomationEngine.isValidQuestTile(stats)) {
                            failures.add(
                                "$fileName $headerLabel header col=$col should be rejected by isValidQuestTile " +
                                    "(std=${"%.1f".format(stats.lumaStdDev)}, chroma=${"%.1f".format(stats.meanChroma)})"
                            )
                        }
                    }
                }
            }

            var difficultyRows: List<MatchResult> = emptyList()
            if (fileName == "03_difficulty_drawer.png") {
                val detailTpl = templates[TemplateId.DIFFICULTY_DETAIL_BTN]
                if (detailTpl != null) {
                    difficultyRows = engine.findAllVerticalMatches(prepared, detailTpl, threshold = threshold)
                    println("  [DifficultyRows] found ${difficultyRows.size} rows: " +
                        difficultyRows.joinToString { "(y=${"%.3f".format(it.centerNormY)}, s=${"%.2f".format(it.score)})" })
                    if (difficultyRows.size < 3) {
                        failures.add("$fileName expected >= 3 difficulty rows via DIFFICULTY_DETAIL_BTN, found ${difficultyRows.size}")
                    }
                }
            }

            var activeSlot: Int? = null
            var allyAim: AllyAimResult? = null
            var dragVec: SlingshotDragVector? = null

            if (fileName.contains("combat")) {
                val expectedSlot1Based = manifestSlots[fileName] ?: 1
                val expectedSlotIdx = (expectedSlot1Based - 1).coerceIn(0, 3)
                activeSlot = combatVision.detectActivePortraitSlot(
                    frame = prepared,
                    previousFrame = null,
                    expectedSlotIndex = expectedSlotIdx
                )
                allyAim = combatVision.computeAllyAim(prepared, expectedSlotIndex = expectedSlotIdx)
                println("  [CombatVision] expectedSlot=${expectedSlot1Based}P -> activePortraitSlot=${activeSlot + 1}P")
                if (activeSlot != expectedSlotIdx) {
                    failures.add("$fileName expected SLOT ${expectedSlot1Based}P, got ${activeSlot + 1}P")
                }
                if (allyAim != null) {
                    dragVec = combatVision.buildSafeSlingshotForUnitVector(
                        ux = allyAim.launchUx,
                        uy = allyAim.launchUy,
                        screenWidth = prepared.width,
                        screenHeight = prepared.height,
                        startX = 0.50f,
                        startY = 0.52f,
                        pullHeightFraction = CombatVision.DEFAULT_PULL_HEIGHT_FRACTION
                    )
                    if (fileName == "07_in_combat.png") {
                        val distTo4P = kotlin.math.hypot(
                            (allyAim.targetAlly.x - 0.80f).toDouble(),
                            (allyAim.targetAlly.y - 0.65f).toDouble()
                        )
                        if (distTo4P > 0.08 || allyAim.launchAngleDeg !in 0.0..15.0) {
                            failures.add(
                                "$fileName expected 1P->4P near (0.80,0.65) with angle 0..15, got target=(%.3f,%.3f) angle=%.1f"
                                    .format(allyAim.targetAlly.x, allyAim.targetAlly.y, allyAim.launchAngleDeg)
                            )
                        }
                    }
                    if (fileName == "14_in_combat_4p_top_wall.png") {
                        // Verify top-wall 4th (y ~ 0.10..0.17) is detected and aims straight at a 1P..3P ally
                        val aim4P = combatVision.computeAllyAim(rawFrame, expectedSlotIndex = 3)
                        if (aim4P == null) {
                            failures.add("$fileName computeAllyAim(4P) returned null")
                        } else {
                            val distFromTopLeft = kotlin.math.hypot(
                                (aim4P.activeUnit.x - 0.08f).toDouble(),
                                (aim4P.activeUnit.y - 0.15f).toDouble()
                            )
                            if (distFromTopLeft > 0.08) {
                                failures.add(
                                    "$fileName expected 4P active near top-left (0.08,0.15), got (%.3f,%.3f)"
                                        .format(aim4P.activeUnit.x, aim4P.activeUnit.y)
                                )
                            }
                        }
                    }
                    if (fileName == "09_in_combat_1p_ss_glow.png") {
                        // Verify 1st -> 4th targeting at BOTH 360x640 (prepared) and 540x960 (rawFrame)
                        for ((label, img) in listOf("360x640" to prepared, "540x960" to rawFrame)) {
                            val checkAim = combatVision.computeAllyAim(img, expectedSlotIndex = 0)
                            if (checkAim == null) {
                                failures.add("$fileName ($label) computeAllyAim(1P) returned null")
                            } else {
                                val distTo4P = kotlin.math.hypot(
                                    (checkAim.targetAlly.x - 0.69f).toDouble(),
                                    (checkAim.targetAlly.y - 0.38f).toDouble()
                                )
                                val angOk = checkAim.launchAngleDeg in 0.0..10.0 || checkAim.launchAngleDeg in 350.0..360.0
                                if (distTo4P > 0.07 || !angOk) {
                                    failures.add(
                                        "$fileName ($label) expected 1P->4P near (0.69,0.38) with angle 0..10/350..360, got target=(%.3f,%.3f) angle=%.1f"
                                            .format(checkAim.targetAlly.x, checkAim.targetAlly.y, checkAim.launchAngleDeg)
                                    )
                                }
                            }

                            // Verify 4P's turn (expectedSlotIndex = 3) deterministically targets a 1P..3P
                            // teammate dead straight (< 1.0 deg error off true pixel vector, NO 3.5/12 deg tilt!)
                            val aim4P = combatVision.computeAllyAim(img, expectedSlotIndex = 3)
                            val aim4PRepeat = combatVision.computeAllyAim(img, expectedSlotIndex = 3)
                            if (aim4P == null || aim4PRepeat == null) {
                                failures.add("$fileName ($label) computeAllyAim(4P) returned null")
                            } else {
                                if (aim4P.targetAlly != aim4PRepeat.targetAlly) {
                                    failures.add("$fileName ($label) 4P aiming must be deterministic, got ${aim4P.targetAlly} vs ${aim4PRepeat.targetAlly}")
                                }
                                val rawDxPx = (aim4P.targetAlly.x - aim4P.activeUnit.x).toDouble() * img.width
                                val rawDyPx = (aim4P.targetAlly.y - aim4P.activeUnit.y).toDouble() * img.height
                                var trueDeg = atan2(-rawDyPx, rawDxPx) * 180.0 / Math.PI
                                if (trueDeg < 0.0) trueDeg += 360.0
                                var errDeg = abs(aim4P.launchAngleDeg - trueDeg)
                                if (errDeg > 180.0) errDeg = 360.0 - errDeg
                                println(
                                    "  [CombatVision 4P $label] active=(%.3f,%.3f) -> target=(%.3f,%.3f) launch=%.2f true=%.2f err=%.3f"
                                        .format(
                                            aim4P.activeUnit.x,
                                            aim4P.activeUnit.y,
                                            aim4P.targetAlly.x,
                                            aim4P.targetAlly.y,
                                            aim4P.launchAngleDeg,
                                            trueDeg,
                                            errDeg
                                        )
                                )
                                if (errDeg >= 1.0) {
                                    failures.add(
                                        "$fileName ($label) 4P direct aim deflected by %.2f deg (must be < 1.0 deg, no wall-bounce tilt)"
                                            .format(errDeg)
                                    )
                                }
                            }
                        }
                        // Simulate occluded 1P badge on real frame: computeAllyAim must return null
                        // instead of falling through to detectGlowAndChromaAim!
                        val occludedPixels = rawFrame.pixels.copyOf()
                        for (oy in 305..360) {
                            val rowOff = oy * rawFrame.width
                            for (ox in 15..75) {
                                occludedPixels[rowOff + ox] = 0xFF282C34.toInt()
                            }
                        }
                        val occludedFrame = RgbImage(rawFrame.width, rawFrame.height, occludedPixels)
                        val occludedAim = combatVision.computeAllyAim(occludedFrame, expectedSlotIndex = 0)
                        if (occludedAim != null) {
                            failures.add(
                                "$fileName occluded 1P badge must return null (no glow fallback), got $occludedAim"
                            )
                        }
                    }
                    if (fileName == "09_in_combat_idle_t1.png") {
                        // Verify 4th's badge trims halo sparkles cleanly (score >= 0.70 vs DEFAULT_BADGE_GLYPHS[3])
                        // and does NOT corrupt cachedBadgeGlyphs[3].
                        val freshCv = CombatVision()
                        val badges = freshCv.detectConnectedBadgeComponents(rawFrame)
                            .sortedBy { it.ballNormX }
                        val fourthBadge = badges.lastOrNull()
                        if (fourthBadge == null || badges.size < 4) {
                            failures.add("$fileName expected 4 badges for 4th trim check, got ${badges.size}")
                        } else {
                            val scoreVsDefault = freshCv.scoreBadgeGlyph(fourthBadge.glyph, freshCv.defaultBadgeGlyph(3))
                            println(
                                "  [BadgeTrim 4th] widthNorm=%.3f (px=%.1f) scoreVsDefault=%.3f"
                                    .format(fourthBadge.widthNorm, fourthBadge.widthNorm * rawFrame.width, scoreVsDefault)
                            )
                            if (scoreVsDefault < 0.70f) {
                                failures.add(
                                    "$fileName 4th badge halo trim score=%.3f < 0.70 vs DEFAULT_BADGE_GLYPHS[3]"
                                        .format(scoreVsDefault)
                                )
                            }
                            freshCv.computeAllyAim(rawFrame, expectedSlotIndex = 0)
                            val cacheScore = freshCv.scoreBadgeGlyph(freshCv.cachedBadgeGlyph(3), freshCv.defaultBadgeGlyph(3))
                            if (cacheScore < 0.72f) {
                                failures.add(
                                    "$fileName cachedBadgeGlyphs[3] was corrupted (score=%.3f < 0.72 vs default)"
                                        .format(cacheScore)
                                )
                            }
                        }
                    }
                    println(
                        "  [CombatVision] active=(%.3f,%.3f) -> targetAlly=(%.3f,%.3f) launchAngle=%.1f deg conf=%.3f drag=(%.3f,%.3f)->(%.3f,%.3f)"
                            .format(
                                allyAim.activeUnit.x,
                                allyAim.activeUnit.y,
                                allyAim.targetAlly.x,
                                allyAim.targetAlly.y,
                                allyAim.launchAngleDeg,
                                allyAim.confidence,
                                dragVec.start.x,
                                dragVec.start.y,
                                dragVec.end.x,
                                dragVec.end.y
                            )
                    )
                } else {
                    println("  [CombatVision] allyAim=NULL")
                    failures.add("$fileName CombatVision.computeAllyAim returned null")
                }
            }

            val outPng = File(debugOutDir, "replay_$fileName")
            val annotated = renderAnnotatedFixture(
                fileName = fileName,
                rawFrame = rawFrame,
                templates = templates,
                results = results,
                expectedIds = expectedIds,
                inferredState = inferredState,
                difficultyRows = difficultyRows,
                combatVision = combatVision,
                activeSlot = activeSlot,
                allyAim = allyAim,
                dragVec = dragVec
            )
            outPng.writeBytes(PurePng.encode(annotated))
            println("  -> Annotated PNG saved: ${outPng.absolutePath}")
        }

        // Verify live idle combat pair settles below STILL_DELTA_THRESHOLD (6.0) despite sprite breathing/sparkles
        val idle1File = File(fixturesDir, "09_in_combat_idle_t1.png")
        val idle2File = File(fixturesDir, "09_in_combat_idle_t2.png")
        if (idle1File.exists() && idle2File.exists()) {
            val raw2 = PurePng.decode(idle2File.readBytes())
            val f1 = engine.prepareFrame(PurePng.decode(idle1File.readBytes()))
            val f2 = engine.prepareFrame(raw2)
            val idleDelta = combatVision.computePlayfieldMotionDelta(f1, f2)
            println("\n[Settlement] Live idle 300ms block-mean playfield delta = ${"%.2f".format(idleDelta)} (threshold < ${CombatVision.STILL_DELTA_THRESHOLD})")
            if (idleDelta >= CombatVision.STILL_DELTA_THRESHOLD) {
                failures.add("Live idle combat pair delta=${"%.2f".format(idleDelta)} >= ${CombatVision.STILL_DELTA_THRESHOLD}")
            }
            val t2Badges = combatVision.detectConnectedBadgeComponents(raw2)
            if (t2Badges.size < 4) {
                failures.add("09_in_combat_idle_t2.png expected 4 connected badges, got ${t2Badges.size}")
            }
        }

        assertTrue(
            "VisionReplayHarnessTest failures:\n" + failures.joinToString("\n"),
            failures.isEmpty()
        )
    }

    private fun loadManifestExpectedSlots(manifestFile: File): Map<String, Int> {
        if (!manifestFile.exists()) return emptyMap()
        return runCatching {
            val root = JSONObject(manifestFile.readText())
            val out = mutableMapOf<String, Int>()
            for (key in root.keys()) {
                val entry = root.optJSONObject(key)
                if (entry != null && entry.has("expectedSlot")) {
                    out[key] = entry.optInt("expectedSlot", 1).coerceIn(1, 4)
                } else if (root.optInt(key, -1) in 1..4) {
                    out[key] = root.optInt(key, 1)
                }
            }
            out
        }.getOrDefault(emptyMap())
    }

    private fun loadTemplates(templatesDir: File): Map<TemplateId, VisionTemplate> {
        val metaFile = File(templatesDir, "metadata.json")
        if (!metaFile.exists()) return emptyMap()
        val root = JSONObject(metaFile.readText())
        val out = linkedMapOf<TemplateId, VisionTemplate>()
        for (id in TemplateId.entries) {
            val obj = root.optJSONObject(id.name) ?: continue
            val pngFile = File(templatesDir, "${id.name}.png")
            if (!pngFile.exists()) continue
            val roi = NormalizedRect(
                left = obj.optDouble("left", 0.0).toFloat(),
                top = obj.optDouble("top", 0.0).toFloat(),
                right = obj.optDouble("right", 0.0).toFloat(),
                bottom = obj.optDouble("bottom", 0.0).toFloat()
            )
            if (!roi.isValid()) continue
            out[id] = VisionTemplate(
                id = id,
                image = PurePng.decode(pngFile.readBytes()),
                roi = roi,
                sourceWidth = obj.optInt("sourceWidth", 540),
                sourceHeight = obj.optInt("sourceHeight", 960)
            )
        }
        return out
    }

    private fun renderAnnotatedFixture(
        fileName: String,
        rawFrame: RgbImage,
        templates: Map<TemplateId, VisionTemplate>,
        results: Map<TemplateId, MatchResult>,
        expectedIds: Set<TemplateId>,
        inferredState: FarmState?,
        difficultyRows: List<MatchResult>,
        combatVision: CombatVision,
        activeSlot: Int?,
        allyAim: AllyAimResult?,
        dragVec: SlingshotDragVector?
    ): RgbImage {
        val w = rawFrame.width
        val h = rawFrame.height
        val canvas = RgbImage(w, h, rawFrame.pixels.copyOf())

        val green = 0xFF00E65A.toInt()
        val red = 0xFFFF2828.toInt()
        val yellow = 0xFFFFD000.toInt()
        val cyan = 0xFF00F0FF.toInt()
        val magenta = 0xFFFF3CDC.toInt()
        val orange = 0xFFFF8C00.toInt()
        val gray = 0xFFAAAAAA.toInt()

        if (inferredState != null && activeSlot == null) {
            PixelDraw.textBox(canvas, "STATE ${inferredState.name}", 8, 8, cyan)
        }

        // Draw widened RESULT_OK_BTN search ROI on clear result screen
        if (fileName == "08_clear_result.png") {
            val okRoi = TemplateId.RESULT_OK_BTN.defaultRoi
            PixelDraw.rect(
                canvas,
                (okRoi.left * w).roundToInt(),
                (okRoi.top * h).roundToInt(),
                (okRoi.width * w).roundToInt(),
                (okRoi.height * h).roundToInt(),
                cyan,
                thickness = 2
            )
            PixelDraw.textBox(canvas, "OK SEARCH ROI", (okRoi.left * w).roundToInt() + 4, (okRoi.top * h).roundToInt() + 4, cyan)
        }

        // Draw GRID_5COL active quest tile boxes (Row 1 & Row 2) & Col0 tap crosshair on library screen
        if (fileName == "01_library_list.png" || fileName == "01_library_grid.png") {
            for (row in 0 until AutomationEngine.GRID_5COL_ROWS) {
                for (col in 0 until AutomationEngine.GRID_5COL_COUNT) {
                    val tile = AutomationEngine.gridQuestTileRect(col, row)
                    PixelDraw.rect(
                        canvas,
                        (tile.left * w).roundToInt(),
                        (tile.top * h).roundToInt(),
                        (tile.width * w).roundToInt(),
                        (tile.height * h).roundToInt(),
                        if (row == 0 && col == 0) cyan else yellow,
                        thickness = if (row == 0 && col == 0) 3 else 1
                    )
                }
            }
            val tile0 = AutomationEngine.gridQuestTileRect(0, 0)
            val tap = AutomationEngine.gridQuestTapPoint(0, 0)
            val tx = (tap.x * w).roundToInt()
            val ty = (tap.y * h).roundToInt()
            PixelDraw.line(canvas, tx - 14, ty, tx + 14, ty, green, thickness = 3)
            PixelDraw.line(canvas, tx, ty - 14, tx, ty + 14, green, thickness = 3)
            PixelDraw.textBox(canvas, "GRID R0C0 TAP", tx - 10, (tile0.top * h).roundToInt() - 22, green)
        }

        // Draw all matched difficulty rows + safe tap crosshair on difficulty drawer
        if (difficultyRows.isNotEmpty()) {
            val detailTpl = templates[TemplateId.DIFFICULTY_DETAIL_BTN]
            val bw = ((detailTpl?.roi?.width ?: 0.11f) * w).roundToInt()
            val bh = ((detailTpl?.roi?.height ?: 0.06f) * h).roundToInt()
            difficultyRows.forEachIndexed { idx, row ->
                val cx = (row.centerNormX * w).roundToInt()
                val cy = (row.centerNormY * h).roundToInt()
                PixelDraw.rect(canvas, cx - bw / 2, cy - bh / 2, bw, bh, green, thickness = 3)
                val tapX = (AutomationEngine.DIFFICULTY_BAR_SAFE_TAP_X * w).roundToInt()
                val crossColor = if (idx == 0) green else yellow
                PixelDraw.line(canvas, tapX - 12, cy, tapX + 12, cy, crossColor, thickness = 3)
                PixelDraw.line(canvas, tapX, cy - 12, tapX, cy + 12, crossColor, thickness = 3)
                val tag = if (idx == 0) "TOP TAP ${"%.2f".format(row.score)}" else "ROW${idx + 1} ${"%.2f".format(row.score)}"
                PixelDraw.textBox(canvas, tag, tapX + 16, cy - 10, crossColor)
            }
        }

        // Draw safe self-helper tap crosshair on helper select screen
        if (fileName == "05_helper_select.png") {
            val helperTap = TapPointId.HELPER_FIRST_SLOT.defaultPoint
            val hx = (helperTap.x * w).roundToInt()
            val hy = (helperTap.y * h).roundToInt()
            PixelDraw.circle(canvas, hx, hy, 18, green, thickness = 3)
            PixelDraw.line(canvas, hx - 16, hy, hx + 16, hy, green, thickness = 3)
            PixelDraw.line(canvas, hx, hy - 16, hx, hy + 16, green, thickness = 3)
            PixelDraw.textBox(canvas, "HELPER TAP 0.40 0.55", (hx - 60).coerceAtLeast(4), hy - 38, green)
        }

        for ((tid, res) in results) {
            val tpl = templates[tid] ?: continue
            val isExpected = tid in expectedIds
            if (!res.matched && !isExpected) continue

            val bw = (tpl.roi.width * w).roundToInt()
            val bh = (tpl.roi.height * h).roundToInt()
            val cx = (res.centerNormX * w).roundToInt()
            val cy = (res.centerNormY * h).roundToInt()
            val bx = cx - bw / 2
            val by = cy - bh / 2

            val color = when {
                res.matched && isExpected -> green
                res.matched && !isExpected -> red
                else -> yellow
            }
            PixelDraw.rect(canvas, bx, by, bw, bh, color, thickness = 3)
            PixelDraw.line(canvas, cx - 8, cy, cx + 8, cy, color, thickness = 2)
            PixelDraw.line(canvas, cx, cy - 8, cx, cy + 8, color, thickness = 2)
            val displayName = if (tid == TemplateId.IN_BATTLE_ANCHOR) "IN_BATTLE_ANCHOR" else tid.name
            val label = "$displayName ${"%.2f".format(res.score)}"
            PixelDraw.textBox(canvas, label, bx.coerceIn(4, w - 220), (by - 18).coerceAtLeast(4), color)
        }

        if (activeSlot != null) {
            val pf = CombatVision.PLAYFIELD_ROI
            PixelDraw.rect(
                canvas,
                (pf.left * w).roundToInt(),
                (pf.top * h).roundToInt(),
                (pf.width * w).roundToInt(),
                (pf.height * h).roundToInt(),
                cyan,
                thickness = 2
            )
            for (slot in 0 until 4) {
                val r = combatVision.portraitSlotRect(slot)
                PixelDraw.rect(
                    canvas,
                    (r.left * w).roundToInt(),
                    (r.top * h).roundToInt(),
                    (r.width * w).roundToInt(),
                    (r.height * h).roundToInt(),
                    if (slot == activeSlot) yellow else gray,
                    thickness = if (slot == activeSlot) 4 else 1
                )
            }
            PixelDraw.textBox(canvas, "SLOT ${activeSlot + 1}P", 8, 8, yellow)
        }

        if (allyAim != null) {
            val ax = (allyAim.activeUnit.x * w).roundToInt()
            val ay = (allyAim.activeUnit.y * h).roundToInt()
            val tx = (allyAim.targetAlly.x * w).roundToInt()
            val ty = (allyAim.targetAlly.y * h).roundToInt()

            PixelDraw.circle(canvas, ax, ay, 20, cyan, thickness = 3)
            PixelDraw.textBox(canvas, "ACTIVE", (ax - 24).coerceIn(4, w - 80), (ay - 36).coerceAtLeast(4), cyan)

            PixelDraw.circle(canvas, tx, ty, 20, magenta, thickness = 3)
            PixelDraw.textBox(canvas, "ALLY", (tx - 18).coerceIn(4, w - 80), (ty - 36).coerceAtLeast(4), magenta)

            // Draw the actual guarded launch ray (so the angle tilt is clearly visible on the overlay!)
            val rayLen = kotlin.math.hypot((tx - ax).toDouble(), (ty - ay).toDouble()).coerceAtLeast(120.0)
            val rad = allyAim.launchAngleDeg * Math.PI / 180.0
            val lx = (ax + cos(rad) * rayLen).roundToInt().coerceIn(4, w - 4)
            val ly = (ay - sin(rad) * rayLen).roundToInt().coerceIn(4, h - 4)
            PixelDraw.arrow(canvas, ax, ay, lx, ly, green, thickness = 4)
            PixelDraw.textBox(
                canvas,
                "AIM ${"%.1f".format(allyAim.launchAngleDeg)}DEG C=${"%.2f".format(allyAim.confidence)}",
                8,
                28,
                green
            )
        }

        if (dragVec != null) {
            val sx = (dragVec.start.x * w).roundToInt()
            val sy = (dragVec.start.y * h).roundToInt()
            val ex = (dragVec.end.x * w).roundToInt()
            val ey = (dragVec.end.y * h).roundToInt()
            PixelDraw.arrow(canvas, sx, sy, ex, ey, orange, thickness = 4)
            PixelDraw.textBox(canvas, "PULL", (ex - 16).coerceIn(4, w - 60), (ey + 8).coerceAtMost(h - 20), orange)
        }

        return canvas
    }
}

private object PurePng {
    private val SIG = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)

    fun decode(bytes: ByteArray): RgbImage {
        val dis = DataInputStream(bytes.inputStream())
        val sig = ByteArray(8)
        dis.readFully(sig)
        require(sig.contentEquals(SIG)) { "Invalid PNG signature" }

        var w = 0
        var h = 0
        var bitDepth = 0
        var colorType = 0
        val idat = ByteArrayOutputStream()

        while (dis.available() >= 8) {
            val len = dis.readInt()
            val typeBytes = ByteArray(4)
            dis.readFully(typeBytes)
            val type = String(typeBytes, Charsets.US_ASCII)
            val data = ByteArray(len)
            dis.readFully(data)
            dis.readInt() // CRC
            when (type) {
                "IHDR" -> {
                    val hdr = DataInputStream(data.inputStream())
                    w = hdr.readInt()
                    h = hdr.readInt()
                    bitDepth = hdr.readUnsignedByte()
                    colorType = hdr.readUnsignedByte()
                }
                "IDAT" -> idat.write(data)
                "IEND" -> break
            }
        }
        require(bitDepth == 8 && (colorType == 2 || colorType == 6)) {
            "Unsupported PNG format (bitDepth=$bitDepth, colorType=$colorType)"
        }

        val bpp = if (colorType == 6) 4 else 3
        val stride = w * bpp
        val inflater = Inflater()
        val rawCompressed = idat.toByteArray()
        inflater.setInput(rawCompressed)
        val out = ByteArrayOutputStream(h * (stride + 1))
        val buf = ByteArray(8192)
        while (!inflater.finished()) {
            val n = inflater.inflate(buf)
            if (n == 0 && inflater.needsInput()) break
            out.write(buf, 0, n)
        }
        inflater.end()
        val decompressed = out.toByteArray()

        val recon = ByteArray(h * stride)
        var src = 0
        for (y in 0 until h) {
            val filt = decompressed[src++].toInt() and 0xFF
            val row = y * stride
            val prev = (y - 1) * stride
            for (x in 0 until stride) {
                val raw = decompressed[src + x].toInt() and 0xFF
                val a = if (x >= bpp) recon[row + x - bpp].toInt() and 0xFF else 0
                val b = if (y > 0) recon[prev + x].toInt() and 0xFF else 0
                val c = if (x >= bpp && y > 0) recon[prev + x - bpp].toInt() and 0xFF else 0
                val v = when (filt) {
                    0 -> raw
                    1 -> (raw + a) and 0xFF
                    2 -> (raw + b) and 0xFF
                    3 -> (raw + ((a + b) ushr 1)) and 0xFF
                    4 -> (raw + paeth(a, b, c)) and 0xFF
                    else -> error("Unknown PNG filter $filt")
                }
                recon[row + x] = v.toByte()
            }
            src += stride
        }

        val pixels = IntArray(w * h)
        var pi = 0
        var ri = 0
        while (pi < pixels.size) {
            val r = recon[ri].toInt() and 0xFF
            val g = recon[ri + 1].toInt() and 0xFF
            val b = recon[ri + 2].toInt() and 0xFF
            pixels[pi++] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            ri += bpp
        }
        return RgbImage(w, h, pixels)
    }

    fun encode(img: RgbImage): ByteArray {
        val w = img.width
        val h = img.height
        val raw = ByteArray(h * (1 + w * 3))
        var dst = 0
        for (y in 0 until h) {
            raw[dst++] = 0
            val rowOff = y * w
            for (x in 0 until w) {
                val p = img.pixels[rowOff + x]
                raw[dst++] = ((p ushr 16) and 0xFF).toByte()
                raw[dst++] = ((p ushr 8) and 0xFF).toByte()
                raw[dst++] = (p and 0xFF).toByte()
            }
        }

        val deflater = Deflater(6)
        deflater.setInput(raw)
        deflater.finish()
        val idat = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (!deflater.finished()) {
            val n = deflater.deflate(buf)
            if (n > 0) idat.write(buf, 0, n)
        }
        deflater.end()

        val baos = ByteArrayOutputStream()
        val dos = DataOutputStream(baos)
        dos.write(SIG)

        val ihdr = ByteArrayOutputStream().apply {
            DataOutputStream(this).apply {
                writeInt(w)
                writeInt(h)
                writeByte(8)
                writeByte(2) // RGB
                writeByte(0)
                writeByte(0)
                writeByte(0)
            }
        }.toByteArray()
        writeChunk(dos, "IHDR", ihdr)
        writeChunk(dos, "IDAT", idat.toByteArray())
        writeChunk(dos, "IEND", ByteArray(0))
        return baos.toByteArray()
    }

    private fun writeChunk(dos: DataOutputStream, type: String, data: ByteArray) {
        val typeBytes = type.toByteArray(Charsets.US_ASCII)
        val crc = CRC32().apply {
            update(typeBytes)
            update(data)
        }.value.toInt()
        dos.writeInt(data.size)
        dos.write(typeBytes)
        dos.write(data)
        dos.writeInt(crc)
    }

    private fun paeth(a: Int, b: Int, c: Int): Int {
        val p = a + b - c
        val pa = abs(p - a)
        val pb = abs(p - b)
        val pc = abs(p - c)
        return when {
            pa <= pb && pa <= pc -> a
            pb <= pc -> b
            else -> c
        }
    }
}

private object PixelDraw {
    private fun plot(img: RgbImage, x: Int, y: Int, color: Int) {
        if (x in 0 until img.width && y in 0 until img.height) {
            img.pixels[y * img.width + x] = color
        }
    }

    fun fillRect(img: RgbImage, x: Int, y: Int, w: Int, h: Int, color: Int) {
        val x0 = x.coerceIn(0, img.width)
        val y0 = y.coerceIn(0, img.height)
        val x1 = (x + w).coerceIn(0, img.width)
        val y1 = (y + h).coerceIn(0, img.height)
        for (py in y0 until y1) {
            val row = py * img.width
            for (px in x0 until x1) {
                img.pixels[row + px] = color
            }
        }
    }

    fun rect(img: RgbImage, x: Int, y: Int, w: Int, h: Int, color: Int, thickness: Int = 2) {
        fillRect(img, x, y, w, thickness, color)
        fillRect(img, x, y + h - thickness, w, thickness, color)
        fillRect(img, x, y, thickness, h, color)
        fillRect(img, x + w - thickness, y, thickness, h, color)
    }

    fun line(img: RgbImage, x1: Int, y1: Int, x2: Int, y2: Int, color: Int, thickness: Int = 2) {
        val steps = maxOf(abs(x2 - x1), abs(y2 - y1), 1)
        val r = (thickness / 2).coerceAtLeast(0)
        for (i in 0..steps) {
            val t = i.toFloat() / steps
            val cx = (x1 + (x2 - x1) * t).roundToInt()
            val cy = (y1 + (y2 - y1) * t).roundToInt()
            for (dy in -r..r) {
                for (dx in -r..r) {
                    plot(img, cx + dx, cy + dy, color)
                }
            }
        }
    }

    fun circle(img: RgbImage, cx: Int, cy: Int, radius: Int, color: Int, thickness: Int = 2) {
        val outer2 = (radius + thickness / 2.0) * (radius + thickness / 2.0)
        val inner2 = (radius - thickness / 2.0).coerceAtLeast(0.0) * (radius - thickness / 2.0).coerceAtLeast(0.0)
        val r = radius + thickness
        for (dy in -r..r) {
            for (dx in -r..r) {
                val d2 = (dx * dx + dy * dy).toDouble()
                if (d2 in inner2..outer2) {
                    plot(img, cx + dx, cy + dy, color)
                }
            }
        }
    }

    fun arrow(img: RgbImage, x1: Int, y1: Int, x2: Int, y2: Int, color: Int, thickness: Int = 3) {
        line(img, x1, y1, x2, y2, color, thickness)
        val angle = atan2((y2 - y1).toDouble(), (x2 - x1).toDouble())
        val head = 16.0
        val hx1 = x2 - (head * cos(angle - Math.PI / 6)).roundToInt()
        val hy1 = y2 - (head * sin(angle - Math.PI / 6)).roundToInt()
        val hx2 = x2 - (head * cos(angle + Math.PI / 6)).roundToInt()
        val hy2 = y2 - (head * sin(angle + Math.PI / 6)).roundToInt()
        line(img, x2, y2, hx1, hy1, color, thickness)
        line(img, x2, y2, hx2, hy2, color, thickness)
    }

    fun textBox(img: RgbImage, text: String, x: Int, y: Int, color: Int) {
        val up = text.uppercase()
        val scale = 2
        val charW = 6 * scale
        val boxW = up.length * charW + 6
        val boxH = 7 * scale + 6
        fillRect(img, x, y, boxW, boxH, 0xFF101010.toInt())
        var curX = x + 3
        for (ch in up) {
            val glyph = FONT_5X7[ch] ?: FONT_5X7[' ']!!
            for (row in 0 until 7) {
                val bits = glyph[row]
                for (col in 0 until 5) {
                    if ((bits and (1 shl (4 - col))) != 0) {
                        fillRect(img, curX + col * scale, y + 3 + row * scale, scale, scale, color)
                    }
                }
            }
            curX += charW
        }
    }

    private val FONT_5X7: Map<Char, IntArray> = mapOf(
        ' ' to intArrayOf(0, 0, 0, 0, 0, 0, 0),
        '.' to intArrayOf(0, 0, 0, 0, 0, 0b01100, 0b01100),
        '-' to intArrayOf(0, 0, 0, 0b11111, 0, 0, 0),
        '_' to intArrayOf(0, 0, 0, 0, 0, 0, 0b11111),
        ':' to intArrayOf(0, 0b00100, 0, 0, 0, 0b00100, 0),
        '=' to intArrayOf(0, 0, 0b11111, 0, 0b11111, 0, 0),
        '0' to intArrayOf(0b01110, 0b10001, 0b10011, 0b10101, 0b11001, 0b10001, 0b01110),
        '1' to intArrayOf(0b00100, 0b01100, 0b00100, 0b00100, 0b00100, 0b00100, 0b01110),
        '2' to intArrayOf(0b01110, 0b10001, 0b00001, 0b00110, 0b01000, 0b10000, 0b11111),
        '3' to intArrayOf(0b11110, 0b00001, 0b00001, 0b01110, 0b00001, 0b00001, 0b11110),
        '4' to intArrayOf(0b00010, 0b00110, 0b01010, 0b10010, 0b11111, 0b00010, 0b00010),
        '5' to intArrayOf(0b11111, 0b10000, 0b11110, 0b00001, 0b00001, 0b10001, 0b01110),
        '6' to intArrayOf(0b01110, 0b10000, 0b11110, 0b10001, 0b10001, 0b10001, 0b01110),
        '7' to intArrayOf(0b11111, 0b00001, 0b00010, 0b00100, 0b01000, 0b01000, 0b01000),
        '8' to intArrayOf(0b01110, 0b10001, 0b10001, 0b01110, 0b10001, 0b10001, 0b01110),
        '9' to intArrayOf(0b01110, 0b10001, 0b10001, 0b01111, 0b00001, 0b00001, 0b01110),
        'A' to intArrayOf(0b01110, 0b10001, 0b10001, 0b11111, 0b10001, 0b10001, 0b10001),
        'B' to intArrayOf(0b11110, 0b10001, 0b10001, 0b11110, 0b10001, 0b10001, 0b11110),
        'C' to intArrayOf(0b01110, 0b10001, 0b10000, 0b10000, 0b10000, 0b10001, 0b01110),
        'D' to intArrayOf(0b11110, 0b10001, 0b10001, 0b10001, 0b10001, 0b10001, 0b11110),
        'E' to intArrayOf(0b11111, 0b10000, 0b10000, 0b11110, 0b10000, 0b10000, 0b11111),
        'F' to intArrayOf(0b11111, 0b10000, 0b10000, 0b11110, 0b10000, 0b10000, 0b10000),
        'G' to intArrayOf(0b01110, 0b10001, 0b10000, 0b10111, 0b10001, 0b10001, 0b01110),
        'H' to intArrayOf(0b10001, 0b10001, 0b10001, 0b11111, 0b10001, 0b10001, 0b10001),
        'I' to intArrayOf(0b01110, 0b00100, 0b00100, 0b00100, 0b00100, 0b00100, 0b01110),
        'K' to intArrayOf(0b10001, 0b10010, 0b10100, 0b11000, 0b10100, 0b10010, 0b10001),
        'L' to intArrayOf(0b10000, 0b10000, 0b10000, 0b10000, 0b10000, 0b10000, 0b11111),
        'M' to intArrayOf(0b10001, 0b11011, 0b10101, 0b10101, 0b10001, 0b10001, 0b10001),
        'N' to intArrayOf(0b10001, 0b11001, 0b10101, 0b10011, 0b10001, 0b10001, 0b10001),
        'O' to intArrayOf(0b01110, 0b10001, 0b10001, 0b10001, 0b10001, 0b10001, 0b01110),
        'P' to intArrayOf(0b11110, 0b10001, 0b10001, 0b11110, 0b10000, 0b10000, 0b10000),
        'Q' to intArrayOf(0b01110, 0b10001, 0b10001, 0b10001, 0b10101, 0b10010, 0b01101),
        'R' to intArrayOf(0b11110, 0b10001, 0b10001, 0b11110, 0b10100, 0b10010, 0b10001),
        'S' to intArrayOf(0b01111, 0b10000, 0b10000, 0b01110, 0b00001, 0b00001, 0b11110),
        'T' to intArrayOf(0b11111, 0b00100, 0b00100, 0b00100, 0b00100, 0b00100, 0b00100),
        'U' to intArrayOf(0b10001, 0b10001, 0b10001, 0b10001, 0b10001, 0b10001, 0b01110),
        'V' to intArrayOf(0b10001, 0b10001, 0b10001, 0b10001, 0b10001, 0b01010, 0b00100),
        'W' to intArrayOf(0b10001, 0b10001, 0b10001, 0b10101, 0b10101, 0b11011, 0b10001),
        'X' to intArrayOf(0b10001, 0b10001, 0b01010, 0b00100, 0b01010, 0b10001, 0b10001),
        'Y' to intArrayOf(0b10001, 0b10001, 0b01010, 0b00100, 0b00100, 0b00100, 0b00100)
    )
}

package com.msfarmer.library.engine

import com.msfarmer.library.accessibility.GestureDispatcher
import com.msfarmer.library.data.LogRepository
import com.msfarmer.library.model.AppSettings
import com.msfarmer.library.model.DifficultyRoutingMode
import com.msfarmer.library.model.FarmState
import com.msfarmer.library.model.MatchResult
import com.msfarmer.library.model.NormalizedPoint
import com.msfarmer.library.model.StaminaMode
import com.msfarmer.library.model.TapPointId
import com.msfarmer.library.model.TemplateId
import com.msfarmer.library.vision.RgbImage
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class AutomationEngineTest {

    private class FakeDispatcher : GestureDispatcher {
        val taps = mutableListOf<NormalizedPoint>()
        val longPresses = mutableListOf<Pair<NormalizedPoint, Long>>()
        val swipes = mutableListOf<Pair<NormalizedPoint, NormalizedPoint>>()
        val slingshots = mutableListOf<Pair<NormalizedPoint, NormalizedPoint>>()

        override fun isReady(): Boolean = true
        override suspend fun tap(point: NormalizedPoint, durationMs: Long): Boolean {
            taps.add(point)
            return true
        }
        override suspend fun longPress(point: NormalizedPoint, durationMs: Long): Boolean {
            longPresses.add(point to durationMs)
            return true
        }
        override suspend fun swipe(start: NormalizedPoint, end: NormalizedPoint, durationMs: Long): Boolean {
            swipes.add(start to end)
            return true
        }
        override suspend fun slingshotDrag(start: NormalizedPoint, end: NormalizedPoint, durationMs: Long): Boolean {
            slingshots.add(start to end)
            return true
        }
    }

    private fun dummyFrame(): RgbImage = RgbImage(32, 32, IntArray(1024) { 0xFF202020.toInt() })

    private fun matched(
        id: TemplateId,
        x: Float = 0.5f,
        y: Float = 0.5f,
        score: Float = 0.94f
    ): Pair<TemplateId, MatchResult> = id to MatchResult(
        templateId = id,
        matched = true,
        score = score,
        centerNormX = x,
        centerNormY = y
    )

    private fun setState(engine: AutomationEngine, state: FarmState) {
        val f = AutomationEngine::class.java.getDeclaredField("currentState").apply { isAccessible = true }
        f.set(engine, state)
    }

    private fun buildHarness(
        settings: AppSettings = AppSettings(),
        alerts: MutableList<Pair<String, String>> = mutableListOf(),
        stepMs: Long = 2_000L
    ): Triple<AutomationEngine, FakeDispatcher, () -> MutableMap<TemplateId, MatchResult>> {
        val dispatcher = FakeDispatcher()
        val activeMatches = mutableMapOf<TemplateId, MatchResult>()
        var nowMs = 10_000L

        val engine = AutomationEngine(
            frameProvider = { dummyFrame() },
            templatesProvider = { emptyMap() },
            settingsProvider = { settings },
            tapPointsProvider = { TapPointId.entries.associateWith { it.defaultPoint } },
            gestureDispatcherProvider = { dispatcher },
            frameMatcher = FrameMatcher { _, _, _ -> activeMatches.toMap() },
            logRepository = LogRepository(),
            onAlert = { t, m -> alerts.add(t to m) },
            clockMs = {
                nowMs += stepMs
                nowMs
            },
            sleeper = { _ -> },
            random = Random(42)
        )
        return Triple(engine, dispatcher) { activeMatches }
    }

    @Test
    fun difficultyRoutingPicksHighestOrLowestSlotCleanly() = runTest {
        // Case 1: HIGHEST_FIRST -> top slot
        val (engine1, dispatcher1, matches1) = buildHarness(
            settings = AppSettings(difficultyRoutingMode = DifficultyRoutingMode.HIGHEST_FIRST)
        )
        setState(engine1, FarmState.SELECT_DIFFICULTY)
        matches1().clear()
        engine1.runSingleTick()
        assertEquals(TapPointId.DIFFICULTY_TOP_SLOT.defaultPoint, dispatcher1.taps.last())

        // Case 2: LOWEST_FIRST -> bottom slot
        val (engine2, dispatcher2, matches2) = buildHarness(
            settings = AppSettings(difficultyRoutingMode = DifficultyRoutingMode.LOWEST_FIRST)
        )
        setState(engine2, FarmState.SELECT_DIFFICULTY)
        matches2().clear()
        engine2.runSingleTick()
        assertEquals(TapPointId.DIFFICULTY_BOTTOM_SLOT.defaultPoint, dispatcher2.taps.last())
    }

    @Test
    fun turnLimitPausesWithAlertAndBlacklistsQuestWithoutTappingMenu() = runTest {
        // Enter from LIBRARY_LIST so currentQuestFingerprint is recorded (use textured grid frame & settle tick)
        val gridAlerts = mutableListOf<Pair<String, String>>()
        val gridDispatcher = FakeDispatcher()
        val gridMatches = mutableMapOf<TemplateId, MatchResult>()
        val gridFrame = buildLibraryGridFrame(mapOf((0 to 0) to 1))
        var nowMs = 10_000L
        val engine = AutomationEngine(
            frameProvider = { gridFrame },
            templatesProvider = { emptyMap() },
            settingsProvider = { AppSettings(maxTurnsPerQuest = 6, maxSecondsPerQuest = 300) },
            tapPointsProvider = { TapPointId.entries.associateWith { it.defaultPoint } },
            gestureDispatcherProvider = { gridDispatcher },
            frameMatcher = FrameMatcher { _, _, _ -> gridMatches.toMap() },
            logRepository = LogRepository(),
            onAlert = { t, m -> gridAlerts.add(t to m) },
            clockMs = {
                nowMs += 2_000L
                nowMs
            },
            sleeper = { _ -> },
            random = Random(42)
        )
        setState(engine, FarmState.LIBRARY_LIST)
        gridMatches += matched(TemplateId.LIBRARY_HEADER, 0.5f, 0.1f)
        engine.runSingleTick() // baseline frame (frameDiff = 1.0 -> skipped)
        engine.runSingleTick() // settled frame (frameDiff = 0.0 -> taps col 0, row 0)
        val tapsBeforeCombat = gridDispatcher.taps.size
        assertEquals(1, tapsBeforeCombat)

        // Jump into combat at turn limit (turnCount = 6)
        setState(engine, FarmState.IN_COMBAT)
        val turnField = AutomationEngine::class.java.getDeclaredField("currentTurnCount").apply { isAccessible = true }
        turnField.setInt(engine, 6)
        val questStartField = AutomationEngine::class.java.getDeclaredField("questStartedAtMs").apply { isAccessible = true }
        questStartField.setLong(engine, 10_000L)

        // Should cleanly pause + alert + blacklist without tapping BATTLE_MENU_BTN
        gridMatches.clear()
        gridMatches += matched(TemplateId.BATTLE_MENU_BTN, 0.90f, 0.08f)
        engine.runSingleTick()
        assertEquals(tapsBeforeCombat, gridDispatcher.taps.size)
        assertTrue(engine.snapshot.value.isPaused)
        assertEquals(1, engine.snapshot.value.blacklistedCount)
        assertEquals(1, engine.snapshot.value.skippedQuests)
        assertTrue(gridAlerts.any { it.first.contains("超時") })
    }

    @Test
    fun defeatContinuePopupStrictlyTapsGiveUpAndBlacklistsNeverOrbs() = runTest {
        val (engine, dispatcher, matchesRef) = buildHarness()
        setState(engine, FarmState.IN_COMBAT)

        matchesRef().clear()
        matchesRef() += matched(TemplateId.CONTINUE_POPUP, 0.50f, 0.30f)
        matchesRef() += matched(TemplateId.GIVE_UP_BTN, 0.30f, 0.70f)
        engine.runSingleTick()
        assertEquals(NormalizedPoint(0.30f, 0.70f), dispatcher.taps.last())
        assertEquals(1, engine.snapshot.value.skippedQuests)

        matchesRef().clear()
        matchesRef() += matched(TemplateId.CONFIRM_YES_BTN, 0.70f, 0.65f)
        engine.runSingleTick()
        assertEquals(NormalizedPoint(0.70f, 0.65f), dispatcher.taps.last())
        assertEquals(FarmState.POST_QUEST_RESULTS, engine.snapshot.value.state)
    }

    @Test
    fun boxFullAndInsufficientPointsTriggerImmediateGuardrailAlerts() = runTest {
        // Box Full -> pause + alert, zero taps
        val boxAlerts = mutableListOf<Pair<String, String>>()
        val (boxEngine, boxDispatcher, boxMatches) = buildHarness(alerts = boxAlerts)
        setState(boxEngine, FarmState.PRE_ENTRY_GUARDRAILS)
        boxMatches() += matched(TemplateId.BOX_FULL_POPUP)
        boxEngine.runSingleTick()
        assertTrue(boxEngine.snapshot.value.isPaused)
        assertTrue(boxDispatcher.taps.isEmpty())
        assertTrue(boxAlerts.any { it.second.contains("怪物箱已滿") })

        // Insufficient Points -> stop + alert
        val ptAlerts = mutableListOf<Pair<String, String>>()
        val (ptEngine, _, ptMatches) = buildHarness(alerts = ptAlerts)
        setState(ptEngine, FarmState.SELECT_DIFFICULTY)
        ptMatches() += matched(TemplateId.INSUFFICIENT_POINTS_POPUP)
        ptEngine.runSingleTick()
        assertEquals(FarmState.STOPPED, ptEngine.snapshot.value.state)
        assertFalse(ptEngine.snapshot.value.isRunning)
        assertTrue(ptAlerts.any { it.second.contains("書庫點數已耗盡") })
    }

    @Test
    fun staminaGuardrailNeverSpendsOrbsAndEnforcesHighConfidenceForStaminaMin() = runTest {
        // Low confidence (< 0.88) -> MUST STOP cleanly, zero taps!
        val alerts = mutableListOf<Pair<String, String>>()
        val (engine, dispatcher, matches) = buildHarness(
            settings = AppSettings(staminaMode = StaminaMode.USE_STAMINA_MIN),
            alerts = alerts
        )
        setState(engine, FarmState.PRE_ENTRY_GUARDRAILS)
        matches() += matched(TemplateId.LOW_STAMINA_POPUP)
        matches() += matched(TemplateId.USE_STAMINA_MIN_BTN, 0.50f, 0.60f, score = 0.86f)
        engine.runSingleTick()
        assertEquals(FarmState.STOPPED, engine.snapshot.value.state)
        assertTrue("Must never tap when confidence < 0.88", dispatcher.taps.isEmpty())

        // High confidence (>= 0.88) -> taps 體力罐 then CONFIRM_YES_BTN
        val (engine2, dispatcher2, matches2) = buildHarness(
            settings = AppSettings(staminaMode = StaminaMode.USE_STAMINA_MIN)
        )
        setState(engine2, FarmState.PRE_ENTRY_GUARDRAILS)
        matches2() += matched(TemplateId.LOW_STAMINA_POPUP)
        matches2() += matched(TemplateId.USE_STAMINA_MIN_BTN, 0.45f, 0.58f, score = 0.93f)
        engine2.runSingleTick()
        assertEquals(NormalizedPoint(0.45f, 0.58f), dispatcher2.taps.last())

        matches2().clear()
        matches2() += matched(TemplateId.CONFIRM_YES_BTN, 0.72f, 0.64f, score = 0.94f)
        engine2.runSingleTick()
        assertEquals(NormalizedPoint(0.72f, 0.64f), dispatcher2.taps.last())
    }

    @Test
    fun adaptivePollingAndSelfHelperFlowWorkAsDesigned() = runTest {
        val (engine, dispatcher, matches) = buildHarness()
        setState(engine, FarmState.LIBRARY_LIST)
        assertEquals(AutomationEngine.MENU_POLL_MS, engine.currentPollIntervalMs())

        setState(engine, FarmState.IN_COMBAT)
        assertEquals(180L, engine.currentPollIntervalMs())

        // Self-helper card is already shown directly at top; taps HELPER_FIRST_SLOT (0.40, 0.51) directly
        setState(engine, FarmState.SELECT_HELPER)
        matches() += matched(TemplateId.HELPER_SCREEN_HEADER, 0.5f, 0.1f)
        engine.runSingleTick()
        assertEquals(NormalizedPoint(0.40f, 0.51f), dispatcher.taps.last())
        assertEquals(FarmState.CONFIRM_DECK, engine.snapshot.value.state)
    }

    @Test
    fun difficultyDrawerPrioritizedBeforeLibraryListAndGrid5ColAdvancesColumns() = runTest {
        // 1. Both LIBRARY_HEADER and DIFFICULTY_DETAIL_BTN matched -> MUST predict SELECT_DIFFICULTY
        val drawerMatches = mapOf(
            matched(TemplateId.LIBRARY_HEADER, 0.28f, 0.14f, 0.99f),
            matched(TemplateId.DIFFICULTY_DETAIL_BTN, 0.84f, 0.47f, 0.96f)
        )
        assertEquals(FarmState.SELECT_DIFFICULTY, AutomationEngine.inferScreenState(drawerMatches))

        val (engine, dispatcher, matchesRef) = buildHarness()
        setState(engine, FarmState.LIBRARY_LIST)
        matchesRef().putAll(drawerMatches)
        engine.runSingleTick()
        // Transitioned to SELECT_DIFFICULTY -> tapped difficulty slot -> moved to SELECT_MODE
        assertEquals(TapPointId.DIFFICULTY_TOP_SLOT.defaultPoint, dispatcher.taps.last())
        assertEquals(FarmState.SELECT_MODE, engine.snapshot.value.state)

        // 2. GRID_5COL mode taps col 0, row 0 (0.130, 0.540) on LIBRARY_LIST once settled
        val gridDispatcher = FakeDispatcher()
        val gridMatches = mutableMapOf<TemplateId, MatchResult>()
        val gridFrame = buildLibraryGridFrame(mapOf((0 to 0) to 1))
        var nowMs = 10_000L
        val gridEngine = AutomationEngine(
            frameProvider = { gridFrame },
            templatesProvider = { emptyMap() },
            settingsProvider = { AppSettings() },
            tapPointsProvider = { TapPointId.entries.associateWith { it.defaultPoint } },
            gestureDispatcherProvider = { gridDispatcher },
            frameMatcher = FrameMatcher { _, _, _ -> gridMatches.toMap() },
            logRepository = LogRepository(),
            clockMs = {
                nowMs += 2_000L
                nowMs
            },
            sleeper = { _ -> },
            random = Random(42)
        )
        setState(gridEngine, FarmState.LIBRARY_LIST)
        gridMatches += matched(TemplateId.LIBRARY_HEADER, 0.28f, 0.14f, 0.99f)
        gridEngine.runSingleTick() // baseline frame (high diff)
        gridEngine.runSingleTick() // settled frame -> taps col 0, row 0
        assertEquals(AutomationEngine.gridQuestTapPoint(0, 0), gridDispatcher.taps.last())
        assertEquals(FarmState.SELECT_DIFFICULTY, gridEngine.snapshot.value.state)
    }

    private fun solidPlayfieldFrame(r: Int, g: Int, b: Int): RgbImage {
        val color = (0xFF shl 24) or ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)
        return RgbImage(180, 320, IntArray(180 * 320) { color })
    }

    @Test
    fun playfieldMotionSettlementBlocksShotsWhileMovingAndFiresAfterTwoStillFrames() = runTest {
        val dispatcher = FakeDispatcher()
        val logRepo = LogRepository()
        val frames = ArrayDeque<RgbImage>().apply {
            // Tick 1: initial frame (still=0)
            addLast(solidPlayfieldFrame(40, 40, 40))
            // Tick 2: big motion delta=80 -> still resets to 0
            addLast(solidPlayfieldFrame(120, 120, 120))
            // Tick 3: still #1 (delta=0) -> still=1 (not enough yet)
            addLast(solidPlayfieldFrame(120, 120, 120))
            // Tick 4: still #2 (delta=0) -> still=2 -> FIRES!
            addLast(solidPlayfieldFrame(120, 120, 120))
            // 2 resample frames before fallback shot
            addLast(solidPlayfieldFrame(120, 120, 120))
            addLast(solidPlayfieldFrame(120, 120, 120))
            // Post-shot verification sample 1 & 2: motion spike (delta=60 >= 11.0) -> shot confirmed!
            addLast(solidPlayfieldFrame(180, 180, 180))
            addLast(solidPlayfieldFrame(200, 200, 200))
        }
        var nowMs = 10_000L
        val engine = AutomationEngine(
            frameProvider = { if (frames.isNotEmpty()) frames.removeFirst() else solidPlayfieldFrame(200, 200, 200) },
            templatesProvider = { emptyMap() },
            settingsProvider = { AppSettings() },
            tapPointsProvider = { TapPointId.entries.associateWith { it.defaultPoint } },
            gestureDispatcherProvider = { dispatcher },
            frameMatcher = FrameMatcher { _, _, _ -> mapOf(matched(TemplateId.IN_BATTLE_ANCHOR, 0.08f, 0.76f)) },
            logRepository = logRepo,
            clockMs = {
                nowMs += 300L
                nowMs
            },
            sleeper = { _ -> },
            random = Random(7)
        )
        setState(engine, FarmState.IN_COMBAT)

        // Tick 1 (baseline) -> no shot
        engine.runSingleTick()
        assertEquals(0, dispatcher.slingshots.size)
        assertEquals(0, engine.currentConsecutiveStillFrames())

        // Tick 2 (moving) -> no shot
        engine.runSingleTick()
        assertEquals(0, dispatcher.slingshots.size)
        assertEquals(0, engine.currentConsecutiveStillFrames())

        // Tick 3 (1 still frame) -> no shot
        engine.runSingleTick()
        assertEquals(0, dispatcher.slingshots.size)
        assertEquals(1, engine.currentConsecutiveStillFrames())

        // Tick 4 (2nd consecutive still frame) -> fires AND verifies launch spike!
        engine.runSingleTick()
        assertEquals(1, dispatcher.slingshots.size)
        assertEquals(1, engine.snapshot.value.currentTurnCount)
        assertEquals(2, engine.currentExpectedSlot())
    }

    @Test
    fun postShotVerificationDoesNotAdvanceTurnOrSlotWhenPlayfieldStaysFlat() = runTest {
        val dispatcher = FakeDispatcher()
        val logRepo = LogRepository()
        val staticFrame = solidPlayfieldFrame(80, 80, 80)
        var nowMs = 10_000L
        val engine = AutomationEngine(
            frameProvider = { staticFrame }, // Always flat -> post-shot delta = 0.0 (< 12.0)
            templatesProvider = { emptyMap() },
            settingsProvider = { AppSettings() },
            tapPointsProvider = { TapPointId.entries.associateWith { it.defaultPoint } },
            gestureDispatcherProvider = { dispatcher },
            frameMatcher = FrameMatcher { _, _, _ -> mapOf(matched(TemplateId.BATTLE_MENU_BTN, 0.94f, 0.91f)) },
            logRepository = logRepo,
            clockMs = {
                nowMs += 300L
                nowMs
            },
            sleeper = { _ -> },
            random = Random(7)
        )
        setState(engine, FarmState.IN_COMBAT)

        // Tick 1 (baseline), Tick 2 (still #1), Tick 3 (still #2 -> fires, but post-shot stays flat!)
        engine.runSingleTick()
        engine.runSingleTick()
        engine.runSingleTick()

        assertEquals(1, dispatcher.slingshots.size)
        assertEquals("Turn count must NOT increment on flat post-shot", 0, engine.snapshot.value.currentTurnCount)
        assertEquals("Expected slot must NOT advance on flat post-shot", 1, engine.currentExpectedSlot())
        assertTrue(
            "Should log retry warning when shot triggers no motion",
            logRepo.logs.value.any { it.message.contains("Shot did not trigger motion") }
        )
    }

    @Test
    fun instantCombatToPostQuestHandoffTriggersAfterFourMissingAnchorFramesAndRecoversOnBossCutIn() = runTest {
        // Case 1: turnCount >= 1 and battle anchors missing for 4 consecutive frames -> POST_QUEST_RESULTS
        val (engine, _, matches) = buildHarness(stepMs = 200L)
        setState(engine, FarmState.IN_COMBAT)
        val turnField = AutomationEngine::class.java.getDeclaredField("currentTurnCount").apply { isAccessible = true }
        turnField.setInt(engine, 1)

        matches().clear() // Neither IN_BATTLE_ANCHOR nor BATTLE_MENU_BTN present
        engine.runSingleTick()
        assertEquals("Should stay in IN_COMBAT before 2 missing frames", FarmState.IN_COMBAT, engine.snapshot.value.state)

        engine.runSingleTick()
        assertEquals("Should hand off to POST_QUEST_RESULTS after 2 missing frames", FarmState.POST_QUEST_RESULTS, engine.snapshot.value.state)
        assertEquals(80L, engine.currentPollIntervalMs())

        // Boss cut-in recovery: if IN_BATTLE_ANCHOR reappears in POST_QUEST_RESULTS, bounce right back to IN_COMBAT
        matches() += matched(TemplateId.IN_BATTLE_ANCHOR, 0.08f, 0.76f)
        engine.runSingleTick()
        assertEquals("Should return to IN_COMBAT when HP bar reappears after Boss cut-in", FarmState.IN_COMBAT, engine.snapshot.value.state)

        // Case 2: CONTINUE_POPUP present -> must NEVER hand off to POST_QUEST_RESULTS
        val (engine2, _, matches2) = buildHarness(stepMs = 200L)
        setState(engine2, FarmState.IN_COMBAT)
        turnField.setInt(engine2, 2)
        matches2().clear()
        matches2() += matched(TemplateId.CONTINUE_POPUP, 0.50f, 0.30f)
        repeat(5) { engine2.runSingleTick() }
        assertEquals("CONTINUE_POPUP must block instant POST_QUEST_RESULTS handoff", FarmState.IN_COMBAT, engine2.snapshot.value.state)
    }

    @Test
    fun postQuestSafeZoneFastForwardStaysAboveY018AndYieldsImmediatelyToButtonsAndLibrary() = runTest {
        val (engine, dispatcher, matches) = buildHarness(stepMs = 300L)
        setState(engine, FarmState.POST_QUEST_RESULTS)
        val enteredField = AutomationEngine::class.java.getDeclaredField("currentRunEnteredCombat").apply { isAccessible = true }
        enteredField.setBoolean(engine, true)

        // 1. No templates matched -> immediate safe-zone fast-forward taps (y <= 0.18)
        matches().clear()
        engine.runSingleTick()
        engine.runSingleTick()
        assertEquals(2, dispatcher.taps.size)
        for (pt in dispatcher.taps) {
            assertTrue("Safe-zone tap X must be in 0.46..0.54, got ${pt.x}", pt.x in 0.46f..0.54f)
            assertTrue("Safe-zone tap Y must be <= 0.18, got ${pt.y}", pt.y <= 0.18f)
        }

        // 2. Yields immediately to RESULT_OK_BTN
        matches().clear()
        matches() += matched(TemplateId.RESULT_OK_BTN, 0.50f, 0.95f)
        engine.runSingleTick()
        assertEquals(NormalizedPoint(0.50f, 0.95f), dispatcher.taps.last())

        // 4. Yields immediately to LIBRARY_HEADER -> increments completedRuns & transitions to LIBRARY_LIST
        matches().clear()
        matches() += matched(TemplateId.LIBRARY_HEADER, 0.28f, 0.14f)
        engine.runSingleTick()
        assertEquals(FarmState.LIBRARY_LIST, engine.snapshot.value.state)
        assertEquals(1, engine.snapshot.value.completedRuns)
    }

    @Test
    fun earlyExitPostShotVerificationReturnsImmediatelyAfterFirstSpikeSample() = runTest {
        val dispatcher = FakeDispatcher()
        val logRepo = LogRepository()
        val sleepCalls = mutableListOf<Long>()
        val frames = ArrayDeque<RgbImage>().apply {
            addLast(solidPlayfieldFrame(50, 50, 50)) // baseline
            addLast(solidPlayfieldFrame(50, 50, 50)) // still #1
            addLast(solidPlayfieldFrame(50, 50, 50)) // still #2 -> fires!
            addLast(solidPlayfieldFrame(50, 50, 50)) // resample frame #1 before fallback shot
            addLast(solidPlayfieldFrame(50, 50, 50)) // resample frame #2 before fallback shot
            addLast(solidPlayfieldFrame(210, 210, 210)) // post-shot sample #1 -> immediate spike!
            addLast(solidPlayfieldFrame(210, 210, 210)) // unused if early-exit works
        }
        var nowMs = 10_000L
        val engine = AutomationEngine(
            frameProvider = { if (frames.isNotEmpty()) frames.removeFirst() else solidPlayfieldFrame(210, 210, 210) },
            templatesProvider = { emptyMap() },
            settingsProvider = { AppSettings() },
            tapPointsProvider = { TapPointId.entries.associateWith { it.defaultPoint } },
            gestureDispatcherProvider = { dispatcher },
            frameMatcher = FrameMatcher { _, _, _ -> mapOf(matched(TemplateId.IN_BATTLE_ANCHOR, 0.08f, 0.76f)) },
            logRepository = logRepo,
            clockMs = {
                nowMs += 200L
                nowMs
            },
            sleeper = { ms -> sleepCalls.add(ms) },
            random = Random(7)
        )
        setState(engine, FarmState.IN_COMBAT)

        engine.runSingleTick()
        engine.runSingleTick()
        sleepCalls.clear()
        engine.runSingleTick()

        assertEquals(1, dispatcher.slingshots.size)
        assertEquals(1, engine.snapshot.value.currentTurnCount)
        assertEquals(
            "Early-exit must stop after 1st post-shot verification sleep",
            1,
            sleepCalls.count { it == AutomationEngine.POST_SHOT_VERIFY_STEP_MS }
        )
        assertEquals(AutomationEngine.POST_SHOT_VERIFY_STEP_MS, sleepCalls.last())
    }

    @Test
    fun stateScopedTemplateFilteringOmitsSoloPlayDuringCombatAndResultsWhileKeepingGuardrails() {
        val dummyImg = dummyFrame()
        val dummyRect = com.msfarmer.library.model.NormalizedRect(0f, 0f, 1f, 1f)
        val all = TemplateId.entries.associateWith { id ->
            com.msfarmer.library.vision.VisionTemplate(
                id = id,
                image = dummyImg,
                roi = dummyRect,
                sourceWidth = 540,
                sourceHeight = 960
            )
        }

        val combatTemplates = AutomationEngine.relevantTemplatesForState(FarmState.IN_COMBAT, all)
        assertFalse("SOLO_PLAY_BTN must be omitted in IN_COMBAT", TemplateId.SOLO_PLAY_BTN in combatTemplates)
        assertFalse("RESULT_OK_BTN must be omitted by default in IN_COMBAT", TemplateId.RESULT_OK_BTN in combatTemplates)
        assertFalse("MODAL_OK_BTN must be omitted by default in IN_COMBAT", TemplateId.MODAL_OK_BTN in combatTemplates)
        assertFalse("INSUFFICIENT_POINTS_POPUP must be omitted in IN_COMBAT when goldenBellStage==0", TemplateId.INSUFFICIENT_POINTS_POPUP in combatTemplates)
        assertFalse("USE_GOLDEN_BELL_BTN must be omitted in IN_COMBAT when goldenBellStage==0", TemplateId.USE_GOLDEN_BELL_BTN in combatTemplates)
        assertFalse("GOLDEN_BELL_ZERO_PT_OPTION must be omitted in IN_COMBAT when goldenBellStage==0", TemplateId.GOLDEN_BELL_ZERO_PT_OPTION in combatTemplates)
        assertTrue(TemplateId.IN_BATTLE_ANCHOR in combatTemplates)
        assertTrue(TemplateId.RETIRE_QUEST_BTN in combatTemplates)
        assertTrue(TemplateId.BOX_FULL_POPUP in combatTemplates)
        assertTrue(TemplateId.CONTINUE_CAN_POPUP in combatTemplates)
        assertTrue(TemplateId.STAGE_TIP_POPUP in combatTemplates)

        val combatTemplatesWithOk = AutomationEngine.relevantTemplatesForState(FarmState.IN_COMBAT, all, includeOkButtons = true)
        assertTrue("RESULT_OK_BTN should be included when includeOkButtons=true", TemplateId.RESULT_OK_BTN in combatTemplatesWithOk)
        assertTrue("MODAL_OK_BTN should be included when includeOkButtons=true", TemplateId.MODAL_OK_BTN in combatTemplatesWithOk)

        val combatTemplatesWithBell = AutomationEngine.relevantTemplatesForState(FarmState.IN_COMBAT, all, includeGoldenBell = true)
        assertTrue(TemplateId.INSUFFICIENT_POINTS_POPUP in combatTemplatesWithBell)
        assertTrue(TemplateId.USE_GOLDEN_BELL_BTN in combatTemplatesWithBell)
        assertTrue(TemplateId.GOLDEN_BELL_ZERO_PT_OPTION in combatTemplatesWithBell)

        val difficultyTemplates = AutomationEngine.relevantTemplatesForState(FarmState.SELECT_DIFFICULTY, all)
        assertTrue(TemplateId.CLEARED_STAMP in difficultyTemplates)

        val resultsTemplates = AutomationEngine.relevantTemplatesForState(FarmState.POST_QUEST_RESULTS, all)
        assertFalse("SOLO_PLAY_BTN must be omitted in POST_QUEST_RESULTS", TemplateId.SOLO_PLAY_BTN in resultsTemplates)
        assertFalse("INSUFFICIENT_POINTS_POPUP must be omitted in POST_QUEST_RESULTS when goldenBellStage==0", TemplateId.INSUFFICIENT_POINTS_POPUP in resultsTemplates)
        assertFalse("USE_GOLDEN_BELL_BTN must be omitted in POST_QUEST_RESULTS when goldenBellStage==0", TemplateId.USE_GOLDEN_BELL_BTN in resultsTemplates)
        assertFalse("GOLDEN_BELL_ZERO_PT_OPTION must be omitted in POST_QUEST_RESULTS when goldenBellStage==0", TemplateId.GOLDEN_BELL_ZERO_PT_OPTION in resultsTemplates)
        assertTrue(TemplateId.RESULT_OK_BTN in resultsTemplates)
        assertTrue(TemplateId.CLEAR_SUMMARY_OK_LEFT in resultsTemplates)
        assertTrue(TemplateId.MODAL_OK_BTN in resultsTemplates)
        assertTrue(TemplateId.BOX_FULL_POPUP in resultsTemplates)

        val resultsTemplatesWithBell = AutomationEngine.relevantTemplatesForState(FarmState.POST_QUEST_RESULTS, all, includeGoldenBell = true)
        assertTrue(TemplateId.INSUFFICIENT_POINTS_POPUP in resultsTemplatesWithBell)
        assertTrue(TemplateId.USE_GOLDEN_BELL_BTN in resultsTemplatesWithBell)
        assertTrue(TemplateId.GOLDEN_BELL_ZERO_PT_OPTION in resultsTemplatesWithBell)

        val libraryTemplates = AutomationEngine.relevantTemplatesForState(FarmState.LIBRARY_LIST, all)
        assertTrue(TemplateId.INSUFFICIENT_POINTS_POPUP in libraryTemplates)
        assertTrue(TemplateId.USE_GOLDEN_BELL_BTN in libraryTemplates)
        assertTrue(TemplateId.GOLDEN_BELL_ZERO_PT_OPTION in libraryTemplates)
        assertFalse("MIRACLE_CAN_POPUP must be removed from LIBRARY_LIST", TemplateId.MIRACLE_CAN_POPUP in libraryTemplates)
        assertFalse("CONTINUE_CAN_POPUP must be removed from LIBRARY_LIST", TemplateId.CONTINUE_CAN_POPUP in libraryTemplates)
        assertFalse("CONTINUE_POPUP must be removed from LIBRARY_LIST", TemplateId.CONTINUE_POPUP in libraryTemplates)
        assertFalse("GIVE_UP_BTN must be removed from LIBRARY_LIST", TemplateId.GIVE_UP_BTN in libraryTemplates)
        assertFalse("STAGE_TIP_POPUP must be removed from LIBRARY_LIST", TemplateId.STAGE_TIP_POPUP in libraryTemplates)
    }

    @Test
    fun inCombatPollAndSettleConstantsRemainUnchangedAndHelperFastTapsWhenSettled() = runTest {
        // Verify IN_COMBAT and TURBO_90MS constants are untouched
        assertEquals(180L, AutomationEngine.COMBAT_POLL_MS)
        assertEquals(700L, AutomationEngine.MIN_LAUNCH_SETTLE_MS)
        assertEquals(700L, AutomationEngine.POST_LAUNCH_SETTLE_WAIT_MS)
        assertEquals(3, AutomationEngine.REQUIRED_STATIONARY_BADGE_FRAMES)
        assertEquals(220L, AutomationEngine.POST_SHOT_VERIFY_STEP_MS)
        assertEquals(90L, com.msfarmer.library.model.RewardSkipSpeed.TURBO_90MS.intervalMs)

        // Verify non-combat speedups
        assertEquals(80L, AutomationEngine.MENU_POLL_MS)
        assertEquals(1000L, AutomationEngine.HOME_SHORTCUT_HOLD_MS)
        assertEquals(600L, AutomationEngine.HOME_HUB_NAV_COOLDOWN_MS)

        // Helper screen: settled frame (frameDiff == 0) taps immediately even < HELPER_SETTLE_MS (220ms)
        val staticFrame = solidPlayfieldFrame(40, 40, 40)
        val dispatcher = FakeDispatcher()
        val matches = mapOf(matched(TemplateId.HELPER_SCREEN_HEADER, 0.50f, 0.12f, 0.96f))
        var nowMs = 10_000L
        val engine = AutomationEngine(
            frameProvider = { staticFrame },
            templatesProvider = { emptyMap() },
            settingsProvider = { AppSettings() },
            tapPointsProvider = { TapPointId.entries.associateWith { it.defaultPoint } },
            gestureDispatcherProvider = { dispatcher },
            frameMatcher = FrameMatcher { _, _, _ -> matches },
            logRepository = LogRepository(),
            clockMs = { nowMs },
            sleeper = { _ -> },
            random = Random(42)
        )
        // Prime FrameDiffDetector baseline on staticFrame
        setState(engine, FarmState.SELECT_MODE)
        engine.runSingleTick()
        setState(engine, FarmState.SELECT_HELPER)
        val enteredField = AutomationEngine::class.java.getDeclaredField("stateEnteredAtMs").apply { isAccessible = true }
        enteredField.setLong(engine, nowMs)
        nowMs += 80L // < HELPER_SETTLE_MS (220L), but frameDiff == 0.0f
        engine.runSingleTick()
        assertEquals("Settled helper screen should tap immediately", 1, dispatcher.taps.size)
        assertEquals(FarmState.CONFIRM_DECK, engine.snapshot.value.state)

        // High frameDiff (< HELPER_SETTLE_MS) must still wait for HELPER_SETTLE_MS fallback
        var swap = false
        val movingDispatcher = FakeDispatcher()
        var moveNowMs = 20_000L
        val movingEngine = AutomationEngine(
            frameProvider = {
                swap = !swap
                if (swap) solidPlayfieldFrame(20, 20, 20) else solidPlayfieldFrame(200, 200, 200)
            },
            templatesProvider = { emptyMap() },
            settingsProvider = { AppSettings() },
            tapPointsProvider = { TapPointId.entries.associateWith { it.defaultPoint } },
            gestureDispatcherProvider = { movingDispatcher },
            frameMatcher = FrameMatcher { _, _, _ -> matches },
            logRepository = LogRepository(),
            clockMs = { moveNowMs },
            sleeper = { _ -> },
            random = Random(42)
        )
        setState(movingEngine, FarmState.SELECT_HELPER)
        enteredField.setLong(movingEngine, moveNowMs)
        moveNowMs += 80L
        movingEngine.runSingleTick()
        assertTrue("High frameDiff helper screen should wait for HELPER_SETTLE_MS", movingDispatcher.taps.isEmpty())
        moveNowMs += 200L // total 280ms >= HELPER_SETTLE_MS
        movingEngine.runSingleTick()
        assertEquals(1, movingDispatcher.taps.size)
    }

    @Test
    fun homeAdventureButtonTriggersLongPressShortcutWhileAdventureLibraryFallsBackToTap() = runTest {
        val (engine, dispatcher, matches) = buildHarness(stepMs = 1_200L)
        setState(engine, FarmState.POST_QUEST_RESULTS)

        // 1. HOME_ADVENTURE_BTN -> MUST trigger longPress(..., 1500L), NOT tap(...)
        matches().clear()
        matches() += matched(TemplateId.HOME_ADVENTURE_BTN, 0.50f, 0.79f)
        engine.runSingleTick()
        assertEquals(1, dispatcher.longPresses.size)
        assertEquals(NormalizedPoint(0.50f, 0.79f), dispatcher.longPresses.last().first)
        assertEquals(AutomationEngine.HOME_SHORTCUT_HOLD_MS, dispatcher.longPresses.last().second)
        assertTrue("HOME_ADVENTURE_BTN must not use short tap", dispatcher.taps.isEmpty())

        // 2. Fallback: ADVENTURE_LIBRARY_BTN still triggers normal tap(...)
        matches().clear()
        matches() += matched(TemplateId.ADVENTURE_LIBRARY_BTN, 0.50f, 0.47f)
        engine.runSingleTick()
        assertEquals(1, dispatcher.taps.size)
        assertEquals(NormalizedPoint(0.50f, 0.47f), dispatcher.taps.last())
    }

    @Test
    fun exStageHandlesChainedDoubleAndTripleConfirmPopupsWithoutStaleDoubleTaps() = runTest {
        // stepMs = 400ms so we can verify 650ms cooldown blocks stale-frame double-taps AND
        // 1800ms safe-tap hold suppresses outside rapid taps during popup fade-in!
        val (engine, dispatcher, matches) = buildHarness(stepMs = 400L)
        setState(engine, FarmState.POST_QUEST_RESULTS)

        // Popup 1: EXTRA CHANCE! right-side 放棄 (0.69, 0.62)
        matches().clear()
        matches() += matched(TemplateId.EXTRA_CHANCE_GIVE_UP_BTN, 0.69f, 0.62f, 0.94f)
        engine.runSingleTick()
        assertEquals(1, dispatcher.taps.size)
        assertEquals(NormalizedPoint(0.69f, 0.62f), dispatcher.taps.last())

        // 400ms later (< 650ms cooldown): stale Popup 1 frame must NOT trigger a second tap!
        engine.runSingleTick()
        assertEquals("650ms EX cooldown must block stale-frame double-tap onto 取消", 1, dispatcher.taps.size)

        // 800ms later (> 650ms cooldown), mid-fade empty frame (< 1800ms hold): must NOT rapid-tap dead zone!
        matches().clear()
        engine.runSingleTick()
        assertEquals("Safe-zone rapid-tap must stay suppressed while waiting for 2nd EX confirm", 1, dispatcher.taps.size)

        // Popup 2: "確定要放棄嗎？" left-side 放棄 (0.31, 0.65)
        matches() += matched(TemplateId.EXTRA_CHANCE_GIVE_UP_BTN, 0.31f, 0.65f, 0.93f)
        engine.runSingleTick()
        assertEquals(2, dispatcher.taps.size)
        assertEquals(NormalizedPoint(0.31f, 0.65f), dispatcher.taps.last())

        // Wait past 650ms cooldown -> Popup 3 (double confirm "真的要放棄嗎？" with 是)
        matches().clear()
        engine.runSingleTick() // +400ms (in cooldown)
        matches() += matched(TemplateId.CONFIRM_YES_BTN, 0.31f, 0.61f, 0.95f)
        engine.runSingleTick() // +800ms (past cooldown -> taps 是!)
        assertEquals(3, dispatcher.taps.size)
        assertEquals(NormalizedPoint(0.31f, 0.61f), dispatcher.taps.last())

        // Even a 4th confirm ("真的要放棄嗎？" with another 是 or final red confirm) still stays active!
        matches().clear()
        engine.runSingleTick() // +400ms (in cooldown)
        matches() += matched(TemplateId.CONFIRM_YES_BTN, 0.31f, 0.61f, 0.95f)
        engine.runSingleTick() // +800ms -> taps second 是 cleanly!
        assertEquals(4, dispatcher.taps.size)
        assertEquals(NormalizedPoint(0.31f, 0.61f), dispatcher.taps.last())
    }

    @Test
    fun insufficientPointsAutoUsesGoldenBellZeroPtFlowAndStopsSafelyOnLowConfidence() = runTest {
        // Case 1: High confidence (>= 0.88) -> taps bottom-right bell -> 全屬性的書庫點數消耗0 -> 是 -> OK -> LIBRARY_LIST
        val (engine, dispatcher, matches) = buildHarness(
            settings = AppSettings(autoUseGoldenBell = true),
            stepMs = 300L
        )
        setState(engine, FarmState.SELECT_DIFFICULTY)

        // Step 1: 書庫點數不足 popup with bottom-right Golden Bell button + orange OK button
        matches().clear()
        matches() += matched(TemplateId.INSUFFICIENT_POINTS_POPUP, 0.50f, 0.18f, 0.95f)
        matches() += matched(TemplateId.USE_GOLDEN_BELL_BTN, 0.79f, 0.81f, 0.94f)
        matches() += matched(TemplateId.MODAL_OK_BTN, 0.50f, 0.81f, 0.96f)
        engine.runSingleTick()
        assertEquals("Must tap bottom-right Golden Bell, NOT OK", NormalizedPoint(0.79f, 0.81f), dispatcher.taps.last())

        // Step 2: Golden Bell picker -> tap right-side green 使用 button on 全屬性的書庫點數消耗0 row
        matches().clear()
        matches() += matched(TemplateId.GOLDEN_BELL_ZERO_PT_OPTION, 0.50f, 0.44f, 0.93f)
        engine.runSingleTick()
        assertEquals(NormalizedPoint(0.81f, 0.44f), dispatcher.taps.last())

        // Step 3: Confirmation modal -> tap 是
        matches().clear()
        matches() += matched(TemplateId.CONFIRM_YES_BTN, 0.31f, 0.61f, 0.95f)
        engine.runSingleTick()
        assertEquals(NormalizedPoint(0.31f, 0.61f), dispatcher.taps.last())

        // Step 4: Activated notice -> tap OK -> return to LIBRARY_LIST
        matches().clear()
        matches() += matched(TemplateId.MODAL_OK_BTN, 0.50f, 0.63f, 0.95f)
        engine.runSingleTick()
        assertEquals(NormalizedPoint(0.50f, 0.63f), dispatcher.taps.last())
        assertEquals(FarmState.LIBRARY_LIST, engine.snapshot.value.state)

        // Case 2: Low confidence (< 0.88) on USE_GOLDEN_BELL_BTN -> must STOP cleanly without tapping bell
        val (engine2, dispatcher2, matches2) = buildHarness(
            settings = AppSettings(autoUseGoldenBell = true),
            stepMs = 300L
        )
        setState(engine2, FarmState.SELECT_DIFFICULTY)
        matches2() += matched(TemplateId.INSUFFICIENT_POINTS_POPUP, 0.50f, 0.18f, 0.95f)
        matches2() += matched(TemplateId.USE_GOLDEN_BELL_BTN, 0.79f, 0.81f, 0.85f)
        engine2.runSingleTick()
        assertEquals(FarmState.STOPPED, engine2.snapshot.value.state)
        assertTrue("Must never tap low-confidence Golden Bell button", dispatcher2.taps.isEmpty())
    }

    @Test
    fun stationaryAllyBadgesSettleCombatDespiteBreathingGlowAndHeavyBlizzard() = runTest {
        val dispatcher = FakeDispatcher()
        val logRepo = LogRepository()
        // Simulate Frozen heavy diagonal blizzard streaks (~14.6 global mean > 12.0, ~6.0 trimmed70 < 7.5)
        // on top of pulsing frost (+6 luma) while all 4 ally badges stay stationary -> must fire on tick 4!
        val blizzardA = buildFourUnitFormationFrame(bgGray = 48)
        val blizzardB = buildFourUnitFormationFrame(bgGray = 54)
        val icySnow = (0xFF shl 24) or (180 shl 16) or (210 shl 8) or 235
        for (y in 160 until 215) {
            for (x in 40 until 190) {
                blizzardA.pixels[y * 540 + x] = icySnow
            }
            for (x in 340 until 490) {
                blizzardB.pixels[y * 540 + x] = icySnow
            }
        }
        val launchedFrame = solidPlayfieldFrame(180, 180, 180)
        val frames = ArrayDeque<RgbImage>().apply {
            addLast(blizzardA) // tick 1: baseline badges snapshot
            addLast(blizzardB) // tick 2: stationary #1
            addLast(blizzardA) // tick 3: stationary #2
            addLast(blizzardB) // tick 4: stationary #3 -> FIRES without stalling on 12.0 combo check!
            addLast(launchedFrame) // post-shot spike + badge gone -> confirmed!
        }
        var nowMs = 10_000L
        val engine = AutomationEngine(
            frameProvider = { if (frames.isNotEmpty()) frames.removeFirst() else launchedFrame },
            templatesProvider = { emptyMap() },
            settingsProvider = { AppSettings() },
            tapPointsProvider = { TapPointId.entries.associateWith { it.defaultPoint } },
            gestureDispatcherProvider = { dispatcher },
            frameMatcher = FrameMatcher { _, _, _ -> mapOf(matched(TemplateId.IN_BATTLE_ANCHOR, 0.08f, 0.76f)) },
            logRepository = logRepo,
            clockMs = {
                nowMs += 180L
                nowMs
            },
            sleeper = { _ -> },
            random = Random(7)
        )
        setState(engine, FarmState.IN_COMBAT)

        repeat(3) {
            engine.runSingleTick()
            assertEquals(0, dispatcher.slingshots.size)
        }
        engine.runSingleTick()
        assertEquals("Stationary badges under heavy blizzard should fire on 4th tick (~720ms)", 1, dispatcher.slingshots.size)
        assertEquals(1, engine.snapshot.value.currentTurnCount)
    }

    @Test
    fun unlimitedMaxRunsZeroDoesNotStopAfterThirtyClears() = runTest {
        val dispatcher = FakeDispatcher()
        val activeMatches = mutableMapOf<TemplateId, MatchResult>()
        val gridFrame = buildLibraryGridFrame(mapOf((0 to 0) to 1))
        var nowMs = 10_000L
        val engine = AutomationEngine(
            frameProvider = { gridFrame },
            templatesProvider = { emptyMap() },
            settingsProvider = { AppSettings(maxRuns = 0) },
            tapPointsProvider = { TapPointId.entries.associateWith { it.defaultPoint } },
            gestureDispatcherProvider = { dispatcher },
            frameMatcher = FrameMatcher { _, _, _ -> activeMatches.toMap() },
            logRepository = LogRepository(),
            clockMs = {
                nowMs += 300L
                nowMs
            },
            sleeper = { _ -> },
            random = Random(42)
        )
        val completedField = AutomationEngine::class.java.getDeclaredField("completedRuns").apply { isAccessible = true }
        val enteredField = AutomationEngine::class.java.getDeclaredField("currentRunEnteredCombat").apply { isAccessible = true }
        completedField.setInt(engine, 35)
        enteredField.setBoolean(engine, true)
        setState(engine, FarmState.POST_QUEST_RESULTS)

        activeMatches.clear()
        activeMatches += matched(TemplateId.LIBRARY_HEADER, 0.28f, 0.14f)
        engine.runSingleTick() // primes FrameDiffDetector baseline and transitions to LIBRARY_LIST

        assertEquals(36, engine.snapshot.value.completedRuns)
        assertEquals(FarmState.LIBRARY_LIST, engine.snapshot.value.state)

        // Running another LIBRARY_LIST tick must also continue instead of stopping at 30
        engine.runSingleTick()
        assertEquals(FarmState.SELECT_DIFFICULTY, engine.snapshot.value.state)
    }

    @Test
    fun postShotVerificationBlocksTurnAdvanceWhenActiveBadgeDidNotMoveDespiteMotionSpike() = runTest {
        val dispatcher = FakeDispatcher()
        val logRepo = LogRepository()
        val shotBase = buildFourUnitFormationFrame(bgGray = 45)
        // Post-shot frame has a huge background spike (+70 luma) while all 4 badges remain stationary!
        val enemySpikeUnmoved = buildFourUnitFormationFrame(bgGray = 115)
        val frames = ArrayDeque<RgbImage>().apply {
            addLast(shotBase) // baseline
            addLast(shotBase) // still #1
            addLast(shotBase) // still #2 -> fires SMART shot with preShotActivePos locked on 1P!
            addLast(enemySpikeUnmoved) // sample #1: big spike, but 1P did NOT move
            addLast(enemySpikeUnmoved) // sample #2: still did NOT move
            addLast(enemySpikeUnmoved) // sample #3: still did NOT move
        }
        var nowMs = 10_000L
        val engine = AutomationEngine(
            frameProvider = { if (frames.isNotEmpty()) frames.removeFirst() else enemySpikeUnmoved },
            templatesProvider = { emptyMap() },
            settingsProvider = { AppSettings() },
            tapPointsProvider = { TapPointId.entries.associateWith { it.defaultPoint } },
            gestureDispatcherProvider = { dispatcher },
            frameMatcher = FrameMatcher { _, _, _ -> mapOf(matched(TemplateId.IN_BATTLE_ANCHOR, 0.08f, 0.76f)) },
            logRepository = logRepo,
            clockMs = {
                nowMs += 200L
                nowMs
            },
            sleeper = { _ -> },
            random = Random(7)
        )
        setState(engine, FarmState.IN_COMBAT)

        engine.runSingleTick()
        engine.runSingleTick()
        engine.runSingleTick()

        assertEquals(1, dispatcher.slingshots.size)
        assertEquals("Turn count must NOT advance when active badge stayed stationary", 0, engine.snapshot.value.currentTurnCount)
        assertEquals("expectedSlot must NOT desync when active badge stayed stationary", 1, engine.currentExpectedSlot())
    }

    @Test
    fun confirmDeckStaysInConfirmDeckWithCooldownUntilBattleAnchorAppears() = runTest {
        val (engine, dispatcher, matches) = buildHarness(stepMs = 400L)
        setState(engine, FarmState.CONFIRM_DECK)
        matches().clear()
        matches() += matched(TemplateId.START_QUEST_BTN, 0.50f, 0.81f, 0.96f)

        // First tap on START_QUEST_BTN must stay in CONFIRM_DECK (never jump straight to IN_COMBAT)
        engine.runSingleTick()
        assertEquals(1, dispatcher.taps.size)
        assertEquals(NormalizedPoint(0.50f, 0.81f), dispatcher.taps.last())
        assertEquals(FarmState.CONFIRM_DECK, engine.snapshot.value.state)

        // 400ms later (< 900ms cooldown): must NOT double-tap START_QUEST_BTN
        engine.runSingleTick()
        assertEquals(1, dispatcher.taps.size)
        assertEquals(FarmState.CONFIRM_DECK, engine.snapshot.value.state)

        // 1200ms after first tap (>= 900ms cooldown): retries tapping START_QUEST_BTN cleanly
        engine.runSingleTick()
        engine.runSingleTick()
        assertEquals(2, dispatcher.taps.size)
        assertEquals(FarmState.CONFIRM_DECK, engine.snapshot.value.state)

        // LOW_STAMINA_POPUP still routes cleanly to PRE_ENTRY_GUARDRAILS
        matches().clear()
        matches() += matched(TemplateId.LOW_STAMINA_POPUP, 0.50f, 0.38f, 0.96f)
        engine.runSingleTick()
        assertEquals(FarmState.PRE_ENTRY_GUARDRAILS, engine.snapshot.value.state)

        // Back to CONFIRM_DECK -> transitions to IN_COMBAT ONLY when an in-battle anchor appears
        setState(engine, FarmState.CONFIRM_DECK)
        matches().clear()
        matches() += matched(TemplateId.BATTLE_LABEL_ANCHOR, 0.15f, 0.93f, 0.95f)
        engine.runSingleTick()
        assertEquals(FarmState.IN_COMBAT, engine.snapshot.value.state)
    }

    @Test
    fun drawerTimeoutBlacklistsQuestAfterThreeConsecutiveFailures() = runTest {
        val dummyImg = RgbImage(20, 20, IntArray(400) { (0xFF shl 24) or 0x224466 })
        val detailTpl = com.msfarmer.library.vision.VisionTemplate(
            id = TemplateId.DIFFICULTY_DETAIL_BTN,
            image = dummyImg,
            roi = com.msfarmer.library.model.NormalizedRect(0.78f, 0.44f, 0.90f, 0.51f),
            sourceWidth = 540,
            sourceHeight = 960
        )
        val gridFrame = buildLibraryGridFrame(mapOf((0 to 0) to 1))
        val dispatcher = FakeDispatcher()
        val logRepo = LogRepository()
        val activeMatches = mutableMapOf<TemplateId, MatchResult>()
        var nowMs = 10_000L
        val engine = AutomationEngine(
            frameProvider = { gridFrame },
            templatesProvider = { mapOf(TemplateId.DIFFICULTY_DETAIL_BTN to detailTpl) },
            settingsProvider = { AppSettings() },
            tapPointsProvider = { TapPointId.entries.associateWith { it.defaultPoint } },
            gestureDispatcherProvider = { dispatcher },
            frameMatcher = FrameMatcher { _, _, _ -> activeMatches.toMap() },
            logRepository = logRepo,
            clockMs = {
                nowMs += 3_000L
                nowMs
            },
            sleeper = { _ -> },
            random = Random(42)
        )

        setState(engine, FarmState.LIBRARY_LIST)
        activeMatches[TemplateId.LIBRARY_HEADER] = matched(TemplateId.LIBRARY_HEADER, 0.28f, 0.14f).second
        engine.runSingleTick() // baseline frame (diff = 1.0 -> settle gate)

        // Timeout #1 on quest fingerprint -> returns to LIBRARY_LIST without blacklisting yet
        engine.runSingleTick()
        assertEquals(FarmState.SELECT_DIFFICULTY, engine.snapshot.value.state)
        engine.runSingleTick()
        assertEquals(FarmState.LIBRARY_LIST, engine.snapshot.value.state)
        assertEquals(0, engine.snapshot.value.blacklistedCount)

        // Timeout #2 on same quest fingerprint -> still retries without blacklisting yet
        engine.runSingleTick()
        assertEquals(FarmState.SELECT_DIFFICULTY, engine.snapshot.value.state)
        engine.runSingleTick()
        assertEquals(FarmState.LIBRARY_LIST, engine.snapshot.value.state)
        assertEquals(0, engine.snapshot.value.blacklistedCount)

        // Timeout #3 on same quest fingerprint -> blacklists quest!
        engine.runSingleTick()
        assertEquals(FarmState.SELECT_DIFFICULTY, engine.snapshot.value.state)
        engine.runSingleTick()
        assertEquals(FarmState.LIBRARY_LIST, engine.snapshot.value.state)
        assertEquals(1, engine.snapshot.value.blacklistedCount)
        assertEquals(1, engine.snapshot.value.skippedQuests)
    }

    @Test
    fun postShotNullActivePosRequiresBattleAnchorStillPresent() = runTest {
        val dispatcher = FakeDispatcher()
        val logRepo = LogRepository()
        var callIdx = 0
        val frames = listOf(
            solidPlayfieldFrame(40, 40, 40), // tick 1 baseline
            solidPlayfieldFrame(40, 40, 40), // tick 2 still #1
            solidPlayfieldFrame(40, 40, 40), // tick 3 still #2 -> fires!
            solidPlayfieldFrame(40, 40, 40), // resample #1
            solidPlayfieldFrame(40, 40, 40), // resample #2
            solidPlayfieldFrame(220, 220, 220) // post-shot fade spike (NO battle anchor)
        )
        var nowMs = 10_000L
        val engine = AutomationEngine(
            frameProvider = { frames.getOrElse(callIdx++) { frames.last() } },
            templatesProvider = { emptyMap() },
            settingsProvider = { AppSettings() },
            tapPointsProvider = { TapPointId.entries.associateWith { it.defaultPoint } },
            gestureDispatcherProvider = { dispatcher },
            frameMatcher = FrameMatcher { frame, _, _ ->
                // Return battle anchor ONLY on dark pre-shot frames, vanish on bright room-clear fade
                val r = (frame.pixels[0] ushr 16) and 0xFF
                if (r < 100) mapOf(matched(TemplateId.IN_BATTLE_ANCHOR, 0.08f, 0.76f))
                else emptyMap()
            },
            logRepository = logRepo,
            clockMs = {
                nowMs += 200L
                nowMs
            },
            sleeper = { _ -> },
            random = Random(7)
        )
        setState(engine, FarmState.IN_COMBAT)

        engine.runSingleTick()
        engine.runSingleTick()
        engine.runSingleTick()

        assertEquals(1, dispatcher.slingshots.size)
        assertEquals("Fade without battle anchor must NOT advance turn count", 0, engine.snapshot.value.currentTurnCount)
        assertEquals("Fade without battle anchor must NOT advance expectedSlot", 1, engine.currentExpectedSlot())
    }

    @Test
    fun clearedStampAndAutoRetireWorkWhenTemplatesExist() = runTest {
        // 1. CLEARED_STAMP -> overrides HIGHEST_FIRST to lowest difficulty slot
        val (csEngine, csDispatcher, csMatches) = buildHarness(
            settings = AppSettings(difficultyRoutingMode = DifficultyRoutingMode.HIGHEST_FIRST)
        )
        setState(csEngine, FarmState.SELECT_DIFFICULTY)
        csMatches() += matched(TemplateId.CLEARED_STAMP, 0.25f, 0.35f, 0.94f)
        csEngine.runSingleTick()
        assertEquals(TapPointId.DIFFICULTY_BOTTOM_SLOT.defaultPoint, csDispatcher.taps.last())

        // 2. Turn timeout with RETIRE_QUEST_BTN & CONFIRM_YES_BTN templates -> clean retire flow
        val dummyImg = dummyFrame()
        val dummyRect = com.msfarmer.library.model.NormalizedRect(0.1f, 0.1f, 0.2f, 0.2f)
        val retireTemplates = mapOf(
            TemplateId.RETIRE_QUEST_BTN to com.msfarmer.library.vision.VisionTemplate(TemplateId.RETIRE_QUEST_BTN, dummyImg, dummyRect, 540, 960),
            TemplateId.CONFIRM_YES_BTN to com.msfarmer.library.vision.VisionTemplate(TemplateId.CONFIRM_YES_BTN, dummyImg, dummyRect, 540, 960)
        )
        val retireDispatcher = FakeDispatcher()
        val retireMatches = mutableMapOf<TemplateId, MatchResult>()
        var nowMs = 10_000L
        val retireEngine = AutomationEngine(
            frameProvider = { dummyFrame() },
            templatesProvider = { retireTemplates },
            settingsProvider = { AppSettings(maxTurnsPerQuest = 6, maxSecondsPerQuest = 300) },
            tapPointsProvider = { TapPointId.entries.associateWith { it.defaultPoint } },
            gestureDispatcherProvider = { retireDispatcher },
            frameMatcher = FrameMatcher { _, _, _ -> retireMatches.toMap() },
            logRepository = LogRepository(),
            clockMs = {
                nowMs += 300L
                nowMs
            },
            sleeper = { _ -> },
            random = Random(42)
        )
        setState(retireEngine, FarmState.IN_COMBAT)
        val turnField = AutomationEngine::class.java.getDeclaredField("currentTurnCount").apply { isAccessible = true }
        turnField.setInt(retireEngine, 6)
        val questStartField = AutomationEngine::class.java.getDeclaredField("questStartedAtMs").apply { isAccessible = true }
        questStartField.setLong(retireEngine, 10_000L)

        retireMatches[TemplateId.BATTLE_MENU_BTN] = matched(TemplateId.BATTLE_MENU_BTN, 0.94f, 0.91f).second
        retireEngine.runSingleTick()
        assertEquals(NormalizedPoint(0.94f, 0.91f), retireDispatcher.taps.last())
        assertEquals(1, retireEngine.snapshot.value.skippedQuests)

        retireMatches.clear()
        retireMatches[TemplateId.RETIRE_QUEST_BTN] = matched(TemplateId.RETIRE_QUEST_BTN, 0.50f, 0.62f).second
        retireEngine.runSingleTick()
        assertEquals(NormalizedPoint(0.50f, 0.62f), retireDispatcher.taps.last())

        retireMatches.clear()
        retireMatches[TemplateId.CONFIRM_YES_BTN] = matched(TemplateId.CONFIRM_YES_BTN, 0.31f, 0.61f).second
        retireEngine.runSingleTick()
        assertEquals(NormalizedPoint(0.31f, 0.61f), retireDispatcher.taps.last())
        assertEquals(FarmState.POST_QUEST_RESULTS, retireEngine.snapshot.value.state)
    }

    @Test
    fun libraryListSkipsScanDuringHighFrameDiffAndPostSwipeCooldown() = runTest {
        val frameA = buildLibraryGridFrame(mapOf((0 to 0) to 1))
        val frameB = buildLibraryGridFrame(mapOf((0 to 0) to 1), bgGray = 90)
        var currentFrame = frameA
        val dispatcher = FakeDispatcher()
        val matches = mapOf(matched(TemplateId.LIBRARY_HEADER, 0.28f, 0.14f, 0.99f))
        var nowMs = 10_000L
        val engine = AutomationEngine(
            frameProvider = { currentFrame },
            templatesProvider = { emptyMap() },
            settingsProvider = { AppSettings() },
            tapPointsProvider = { TapPointId.entries.associateWith { it.defaultPoint } },
            gestureDispatcherProvider = { dispatcher },
            frameMatcher = FrameMatcher { _, _, _ -> matches },
            logRepository = LogRepository(),
            clockMs = { nowMs },
            sleeper = { _ -> },
            random = Random(42)
        )
        setState(engine, FarmState.LIBRARY_LIST)

        // Tick 1: baseline frame (frameDiff = 1.0 > 0.012f) -> must NOT tap or swipe
        engine.runSingleTick()
        assertTrue(dispatcher.taps.isEmpty())
        assertTrue(dispatcher.swipes.isEmpty())

        // Tick 2: big frame change (mid-scroll) -> must NOT tap or swipe
        nowMs += 200L
        currentFrame = frameB
        engine.runSingleTick()
        assertTrue(dispatcher.taps.isEmpty())
        assertTrue(dispatcher.swipes.isEmpty())

        // Tick 3: settled blank frame triggers scroll swipe (sets lastLibrarySwipeAtMs)
        val blankFrame = buildLibraryGridFrame(emptyMap())
        currentFrame = blankFrame
        nowMs += 200L
        engine.runSingleTick() // diff > 0.012f -> settles baseline first
        assertTrue(dispatcher.swipes.isEmpty())

        nowMs += 200L
        engine.runSingleTick() // settled blank -> dispatches scroll swipe!
        assertEquals(1, dispatcher.swipes.size)

        // Tick 4: 250ms after swipe (< 400ms cooldown), valid icon appears -> MUST wait!
        currentFrame = frameA
        nowMs += 250L
        engine.runSingleTick() // also updates diff baseline
        assertTrue("Must not tap during 400ms post-swipe cooldown", dispatcher.taps.isEmpty())

        // Tick 5: still settled after 400ms cooldown (>= 400ms) -> now taps col 0, row 0!
        nowMs += 200L
        engine.runSingleTick()
        assertEquals(1, dispatcher.taps.size)
        assertEquals(AutomationEngine.gridQuestTapPoint(0, 0), dispatcher.taps.last())
    }

    @Test
    fun libraryListIgnoresBlankDarkAndMonochromeHeaderTiles() = runTest {
        // Row 0 Col 0 = dark empty, Row 0 Col 1 = monochrome header (high std-dev, 0 chroma),
        // Row 0 Col 2..4 = empty, Row 1 Col 0 = empty, Row 1 Col 1 = valid colorful quest icon!
        val frame = buildLibraryGridFrame(mapOf((1 to 1) to 7))
        paintMonochromeHeaderTile(frame, col = 1, row = 0)

        assertFalse(
            "Empty dark tile must be rejected",
            AutomationEngine.isValidQuestTile(frame, AutomationEngine.gridQuestTileRect(0, 0))
        )
        assertFalse(
            "Monochrome header tile must be rejected despite high luminance std-dev",
            AutomationEngine.isValidQuestTile(frame, AutomationEngine.gridQuestTileRect(1, 0))
        )
        assertTrue(
            "Colorful quest icon tile must pass validity check",
            AutomationEngine.isValidQuestTile(frame, AutomationEngine.gridQuestTileRect(1, 1))
        )

        val dispatcher = FakeDispatcher()
        val matches = mapOf(matched(TemplateId.LIBRARY_HEADER, 0.28f, 0.14f, 0.99f))
        var nowMs = 10_000L
        val engine = AutomationEngine(
            frameProvider = { frame },
            templatesProvider = { emptyMap() },
            settingsProvider = { AppSettings() },
            tapPointsProvider = { TapPointId.entries.associateWith { it.defaultPoint } },
            gestureDispatcherProvider = { dispatcher },
            frameMatcher = FrameMatcher { _, _, _ -> matches },
            logRepository = LogRepository(),
            clockMs = {
                nowMs += 300L
                nowMs
            },
            sleeper = { _ -> },
            random = Random(42)
        )
        setState(engine, FarmState.LIBRARY_LIST)
        engine.runSingleTick() // baseline
        engine.runSingleTick() // settled scan -> skips blank & header, taps Row 1 Col 1!
        assertEquals(AutomationEngine.gridQuestTapPoint(1, 1), dispatcher.taps.last())
        assertTrue(dispatcher.swipes.isEmpty())
    }

    @Test
    fun libraryListScansRow2BeforeScrollingAndUsesShorterSwipe() = runTest {
        val populated = linkedMapOf<Pair<Int, Int>, Int>()
        for (c in 0 until AutomationEngine.GRID_5COL_COUNT) {
            populated[0 to c] = 10 + c
        }
        populated[1 to 2] = 99 // unblacklisted icon in Row 2 Col 3

        val frame = buildLibraryGridFrame(populated)
        val dispatcher = FakeDispatcher()
        val matches = mapOf(matched(TemplateId.LIBRARY_HEADER, 0.28f, 0.14f, 0.99f))
        var nowMs = 10_000L
        val engine = AutomationEngine(
            frameProvider = { frame },
            templatesProvider = { emptyMap() },
            settingsProvider = { AppSettings() },
            tapPointsProvider = { TapPointId.entries.associateWith { it.defaultPoint } },
            gestureDispatcherProvider = { dispatcher },
            frameMatcher = FrameMatcher { _, _, _ -> matches },
            logRepository = LogRepository(),
            clockMs = {
                nowMs += 500L
                nowMs
            },
            sleeper = { _ -> },
            random = Random(42)
        )

        // Blacklist all 5 Row 1 icons
        for (c in 0 until AutomationEngine.GRID_5COL_COUNT) {
            val rect = AutomationEngine.gridQuestTileRect(c, 0)
            val stats = com.msfarmer.library.vision.PerceptualHash.computeTileStats(frame, rect)
            val hash = com.msfarmer.library.vision.PerceptualHash.computeDHash(frame, rect)
            engine.addBlacklistEntry(AutomationEngine.QuestFingerprint(hash, stats.meanR, stats.meanG, stats.meanB))
        }

        setState(engine, FarmState.LIBRARY_LIST)
        engine.runSingleTick() // baseline
        engine.runSingleTick() // settled -> must pick Row 2 Col 3 BEFORE scrolling!
        assertEquals(AutomationEngine.gridQuestTapPoint(2, 1), dispatcher.taps.last())
        assertTrue("Must NOT scroll while Row 2 still has an unblacklisted quest", dispatcher.swipes.isEmpty())

        // Now blacklist Row 2 Col 3 as well -> next settled scan must swipe 0.72f -> 0.50f!
        val r2Rect = AutomationEngine.gridQuestTileRect(2, 1)
        val r2Stats = com.msfarmer.library.vision.PerceptualHash.computeTileStats(frame, r2Rect)
        val r2Hash = com.msfarmer.library.vision.PerceptualHash.computeDHash(frame, r2Rect)
        engine.addBlacklistEntry(AutomationEngine.QuestFingerprint(r2Hash, r2Stats.meanR, r2Stats.meanG, r2Stats.meanB))
        setState(engine, FarmState.LIBRARY_LIST)
        engine.runSingleTick()
        assertEquals(1, dispatcher.swipes.size)
        assertEquals(NormalizedPoint(0.50f, 0.72f), dispatcher.swipes.last().first)
        assertEquals(NormalizedPoint(0.50f, 0.50f), dispatcher.swipes.last().second)
    }

    @Test
    fun blacklistDHashThreshold5AndColorGuardPreventCollisions() = runTest {
        val baseHash = 0x0F0F_0F0F_0F0F_0F0FL
        val dist5Hash = baseHash xor 0b11111L      // Hamming distance 5
        val dist6Hash = baseHash xor 0b111111L     // Hamming distance 6
        val dist8Hash = baseHash xor 0b11111111L   // Hamming distance 8

        val baseFp = AutomationEngine.QuestFingerprint(baseHash, 200f, 60f, 60f)
        val sameColorDist5 = AutomationEngine.QuestFingerprint(dist5Hash, 205f, 62f, 58f)
        val sameColorDist6 = AutomationEngine.QuestFingerprint(dist6Hash, 200f, 60f, 60f)
        val sameColorDist8 = AutomationEngine.QuestFingerprint(dist8Hash, 200f, 60f, 60f)
        val diffColorSameHash = AutomationEngine.QuestFingerprint(baseHash, 40f, 120f, 220f)

        assertTrue("Distance 5 with matching color should match", AutomationEngine.isSameQuestFingerprint(baseFp, sameColorDist5))
        assertFalse("Distance 6 must NOT collide under DHASH_MAX_HAMMING=5", AutomationEngine.isSameQuestFingerprint(baseFp, sameColorDist6))
        assertFalse("Distance 8 must NOT collide under DHASH_MAX_HAMMING=5", AutomationEngine.isSameQuestFingerprint(baseFp, sameColorDist8))
        assertFalse("Distinct mean RGB must NOT collide even with identical dHash", AutomationEngine.isSameQuestFingerprint(baseFp, diffColorSameHash))
        assertEquals(5, AutomationEngine.DHASH_MAX_HAMMING)
    }

    private fun buildLibraryGridFrame(
        populatedCells: Map<Pair<Int, Int>, Int>,
        width: Int = 540,
        height: Int = 960,
        bgGray: Int = 24
    ): RgbImage {
        val bg = (0xFF shl 24) or (bgGray shl 16) or (bgGray shl 8) or bgGray
        val pixels = IntArray(width * height) { bg }
        val img = RgbImage(width, height, pixels)
        for ((cell, seed) in populatedCells) {
            paintTileIcon(img, col = cell.second, row = cell.first, seed = seed)
        }
        return img
    }

    private fun paintTileIcon(img: RgbImage, col: Int, row: Int, seed: Int) {
        val rect = AutomationEngine.gridQuestTileRect(col, row)
        val px = com.msfarmer.library.vision.CoordinateMapper.toPixelRect(rect, img.width, img.height)
        val rng = Random(seed * 997 + 13)
        // Generate an 8x8 high-contrast colorful block pattern unique to seed
        val blockColors = IntArray(64) { idx ->
            val bright = rng.nextBoolean()
            val baseR = if (bright) 180 + rng.nextInt(75) else 20 + rng.nextInt(55)
            val baseG = if (bright) 40 + rng.nextInt(180) else 20 + rng.nextInt(55)
            val baseB = if (bright) 20 + rng.nextInt(180) else 15 + rng.nextInt(60)
            // Guarantee strong chroma on every bright block
            val r = baseR.coerceIn(0, 255)
            val g = baseG.coerceIn(0, 255)
            val b = if (idx % 3 == 0 && bright) (baseB / 3).coerceIn(0, 255) else baseB.coerceIn(0, 255)
            (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        for (y in px.top until (px.top + px.height).coerceAtMost(img.height)) {
            val by = ((y - px.top) * 8 / px.height.coerceAtLeast(1)).coerceIn(0, 7)
            for (x in px.left until (px.left + px.width).coerceAtMost(img.width)) {
                val bx = ((x - px.left) * 8 / px.width.coerceAtLeast(1)).coerceIn(0, 7)
                img.pixels[y * img.width + x] = blockColors[by * 8 + bx]
            }
        }
    }

    private fun paintMonochromeHeaderTile(img: RgbImage, col: Int, row: Int) {
        val rect = AutomationEngine.gridQuestTileRect(col, row)
        val px = com.msfarmer.library.vision.CoordinateMapper.toPixelRect(rect, img.width, img.height)
        for (y in px.top until (px.top + px.height).coerceAtMost(img.height)) {
            for (x in px.left until (px.left + px.width).coerceAtMost(img.width)) {
                // High-contrast white vertical text-like stripes on dark gray (zero chroma)
                val v = if (((x - px.left) / 6) % 2 == 0 && y in (px.top + 8) until (px.top + px.height - 8)) 235 else 35
                img.pixels[y * img.width + x] = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
            }
        }
    }

    private fun buildFourUnitFormationFrame(bgGray: Int): RgbImage {
        val w = 540
        val h = 960
        val bg = (0xFF shl 24) or (bgGray shl 16) or (bgGray shl 8) or bgGray
        val pixels = IntArray(w * h) { bg }
        val cv = com.msfarmer.library.vision.CombatVision()
        val red = (0xFF shl 24) or (225 shl 16) or (25 shl 8) or 25
        val white = (0xFF shl 24) or (250 shl 16) or (250 shl 8) or 250
        val centersX = listOf(0.20f, 0.40f, 0.60f, 0.80f)
        val badgeTopY = (h * 0.62f).toInt()
        val bw = 48
        val bh = 18
        for (slot in 0 until 4) {
            val glyph = cv.defaultBadgeGlyph(slot)
            val x0 = (w * centersX[slot]).toInt() - bw / 2
            // White outline backing behind the 24x12 red glyph
            for (y in (badgeTopY - 2)..(badgeTopY + bh + 1)) {
                for (x in (x0 - 2)..(x0 + bw + 1)) {
                    if (x in 0 until w && y in 0 until h) {
                        pixels[y * w + x] = white
                    }
                }
            }
            for (gy in 0 until com.msfarmer.library.vision.CombatVision.GLYPH_H) {
                val sy0 = badgeTopY + (gy * bh) / com.msfarmer.library.vision.CombatVision.GLYPH_H
                val sy1 = badgeTopY + ((gy + 1) * bh) / com.msfarmer.library.vision.CombatVision.GLYPH_H
                for (gx in 0 until com.msfarmer.library.vision.CombatVision.GLYPH_W) {
                    if (glyph[gy * com.msfarmer.library.vision.CombatVision.GLYPH_W + gx] > 0.5f) {
                        val sx0 = x0 + (gx * bw) / com.msfarmer.library.vision.CombatVision.GLYPH_W
                        val sx1 = x0 + ((gx + 1) * bw) / com.msfarmer.library.vision.CombatVision.GLYPH_W
                        for (sy in sy0 until sy1.coerceAtLeast(sy0 + 1)) {
                            for (sx in sx0 until sx1.coerceAtLeast(sx0 + 1)) {
                                if (sx in 0 until w && sy in 0 until h) {
                                    pixels[sy * w + sx] = red
                                }
                            }
                        }
                    }
                }
            }
        }
        return RgbImage(w, h, pixels)
    }

    @Test
    fun loopJobSurvivesSingleTickExceptionAndRecoversOnNextTick() = runTest {
        val alerts = mutableListOf<Pair<String, String>>()
        val logRepo = LogRepository()
        val dispatcher = FakeDispatcher()
        var frameCalls = 0
        var sleepCalls = 0
        var nowMs = 10_000L
        lateinit var engine: AutomationEngine
        engine = AutomationEngine(
            frameProvider = {
                frameCalls++
                if (frameCalls == 1) {
                    throw IllegalStateException("Transient capture error")
                }
                solidPlayfieldFrame(40, 40, 40)
            },
            templatesProvider = { emptyMap() },
            settingsProvider = { AppSettings() },
            tapPointsProvider = { TapPointId.entries.associateWith { it.defaultPoint } },
            gestureDispatcherProvider = { dispatcher },
            frameMatcher = FrameMatcher { _, _, _ -> emptyMap() },
            logRepository = logRepo,
            onAlert = { t, m -> alerts.add(t to m) },
            clockMs = {
                nowMs += 100L
                nowMs
            },
            sleeper = { _ ->
                sleepCalls++
                if (sleepCalls >= 2) {
                    engine.stop("test complete")
                }
            },
            random = Random(42)
        )

        engine.start(this)
        testScheduler.advanceUntilIdle()

        assertTrue("Loop should have executed recovery tick after exception", frameCalls >= 2)
        assertTrue("Single exception must NOT trigger pause alert", alerts.isEmpty())
        assertTrue(
            "Should log [ANOMALY] state=LIBRARY_LIST reason=tick_exception",
            logRepo.logs.value.any {
                it.message.contains("[ANOMALY] state=LIBRARY_LIST reason=tick_exception") &&
                    it.message.contains("IllegalStateException")
            }
        )
    }

    @Test
    fun fiveConsecutiveTickExceptionsPauseLoopWithAlert() = runTest {
        val alerts = mutableListOf<Pair<String, String>>()
        val logRepo = LogRepository()
        val dispatcher = FakeDispatcher()
        var sleepCalls = 0
        var nowMs = 10_000L
        lateinit var engine: AutomationEngine
        engine = AutomationEngine(
            frameProvider = { throw RuntimeException("Persistent boom") },
            templatesProvider = { emptyMap() },
            settingsProvider = { AppSettings() },
            tapPointsProvider = { TapPointId.entries.associateWith { it.defaultPoint } },
            gestureDispatcherProvider = { dispatcher },
            frameMatcher = FrameMatcher { _, _, _ -> emptyMap() },
            logRepository = logRepo,
            onAlert = { t, m -> alerts.add(t to m) },
            clockMs = {
                nowMs += 100L
                nowMs
            },
            sleeper = { _ ->
                sleepCalls++
                if (engine.snapshot.value.isPaused || sleepCalls >= 10) {
                    engine.stop("test complete")
                }
            },
            random = Random(42)
        )

        engine.start(this)
        testScheduler.advanceUntilIdle()

        assertEquals(1, alerts.size)
        assertTrue("Alert should mention consecutive exceptions", alerts.first().first.contains("連續異常"))
        val exceptionLogs = logRepo.logs.value.count {
            it.message.contains("[ANOMALY] state=LIBRARY_LIST reason=tick_exception")
        }
        assertEquals(AutomationEngine.MAX_CONSECUTIVE_TICK_ERRORS, exceptionLogs)
    }

    @Test
    fun prolongedNullFramesTriggerHeartbeatLogAndMediaProjectionPauseAlert() = runTest {
        val alerts = mutableListOf<Pair<String, String>>()
        val logRepo = LogRepository()
        val dispatcher = FakeDispatcher()
        var nowMs = 10_000L
        val engine = AutomationEngine(
            frameProvider = { null },
            templatesProvider = { emptyMap() },
            settingsProvider = { AppSettings() },
            tapPointsProvider = { TapPointId.entries.associateWith { it.defaultPoint } },
            gestureDispatcherProvider = { dispatcher },
            frameMatcher = FrameMatcher { _, _, _ -> emptyMap() },
            logRepository = logRepo,
            onAlert = { t, m -> alerts.add(t to m) },
            clockMs = { nowMs },
            sleeper = { _ -> },
            random = Random(42)
        )
        setState(engine, FarmState.LIBRARY_LIST)

        // t = 0s -> initial wait log, not paused
        engine.runSingleTick()
        assertFalse(engine.snapshot.value.isPaused)
        assertTrue(alerts.isEmpty())

        // t = 2.5s -> heartbeat warning log, still not paused
        nowMs += 2_500L
        engine.runSingleTick()
        assertFalse(engine.snapshot.value.isPaused)
        assertTrue(alerts.isEmpty())
        assertTrue(
            "Should log null-frame heartbeat before 5s stall timeout",
            logRepo.logs.value.any { it.message.contains("已連續 2 秒無畫面") }
        )

        // t = 5.2s -> exceeds NULL_FRAME_STALL_TIMEOUT_MS -> auto-pause with MediaProjection alert
        nowMs += 2_700L
        engine.runSingleTick()
        assertTrue("Prolonged null frames must auto-pause", engine.snapshot.value.isPaused)
        assertEquals(1, alerts.size)
        assertTrue("Alert must mention MediaProjection", alerts.first().second.contains("MediaProjection"))
        assertTrue(
            "Should log [ANOMALY] state=LIBRARY_LIST reason=null_frame_stall",
            logRepo.logs.value.any { it.message.contains("[ANOMALY] state=LIBRARY_LIST reason=null_frame_stall") }
        )
    }
}

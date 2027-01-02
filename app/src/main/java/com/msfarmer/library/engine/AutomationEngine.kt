package com.msfarmer.library.engine

import com.msfarmer.library.accessibility.GestureDispatcher
import com.msfarmer.library.data.LogRepository
import com.msfarmer.library.model.AppSettings
import com.msfarmer.library.model.DifficultyRoutingMode
import com.msfarmer.library.model.EngineSnapshot
import com.msfarmer.library.model.FarmState
import com.msfarmer.library.model.LibraryViewMode
import com.msfarmer.library.model.MatchResult
import com.msfarmer.library.model.NormalizedPoint
import com.msfarmer.library.model.NormalizedRect
import com.msfarmer.library.model.StaminaMode
import com.msfarmer.library.model.TapPointId
import com.msfarmer.library.model.TemplateId
import com.msfarmer.library.vision.AllyAimResult
import com.msfarmer.library.vision.CombatVision
import com.msfarmer.library.vision.FrameDiffDetector
import com.msfarmer.library.vision.PerceptualHash
import com.msfarmer.library.vision.PlayfieldSettlementTracker
import com.msfarmer.library.vision.RgbImage
import com.msfarmer.library.vision.ShotDebugMetadata
import com.msfarmer.library.vision.SlingshotDragVector
import com.msfarmer.library.vision.VisionEngine
import com.msfarmer.library.vision.VisionTemplate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.random.Random

fun interface FrameMatcher {
    fun matchAll(
        frame: RgbImage,
        templates: Map<TemplateId, VisionTemplate>,
        threshold: Float
    ): Map<TemplateId, MatchResult>
}

class DefaultFrameMatcher(internal val visionEngine: VisionEngine) : FrameMatcher {
    override fun matchAll(
        frame: RgbImage,
        templates: Map<TemplateId, VisionTemplate>,
        threshold: Float
    ): Map<TemplateId, MatchResult> {
        val prepared = visionEngine.prepareFrame(frame)
        return matchAllPrepared(prepared, templates, threshold)
    }

    fun matchAllPrepared(
        prepared: RgbImage,
        templates: Map<TemplateId, VisionTemplate>,
        threshold: Float
    ): Map<TemplateId, MatchResult> {
        val out = LinkedHashMap<TemplateId, MatchResult>(templates.size)
        for ((id, tpl) in templates) {
            out[id] = visionEngine.matchTemplate(prepared, tpl, threshold)
        }
        return out
    }
}

class AutomationEngine(
    private val frameProvider: () -> RgbImage?,
    private val templatesProvider: () -> Map<TemplateId, VisionTemplate>,
    private val settingsProvider: () -> AppSettings,
    private val tapPointsProvider: () -> Map<TapPointId, NormalizedPoint>,
    private val gestureDispatcherProvider: () -> GestureDispatcher?,
    private val frameMatcher: FrameMatcher,
    private val logRepository: LogRepository,
    private val combatVision: CombatVision = CombatVision(),
    private val onAlert: (title: String, message: String) -> Unit = { _, _ -> },
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val sleeper: suspend (Long) -> Unit = { delay(it) },
    private val random: Random = Random.Default,
    var saveShotSnapshots: Boolean = true,
    private val onSaveShotSnapshot: (frame: RgbImage, meta: ShotDebugMetadata) -> Unit = { _, _ -> }
) {
    private val frameDiffDetector = FrameDiffDetector()
    private val playfieldSettlement = PlayfieldSettlementTracker()
    private val quickVisionEngine = VisionEngine()

    private val _snapshot = MutableStateFlow(EngineSnapshot())
    val snapshot: StateFlow<EngineSnapshot> = _snapshot.asStateFlow()

    private var loopJob: Job? = null

    // FSM tracking
    private var currentState: FarmState = FarmState.IDLE
    private var stateEnteredAtMs: Long = 0L
    private var sessionStartedAtMs: Long = 0L
    private var questStartedAtMs: Long = 0L
    private var lastActionAtMs: Long = 0L
    private var lastConfirmDeckTapAtMs: Long = 0L
    private var lastStageTipTapAtMs: Long = 0L
    private var lastNavTapAtMs: Long = 0L
    private var lastCombatShotAtMs: Long = 0L
    private var lastHighMotionAtMs: Long = 0L
    private var postLaunchWaitUntilMs: Long = 0L
    private var lastRapidSkipAtMs: Long = 0L
    private var postQuestButtonCooldownUntilMs: Long = 0L
    private var postQuestSafeTapCount: Int = 0
    private var postQuestNavStarted: Boolean = false
    private var consecutiveMissingBattleAnchorFrames: Int = 0
    private var watchdogDismissAttempted: Boolean = false

    // Session metrics & blacklist
    private var completedRuns: Int = 0
    private var skippedQuests: Int = 0
    private var estimatedOrbs: Int = 0
    private var totalClearDurationMs: Long = 0L
    private var currentTurnCount: Int = 0
    private var expectedSlot: Int = 1 // 1..4 (1P -> 2P -> 3P -> 4P)
    private var consecutiveLowDiffShots: Int = 0
    private var consecutiveStagnantScrolls: Int = 0
    private var shotCycleIndex: Int = 0
    private var consecutiveTickErrors: Int = 0
    private var firstNullFrameAtMs: Long = 0L
    private var lastNullFrameLogAtMs: Long = 0L

    // Active quest / retire / helper flags
    private var currentQuestFingerprint: QuestFingerprint? = null
    private var drawerTimeoutQuestFingerprint: QuestFingerprint? = null
    private var consecutiveDrawerTimeouts: Int = 0
    private val blacklistedQuests = mutableListOf<QuestFingerprint>()
    private var lastLibrarySwipeAtMs: Long = 0L
    private var lastScrolledGridHashes: List<Long> = emptyList()
    private var currentRunEnteredCombat: Boolean = false
    private var currentRunAborted: Boolean = false
    private var awaitingStaminaConfirm: Boolean = false
    private var awaitingStaminaOk: Boolean = false
    // 0=idle, 1=select 0pt option (全屬性的書庫點數消耗0), 2=confirm yes, 3=dismiss final OK
    private var goldenBellStage: Int = 0
    private var goldenBellStageEnteredAtMs: Long = 0L
    private var lastGoldenBellAttemptAtMs: Long = 0L
    private var lastBadgeSnapshot: List<NormalizedPoint> = emptyList()
    private var consecutiveStationaryBadgeFrames: Int = 0
    private var awaitingGiveUpConfirm: Boolean = false
    private var retireStage: Int = 0 // 0=none, 1=menu tapped, 2=retire tapped
    private var retireStageEnteredAtMs: Long = 0L
    private var extraChanceConfirmUntilMs: Long = 0L
    private var extraChanceSafeTapHoldUntilMs: Long = 0L
    private var extraChanceConfirmCount: Int = 0
    private var helperSelectAttempt: Int = 0

    fun start(scope: CoroutineScope) {
        if (loopJob?.isActive == true) {
            if (_snapshot.value.isPaused) resume()
            return
        }
        val now = clockMs()
        val settings = settingsProvider().sanitized()
        completedRuns = 0
        skippedQuests = 0
        estimatedOrbs = 0
        totalClearDurationMs = 0L
        sessionStartedAtMs = now
        resetTransientFlags()
        frameDiffDetector.reset()
        val goalText = if (settings.maxRuns > 0) "目標 ${settings.maxRuns} 場" else "無上限模式"
        transitionTo(FarmState.LIBRARY_LIST, "開始高效率追憶書庫農珠（$goalText）")
        publishSnapshot(isRunning = true, isPaused = false, reason = "運作中")

        loopJob = scope.launch {
            while (isActive && _snapshot.value.isRunning) {
                if (_snapshot.value.isPaused) {
                    sleeper(300L)
                    continue
                }
                val tickStart = clockMs()
                try {
                    runSingleTick()
                    consecutiveTickErrors = 0
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    consecutiveTickErrors++
                    val errName = t::class.java.simpleName
                    val errMsg = t.message ?: "unknown"
                    logRepository.append(
                        currentState,
                        "單次迴圈例外 ($consecutiveTickErrors/$MAX_CONSECUTIVE_TICK_ERRORS)：$errName: $errMsg [ANOMALY] state=${currentState.name} reason=tick_exception",
                        "ERROR"
                    )
                    if (consecutiveTickErrors >= MAX_CONSECUTIVE_TICK_ERRORS) {
                        consecutiveTickErrors = 0
                        pauseWithAlert(
                            "偵測到連續異常已暫停",
                            "自動化迴圈連續發生 $MAX_CONSECUTIVE_TICK_ERRORS 次例外（$errName: $errMsg），已安全暫停"
                        )
                    }
                }
                val elapsed = (clockMs() - tickStart).coerceAtLeast(0L)
                val targetPoll = currentPollIntervalMs()
                val remaining = (targetPoll - elapsed).coerceAtLeast(30L)
                sleeper(remaining)
            }
        }
    }

    fun clearSessionBlacklist() {
        blacklistedQuests.clear()
        logRepository.append(currentState, "已清除本次工作階段關卡黑名單")
        publishTelemetry(clockMs())
    }

    fun isHashBlacklisted(hash: Long): Boolean =
        blacklistedQuests.any { PerceptualHash.isSimilar(it.dHash, hash, DHASH_MAX_HAMMING) }

    internal fun isFingerprintBlacklisted(fp: QuestFingerprint): Boolean =
        blacklistedQuests.any { isSameQuestFingerprint(it, fp) }

    internal fun addBlacklistEntry(fp: QuestFingerprint) {
        if (!isFingerprintBlacklisted(fp)) {
            blacklistedQuests.add(fp)
        }
    }

    fun pause(reason: String = "使用者手動暫停") {
        if (!_snapshot.value.isRunning) return
        logRepository.append(currentState, "暫停：$reason [STATE] from=${currentState.name} to=PAUSED", "WARN")
        publishSnapshot(isRunning = true, isPaused = true, reason = reason)
    }

    fun resume() {
        if (!_snapshot.value.isRunning) return
        val now = clockMs()
        stateEnteredAtMs = now
        watchdogDismissAttempted = false
        consecutiveTickErrors = 0
        firstNullFrameAtMs = 0L
        lastNullFrameLogAtMs = 0L
        logRepository.append(currentState, "繼續執行 [STATE] from=PAUSED to=${currentState.name}")
        publishSnapshot(isRunning = true, isPaused = false, reason = "運作中")
    }

    fun stop(reason: String = "使用者手動停止") {
        val prev = currentState
        loopJob?.cancel()
        loopJob = null
        currentState = FarmState.STOPPED
        resetTransientFlags()
        logRepository.append(FarmState.STOPPED, "停止：$reason [STATE] from=${prev.name} to=STOPPED", "INFO")
        publishSnapshot(isRunning = false, isPaused = false, reason = reason)
    }

    private fun stopWithAlert(title: String, reason: String) {
        val prev = currentState
        loopJob?.cancel()
        loopJob = null
        currentState = FarmState.STOPPED
        resetTransientFlags()
        logRepository.append(
            FarmState.STOPPED,
            "安全停止：$reason [STATE] from=${prev.name} to=STOPPED [ANOMALY] state=${prev.name} reason=stopped",
            "WARN"
        )
        publishSnapshot(isRunning = false, isPaused = false, reason = reason)
        onAlert(title, reason)
    }

    private fun pauseWithAlert(title: String, reason: String) {
        logRepository.append(
            currentState,
            "安全暫停：$reason [STATE] from=${currentState.name} to=PAUSED [ANOMALY] state=${currentState.name} reason=paused",
            "WARN"
        )
        publishSnapshot(isRunning = true, isPaused = true, reason = reason)
        onAlert(title, reason)
    }

    /**
     * Adaptive polling: 180-220ms (~5 FPS) in menu/results, 450-600ms (~2 FPS) in combat animation.
     */
    internal fun currentPollIntervalMs(): Long {
        return when (currentState) {
            FarmState.POST_QUEST_RESULTS -> POST_QUEST_POLL_MS
            FarmState.IN_COMBAT -> COMBAT_POLL_MS
            else -> MENU_POLL_MS
        }
    }

    internal suspend fun runSingleTick() {
        val now = clockMs()
        val settings = settingsProvider().sanitized()
        val dispatcher = gestureDispatcherProvider()
        if (dispatcher == null || !dispatcher.isReady()) {
            pauseWithAlert("無障礙服務未就緒", "請先開啟無障礙手勢服務後再繼續")
            return
        }

        val frame = frameProvider()
        if (frame == null) {
            if (firstNullFrameAtMs == 0L) {
                firstNullFrameAtMs = now
                lastNullFrameLogAtMs = now
                logRepository.append(currentState, "等待螢幕擷取畫面...", "WARN")
            } else {
                val nullElapsedMs = now - firstNullFrameAtMs
                if (nullElapsedMs >= NULL_FRAME_STALL_TIMEOUT_MS) {
                    val sec = nullElapsedMs / 1000L
                    logRepository.append(
                        currentState,
                        "螢幕擷取連續 ${sec} 秒為空 [ANOMALY] state=${currentState.name} reason=null_frame_stall",
                        "ERROR"
                    )
                    firstNullFrameAtMs = 0L
                    lastNullFrameLogAtMs = 0L
                    pauseWithAlert(
                        "螢幕擷取中斷（MediaProjection）",
                        "連續 $sec 秒無法取得螢幕畫面，請重新授權螢幕擷取（MediaProjection）後再繼續"
                    )
                } else if (now - lastNullFrameLogAtMs >= NULL_FRAME_HEARTBEAT_LOG_MS) {
                    lastNullFrameLogAtMs = now
                    val sec = nullElapsedMs / 1000L
                    logRepository.append(currentState, "等待螢幕擷取畫面中（已連續 ${sec} 秒無畫面）...", "WARN")
                }
            }
            return
        }
        firstNullFrameAtMs = 0L
        lastNullFrameLogAtMs = 0L

        val templates = templatesProvider()
        val includeOkButtons = (goldenBellStage == 3) ||
            (currentState == FarmState.IN_COMBAT)
        val scopedTemplates = relevantTemplatesForState(
            currentState,
            templates,
            includeOkButtons,
            includeGoldenBell = (goldenBellStage > 0)
        )
        val frameDiff = frameDiffDetector.computeDiffAndUpdate(frame)
        val preparedFrame: RgbImage?
        val matches: Map<TemplateId, MatchResult>
        if (frameMatcher is DefaultFrameMatcher) {
            preparedFrame = frameMatcher.visionEngine.prepareFrame(frame)
            matches = frameMatcher.matchAllPrepared(preparedFrame, scopedTemplates, settings.matchThreshold)
        } else {
            preparedFrame = null
            matches = frameMatcher.matchAll(frame, scopedTemplates, settings.matchThreshold)
        }
        val topMatches = matches.values.sortedByDescending { it.score }.take(5)

        publishTelemetry(now, topMatches, frameDiff)

        // Global safety & network interrupts
        if (handleGlobalInterrupts(matches, settings, dispatcher, now)) {
            return
        }

        // Watchdog check
        if (handleWatchdogs(matches, settings, dispatcher, now, topMatches)) {
            return
        }

        // Fast menu responsiveness: minimal debounce only so we don't double-tap same frame
        val minDebounce = 95L
        if (currentState != FarmState.IN_COMBAT &&
            currentState != FarmState.POST_QUEST_RESULTS &&
            now - lastActionAtMs < minDebounce
        ) {
            return
        }

        when (currentState) {
            FarmState.LIBRARY_LIST -> handleLibraryList(frame, preparedFrame, templates, matches, settings, dispatcher, frameDiff, now)
            FarmState.SELECT_DIFFICULTY -> handleSelectDifficulty(frame, preparedFrame, templates, matches, settings, dispatcher, now)
            FarmState.SELECT_MODE -> handleSelectMode(matches, settings, dispatcher, now)
            FarmState.PRE_ENTRY_GUARDRAILS -> handlePreEntryGuardrails(matches, settings, dispatcher, now)
            FarmState.SELECT_HELPER -> handleSelectHelper(matches, settings, dispatcher, frameDiff, now)
            FarmState.CONFIRM_DECK -> handleConfirmDeck(matches, settings, dispatcher, now)
            FarmState.IN_COMBAT -> handleInCombat(frame, templates, matches, settings, dispatcher, frameDiff, now)
            FarmState.POST_QUEST_RESULTS -> handlePostQuestResults(templates, matches, settings, dispatcher, now)
            FarmState.IDLE, FarmState.PAUSED, FarmState.STOPPED -> Unit
        }
    }

    private suspend fun handleGlobalInterrupts(
        matches: Map<TemplateId, MatchResult>,
        settings: AppSettings,
        dispatcher: GestureDispatcher,
        now: Long
    ): Boolean {
        // 1. Monster Box Full -> HARD GUARDRAIL: Pause + Alert, NEVER expand with orbs
        if (matches[TemplateId.BOX_FULL_POPUP]?.matched == true) {
            if (settings.pauseOnBoxFull) {
                pauseWithAlert("怪物箱已滿", "怪物箱已滿，請先整理怪物箱（絕不使用寶珠擴充）")
            } else {
                stopWithAlert("怪物箱已滿", "怪物箱已滿，已自動停止")
            }
            return true
        }

        // 4. Insufficient Library Points -> Auto-use Golden Bell (任選鈴 → 全屬性的書庫點數消耗0 → 是 → OK)
        // Strict high-confidence guardrail (>= 0.88, NEVER tap Orbs) + timeout/cooldown against 0-bell loops.
        if (goldenBellStage != 0) {
            if (now - goldenBellStageEnteredAtMs > GOLDEN_BELL_FLOW_TIMEOUT_MS) {
                goldenBellStage = 0
                stopWithAlert(
                    "任選鈴啟用逾時",
                    "自動使用任選鈴逾時（可能已無任選鈴或尚未擷取「全屬性的書庫點數消耗0」模板），已安全停止"
                )
                return true
            }
            when (goldenBellStage) {
                1 -> {
                    val zeroPtOpt = matches[TemplateId.GOLDEN_BELL_ZERO_PT_OPTION]
                    if (zeroPtOpt != null && zeroPtOpt.matched && zeroPtOpt.score >= STAMINA_MIN_HIGH_CONFIDENCE) {
                        performTap(
                            dispatcher,
                            NormalizedPoint(0.81f, zeroPtOpt.centerNormY),
                            settings,
                            now,
                            "任選鈴選單：點擊「全屬性的書庫點數消耗0」(score=${"%.2f".format(zeroPtOpt.score)})"
                        )
                        goldenBellStage = 2
                        goldenBellStageEnteredAtMs = now
                        return true
                    }
                    // Fallback if a simplified build jumps directly to confirmation modal
                    val confirmYes = matches[TemplateId.CONFIRM_YES_BTN]
                    if (confirmYes != null &&
                        confirmYes.matched &&
                        matches[TemplateId.MIRACLE_CAN_POPUP]?.matched != true &&
                        matches[TemplateId.CONTINUE_CAN_POPUP]?.matched != true
                    ) {
                        performTap(
                            dispatcher,
                            NormalizedPoint(confirmYes.centerNormX, confirmYes.centerNormY),
                            settings,
                            now,
                            "確認使用任選鈴（開啟書庫點數消耗 0）"
                        )
                        goldenBellStage = 3
                        goldenBellStageEnteredAtMs = now
                        return true
                    }
                    return true
                }
                2 -> {
                    val confirmYes = matches[TemplateId.CONFIRM_YES_BTN]
                    if (confirmYes != null &&
                        confirmYes.matched &&
                        matches[TemplateId.MIRACLE_CAN_POPUP]?.matched != true &&
                        matches[TemplateId.CONTINUE_CAN_POPUP]?.matched != true
                    ) {
                        performTap(
                            dispatcher,
                            NormalizedPoint(confirmYes.centerNormX, confirmYes.centerNormY),
                            settings,
                            now,
                            "確認使用任選鈴（開啟書庫點數消耗 0）"
                        )
                        goldenBellStage = 3
                        goldenBellStageEnteredAtMs = now
                        return true
                    }
                    return true
                }
                3 -> {
                    val okBtn = matches[TemplateId.MODAL_OK_BTN]?.takeIf { it.matched }
                        ?: matches[TemplateId.RESULT_OK_BTN]?.takeIf { it.matched }
                    if (okBtn != null) {
                        performTap(
                            dispatcher,
                            NormalizedPoint(okBtn.centerNormX, okBtn.centerNormY),
                            settings,
                            now,
                            "任選鈴已啟用（書庫點數消耗 0），點擊 OK 繼續"
                        )
                        goldenBellStage = 0
                        transitionTo(FarmState.LIBRARY_LIST, "任選鈴已啟用，返回追憶書庫繼續農珠")
                        return true
                    }
                    if (matches[TemplateId.LIBRARY_HEADER]?.matched == true &&
                        now - goldenBellStageEnteredAtMs >= 1200L
                    ) {
                        goldenBellStage = 0
                        transitionTo(FarmState.LIBRARY_LIST, "任選鈴已啟用，返回追憶書庫繼續農珠")
                        return true
                    }
                    return true
                }
            }
        }
        if (matches[TemplateId.INSUFFICIENT_POINTS_POPUP]?.matched == true) {
            val canRetryBell = lastGoldenBellAttemptAtMs == 0L ||
                (now - lastGoldenBellAttemptAtMs) >= GOLDEN_BELL_RETRY_COOLDOWN_MS
            if (settings.autoUseGoldenBell && canRetryBell) {
                val bellBtn = matches[TemplateId.USE_GOLDEN_BELL_BTN]
                if (bellBtn != null && bellBtn.matched && bellBtn.score >= STAMINA_MIN_HIGH_CONFIDENCE) {
                    performTap(
                        dispatcher,
                        NormalizedPoint(bellBtn.centerNormX, bellBtn.centerNormY),
                        settings,
                        now,
                        "書庫點數耗盡 → 點擊右下角「任選鈴」按鈕 (score=${"%.2f".format(bellBtn.score)})"
                    )
                    goldenBellStage = 1
                    goldenBellStageEnteredAtMs = now
                    lastGoldenBellAttemptAtMs = now
                    return true
                }
            }
            matches[TemplateId.RESULT_OK_BTN]?.takeIf { it.matched }?.let { ok ->
                performTap(dispatcher, NormalizedPoint(ok.centerNormX, ok.centerNormY), settings, now, "關閉書庫點數不足視窗")
            }
            stopWithAlert(
                "今日書庫點數已耗盡",
                "今日書庫點數已耗盡且未高信心偵測到任選鈴，已安全停止（嚴格禁止消耗寶珠；已完成 $completedRuns 場，預估獲得 $estimatedOrbs 顆寶珠）"
            )
            return true
        }

        return false
    }

    private suspend fun handleLibraryList(
        frame: RgbImage,
        preparedFrame: RgbImage?,
        templates: Map<TemplateId, VisionTemplate>,
        matches: Map<TemplateId, MatchResult>,
        settings: AppSettings,
        dispatcher: GestureDispatcher,
        frameDiff: Float,
        now: Long
    ) {
        if (settings.maxRuns > 0 && completedRuns >= settings.maxRuns) {
            stopWithAlert("農珠目標達成", "已完成 $completedRuns/${settings.maxRuns} 場（預估獲得 $estimatedOrbs 顆寶珠）")
            return
        }

        // State priority: always evaluate downstream screens AND SELECT_DIFFICULTY BEFORE LIBRARY_LIST
        // (because LIBRARY_HEADER remains visible while the difficulty drawer is open).
        if (matches[TemplateId.MODAL_OK_BTN]?.matched == true ||
            matches[TemplateId.RESULT_OK_BTN]?.matched == true ||
            matches[TemplateId.CLEAR_SUMMARY_OK_LEFT]?.matched == true ||
            matches[TemplateId.EXTRA_CHANCE_GIVE_UP_BTN]?.matched == true ||
            matches[TemplateId.EXTRA_CHANCE_FINAL_CONFIRM_BTN]?.matched == true ||
            matches[TemplateId.CLEAR_BANNER]?.matched == true
        ) {
            lastRapidSkipAtMs = 0L
            postQuestNavStarted = false
            transitionTo(FarmState.POST_QUEST_RESULTS, "偵測到結算 / 勝利彈窗，進入高速結算")
            return
        }
        matches[TemplateId.ADVENTURE_LIBRARY_BTN]?.takeIf { it.matched }?.let { btn ->
            if (now - lastNavTapAtMs < HOME_HUB_NAV_COOLDOWN_MS) return
            lastNavTapAtMs = now
            performTap(dispatcher, NormalizedPoint(btn.centerNormX, btn.centerNormY), settings, now, "點擊冒險選單「追憶書庫」入口")
            stateEnteredAtMs = now
            return
        }
        matches[TemplateId.HOME_ADVENTURE_BTN]?.takeIf { it.matched }?.let { btn ->
            if (now - lastNavTapAtMs < HOME_HUB_NAV_COOLDOWN_MS) return
            lastNavTapAtMs = now
            logRepository.append(currentState, "長按主選單「冒險 (SHORT CUT)」1.5 秒直達追憶書庫 (${"%.2f".format(btn.centerNormX)}, ${"%.2f".format(btn.centerNormY)})")
            dispatcher.longPress(NormalizedPoint(btn.centerNormX, btn.centerNormY), HOME_SHORTCUT_HOLD_MS)
            lastActionAtMs = now
            stateEnteredAtMs = now
            return
        }
        if (matches[TemplateId.IN_BATTLE_ANCHOR]?.matched == true ||
            matches[TemplateId.BATTLE_LABEL_ANCHOR]?.matched == true
        ) {
            enterCombat(now)
            return
        }
        if (matches[TemplateId.SOLO_PLAY_BTN]?.matched == true) {
            transitionTo(FarmState.SELECT_MODE, "偵測到單人遊玩畫面")
            return
        }
        if (matches[TemplateId.HELPER_SCREEN_HEADER]?.matched == true) {
            helperSelectAttempt = 0
            transitionTo(FarmState.SELECT_HELPER, "偵測到選擇幫手畫面")
            return
        }
        if (matches[TemplateId.START_QUEST_BTN]?.matched == true) {
            transitionTo(FarmState.CONFIRM_DECK, "偵測到出擊畫面")
            return
        }
        // Only treat DIFFICULTY_DETAIL_BTN as a library difficulty drawer when LIBRARY_HEADER is ALSO
        // visible — prevents accidentally entering Event Quest (活動冒險) rows that share the cyan 詳情 icon!
        if (matches[TemplateId.LIBRARY_HEADER]?.matched == true &&
            matches[TemplateId.DIFFICULTY_DETAIL_BTN]?.matched == true
        ) {
            transitionTo(FarmState.SELECT_DIFFICULTY, "偵測到難易度抽屜（優先於書庫列表）")
            handleSelectDifficulty(frame, preparedFrame, templates, matches, settings, dispatcher, now)
            return
        }

        if (matches[TemplateId.LIBRARY_HEADER]?.matched != true) {
            matches[TemplateId.RESULT_OK_BTN]?.takeIf { it.matched }?.let { ok ->
                performTap(dispatcher, NormalizedPoint(ok.centerNormX, ok.centerNormY), settings, now, "關閉殘留結算視窗")
            }
            return
        }

        // Frame-settle & post-swipe gate: skip scanning/tapping/scrolling while the list is still moving.
        if (frameDiff > LIBRARY_SETTLE_MAX_FRAME_DIFF ||
            (lastLibrarySwipeAtMs > 0L && now - lastLibrarySwipeAtMs < LIBRARY_SWIPE_SETTLE_MS)
        ) {
            return
        }

        val scannedHashes = mutableListOf<Long>()
        when (settings.libraryViewMode) {
            LibraryViewMode.GRID_5COL -> {
                for (row in 0 until GRID_5COL_ROWS) {
                    for (col in 0 until GRID_5COL_COUNT) {
                        val tileRect = gridQuestTileRect(col, row)
                        val stats = PerceptualHash.computeTileStats(frame, tileRect)
                        if (!isValidQuestTile(stats)) {
                            continue
                        }
                        val tileHash = PerceptualHash.computeDHash(frame, tileRect)
                        val fp = QuestFingerprint(tileHash, stats.meanR, stats.meanG, stats.meanB)
                        scannedHashes.add(tileHash)
                        if (!isFingerprintBlacklisted(fp)) {
                            consecutiveStagnantScrolls = 0
                            lastScrolledGridHashes = emptyList()
                            currentQuestFingerprint = fp
                            val pt = gridQuestTapPoint(col, row)
                            performTap(dispatcher, pt, settings, now, "點擊未黑名單關卡（網格第 ${row + 1} 列第 ${col + 1} 欄）")
                            transitionTo(FarmState.SELECT_DIFFICULTY, "進入難易度選擇")
                            return
                        }
                    }
                }
            }
            LibraryViewMode.LIST_ROWS -> {
                val rowIds = listOf(TapPointId.QUEST_ROW_1, TapPointId.QUEST_ROW_2, TapPointId.QUEST_ROW_3)
                for (rowId in rowIds) {
                    val pt = tapPoint(rowId)
                    val rowRect = questRowBannerRect(pt)
                    val stats = PerceptualHash.computeTileStats(frame, rowRect)
                    val rowHash = PerceptualHash.computeDHash(frame, rowRect)
                    val fp = QuestFingerprint(rowHash, stats.meanR, stats.meanG, stats.meanB)
                    scannedHashes.add(rowHash)
                    if (!isFingerprintBlacklisted(fp)) {
                        consecutiveStagnantScrolls = 0
                        lastScrolledGridHashes = emptyList()
                        currentQuestFingerprint = fp
                        performTap(dispatcher, pt, settings, now, "點擊未黑名單關卡 (${rowId.labelZh})")
                        transitionTo(FarmState.SELECT_DIFFICULTY, "進入難易度選擇")
                        return
                    }
                }
            }
        }

        // All visible quests are blacklisted (or none valid) -> scroll down gently and rescan.
        val sameAsLastScroll = (scannedHashes.isNotEmpty() && scannedHashes == lastScrolledGridHashes) ||
            (scannedHashes.isEmpty() && lastScrolledGridHashes.isEmpty() && lastLibrarySwipeAtMs > 0L && frameDiff < STAGNANT_FRAME_DIFF)
        consecutiveStagnantScrolls = if (sameAsLastScroll) consecutiveStagnantScrolls + 1 else 0
        lastScrolledGridHashes = scannedHashes
        if (consecutiveStagnantScrolls >= MAX_UNCHANGED_SCROLLS) {
            stopWithAlert("無更多可刷關卡", "連續捲動 $MAX_UNCHANGED_SCROLLS 次無變化，剩餘關卡皆在略過名單中")
            return
        }
        logRepository.append(currentState, "目前可見關卡皆在黑名單內，向下捲動列表 ($consecutiveStagnantScrolls/$MAX_UNCHANGED_SCROLLS)")
        dispatcher.swipe(
            start = NormalizedPoint(0.50f, 0.72f),
            end = NormalizedPoint(0.50f, 0.50f),
            durationMs = 380L
        )
        lastActionAtMs = now
        lastLibrarySwipeAtMs = now
    }

    private suspend fun handleSelectDifficulty(
        frame: RgbImage,
        preparedFrame: RgbImage?,
        templates: Map<TemplateId, VisionTemplate>,
        matches: Map<TemplateId, MatchResult>,
        settings: AppSettings,
        dispatcher: GestureDispatcher,
        now: Long
    ) {
        if (matches[TemplateId.SOLO_PLAY_BTN]?.matched == true) {
            drawerTimeoutQuestFingerprint = null
            consecutiveDrawerTimeouts = 0
            transitionTo(FarmState.SELECT_MODE, "進入遊玩方式選擇")
            return
        }
        if (matches[TemplateId.LOW_STAMINA_POPUP]?.matched == true) {
            transitionTo(FarmState.PRE_ENTRY_GUARDRAILS, "偵測到體力不足")
            return
        }
        if (matches[TemplateId.HELPER_SCREEN_HEADER]?.matched == true) {
            drawerTimeoutQuestFingerprint = null
            consecutiveDrawerTimeouts = 0
            helperSelectAttempt = 0
            transitionTo(FarmState.SELECT_HELPER, "進入選擇幫手")
            return
        }

        val clearedStampMatched = matches[TemplateId.CLEARED_STAMP]?.matched == true
        val pickLowest = settings.difficultyRoutingMode == DifficultyRoutingMode.LOWEST_FIRST || clearedStampMatched
        if (clearedStampMatched && settings.difficultyRoutingMode == DifficultyRoutingMode.HIGHEST_FIRST) {
            logRepository.append(currentState, "偵測到「過關！」印記 → 改選最低難度省體與書庫點數")
        }

        // Universal difficulty row matching via cyan 詳情 button (works for 究極/極/上級/中級)
        val detailTpl = templates[TemplateId.DIFFICULTY_DETAIL_BTN]
        if (detailTpl != null) {
            val engineForRows = (frameMatcher as? DefaultFrameMatcher)?.visionEngine ?: quickVisionEngine
            val prepared = preparedFrame ?: engineForRows.prepareFrame(frame)
            val rows = engineForRows.findAllVerticalMatches(
                preparedFrame = prepared,
                template = detailTpl,
                threshold = settings.matchThreshold
            )
            if (rows.isNotEmpty()) {
                drawerTimeoutQuestFingerprint = null
                consecutiveDrawerTimeouts = 0
                val chosen = if (pickLowest) rows.last() else rows.first()
                val tapPt = NormalizedPoint(DIFFICULTY_BAR_SAFE_TAP_X, chosen.centerNormY).clamped()
                val tag = if (pickLowest) "最低難度列" else "最高難度列"
                performTap(dispatcher, tapPt, settings, now, "點擊$tag（共偵測 ${rows.size} 列，y=${"%.2f".format(chosen.centerNormY)}）")
                transitionTo(FarmState.SELECT_MODE, "等待單人遊玩按鈕")
                return
            }
            // Wait for the difficulty drawer animation to finish instead of blind-tapping too early!
            if (now - stateEnteredAtMs < DIFFICULTY_DRAWER_WAIT_MS) {
                return
            }
            // Drawer still didn't open after timeout -> blacklist after MAX_DRAWER_TIMEOUTS_PER_QUEST consecutive timeouts on same quest
            if (matches[TemplateId.LIBRARY_HEADER]?.matched == true) {
                val prevFp = drawerTimeoutQuestFingerprint
                val curFp = currentQuestFingerprint
                val sameQuest = prevFp != null && curFp != null && isSameQuestFingerprint(prevFp, curFp)
                if (sameQuest) {
                    consecutiveDrawerTimeouts++
                } else {
                    drawerTimeoutQuestFingerprint = curFp
                    consecutiveDrawerTimeouts = 1
                }
                if (consecutiveDrawerTimeouts >= MAX_DRAWER_TIMEOUTS_PER_QUEST) {
                    blacklistCurrentQuest("難易度抽屜無法開啟")
                    drawerTimeoutQuestFingerprint = null
                    consecutiveDrawerTimeouts = 0
                    transitionTo(FarmState.LIBRARY_LIST, "難易度抽屜連續逾時，已將關卡加入黑名單並切換下一關")
                } else {
                    transitionTo(FarmState.LIBRARY_LIST, "等待難易度抽屜逾時 ($consecutiveDrawerTimeouts/$MAX_DRAWER_TIMEOUTS_PER_QUEST)，返回書庫列表重試點擊關卡")
                }
                return
            }
        }

        // Fallback to calibrated tap slots when DIFFICULTY_DETAIL_BTN template is absent
        drawerTimeoutQuestFingerprint = null
        consecutiveDrawerTimeouts = 0
        val targetSlot = if (pickLowest) TapPointId.DIFFICULTY_BOTTOM_SLOT else TapPointId.DIFFICULTY_TOP_SLOT
        performTap(dispatcher, tapPoint(targetSlot), settings, now, "選擇難易度 (${targetSlot.labelZh})")
        transitionTo(FarmState.SELECT_MODE, "等待單人遊玩按鈕")
    }

    private suspend fun handleSelectMode(
        matches: Map<TemplateId, MatchResult>,
        settings: AppSettings,
        dispatcher: GestureDispatcher,
        now: Long
    ) {
        if (matches[TemplateId.LOW_STAMINA_POPUP]?.matched == true) {
            transitionTo(FarmState.PRE_ENTRY_GUARDRAILS, "偵測到體力不足")
            return
        }
        if (matches[TemplateId.HELPER_SCREEN_HEADER]?.matched == true) {
            helperSelectAttempt = 0
            transitionTo(FarmState.SELECT_HELPER, "進入選擇幫手")
            return
        }
        if (matches[TemplateId.START_QUEST_BTN]?.matched == true) {
            transitionTo(FarmState.CONFIRM_DECK, "進入確認隊伍")
            return
        }

        val solo = matches[TemplateId.SOLO_PLAY_BTN]
        if (solo != null && solo.matched) {
            performTap(dispatcher, NormalizedPoint(solo.centerNormX, solo.centerNormY), settings, now, "點擊單人遊玩")
            transitionTo(FarmState.PRE_ENTRY_GUARDRAILS, "執行出擊前安全護欄檢查")
            return
        }

        // Self-healing: if SOLO_PLAY_BTN doesn't appear within 3.5s, recover to the actual visible menu screen
        if (now - stateEnteredAtMs >= MENU_SELF_HEAL_MS) {
            if (matches[TemplateId.DIFFICULTY_DETAIL_BTN]?.matched == true) {
                transitionTo(FarmState.SELECT_DIFFICULTY, "單人遊玩按鈕未出現，返回難易度抽屜重試")
            } else if (matches[TemplateId.LIBRARY_HEADER]?.matched == true) {
                transitionTo(FarmState.LIBRARY_LIST, "單人遊玩按鈕未出現，返回書庫列表重試")
            }
        }
    }

    private suspend fun handlePreEntryGuardrails(
        matches: Map<TemplateId, MatchResult>,
        settings: AppSettings,
        dispatcher: GestureDispatcher,
        now: Long
    ) {
        if (awaitingStaminaConfirm) {
            val confirmYes = matches[TemplateId.CONFIRM_YES_BTN]
            if (confirmYes != null && confirmYes.matched) {
                performTap(dispatcher, NormalizedPoint(confirmYes.centerNormX, confirmYes.centerNormY), settings, now, "確認使用體力罐回復")
                awaitingStaminaConfirm = false
                awaitingStaminaOk = true
                stateEnteredAtMs = now
                return
            }
        }
        // After using Stamina Min, Monster Strike displays a "體力已回復！" popup with an OK button
        if (awaitingStaminaOk || awaitingStaminaConfirm) {
            val okBtn = matches[TemplateId.MODAL_OK_BTN]?.takeIf { it.matched }
                ?: matches[TemplateId.RESULT_OK_BTN]?.takeIf { it.matched }
            if (okBtn != null) {
                performTap(dispatcher, NormalizedPoint(okBtn.centerNormX, okBtn.centerNormY), settings, now, "體力已回復，點擊 OK 繼續")
                awaitingStaminaOk = false
                awaitingStaminaConfirm = false
                stateEnteredAtMs = now
                return
            }
        }

        val lowStamina = matches[TemplateId.LOW_STAMINA_POPUP]
        if (lowStamina != null && lowStamina.matched) {
            if (settings.staminaMode == StaminaMode.USE_STAMINA_MIN) {
                val staminaMinBtn = matches[TemplateId.USE_STAMINA_MIN_BTN]
                // HARD GUARDRAIL: Only tap 體力罐 with high confidence >= 0.88. NEVER tap 寶珠!
                if (staminaMinBtn != null && staminaMinBtn.matched && staminaMinBtn.score >= STAMINA_MIN_HIGH_CONFIDENCE) {
                    performTap(
                        dispatcher,
                        NormalizedPoint(staminaMinBtn.centerNormX, staminaMinBtn.centerNormY),
                        settings,
                        now,
                        "使用體力罐回復 (score=${"%.2f".format(staminaMinBtn.score)})"
                    )
                    awaitingStaminaConfirm = true
                    return
                } else {
                    stopWithAlert("體力不足已停止", "體力不足且未高信心偵測到體力罐，已安全停止（嚴格禁止消耗寶珠）")
                    return
                }
            } else {
                stopWithAlert("體力不足已停止", "體力不足已自動停止")
                return
            }
        }

        if (matches[TemplateId.HELPER_SCREEN_HEADER]?.matched == true) {
            awaitingStaminaConfirm = false
            awaitingStaminaOk = false
            helperSelectAttempt = 0
            transitionTo(FarmState.SELECT_HELPER, "通過出擊前檢查，進入選擇幫手")
            return
        }
        if (matches[TemplateId.START_QUEST_BTN]?.matched == true) {
            awaitingStaminaConfirm = false
            awaitingStaminaOk = false
            transitionTo(FarmState.CONFIRM_DECK, "進入確認隊伍")
            return
        }
        if (matches[TemplateId.SOLO_PLAY_BTN]?.matched == true && now - stateEnteredAtMs > 2000L) {
            transitionTo(FarmState.SELECT_MODE, "重試單人遊玩")
        }
    }

    private suspend fun handleSelectHelper(
        matches: Map<TemplateId, MatchResult>,
        settings: AppSettings,
        dispatcher: GestureDispatcher,
        frameDiff: Float,
        now: Long
    ) {
        if (matches[TemplateId.LOW_STAMINA_POPUP]?.matched == true) {
            transitionTo(FarmState.PRE_ENTRY_GUARDRAILS, "偵測到體力不足")
            return
        }
        if (matches[TemplateId.START_QUEST_BTN]?.matched == true) {
            transitionTo(FarmState.CONFIRM_DECK, "進入確認隊伍")
            return
        }

        if (matches[TemplateId.HELPER_SCREEN_HEADER]?.matched == true) {
            // Tap immediately when the helper screen is already settled; keep HELPER_SETTLE_MS as fallback while animating.
            if (frameDiff >= LIBRARY_SETTLE_MAX_FRAME_DIFF && now - stateEnteredAtMs < HELPER_SETTLE_MS) {
                return
            }
            // In Monster Strike TW/HK, the self-helper card ("現在的好友幫手角色") sits at:
            //   - y = 0.41..0.53 (center 0.47) when the search bar is collapsed
            //   - y = 0.49..0.61 (center 0.55) when the search bar is expanded
            // y = 0.51 hits inside the card in BOTH layouts, far left of "變更角色" (x: 0.81..0.93).
            // If a bounce-back retry occurs from CONFIRM_DECK, cycle through 0.51 -> 0.47 -> 0.55 -> 0.70.
            val helperPt = tapPoint(TapPointId.HELPER_FIRST_SLOT)
            val baseSafeX = helperPt.x.coerceAtMost(0.72f)
            val baseSafeY = if (kotlin.math.abs(helperPt.y - 0.55f) < 0.015f) 0.51f else helperPt.y
            val targetY = when (helperSelectAttempt % 4) {
                0 -> baseSafeY
                1 -> 0.47f
                2 -> 0.55f
                else -> 0.70f
            }
            helperSelectAttempt++
            val safeHelperPt = NormalizedPoint(baseSafeX, targetY).clamped()
            performTap(dispatcher, safeHelperPt, settings, now, "選擇好友幫手角色 #${helperSelectAttempt} (${"%.2f".format(safeHelperPt.x)},${"%.2f".format(safeHelperPt.y)})")
            transitionTo(FarmState.CONFIRM_DECK, "已選取幫手，等待出擊按鈕")
            return
        }

        if (now - stateEnteredAtMs >= MENU_SELF_HEAL_MS && matches[TemplateId.SOLO_PLAY_BTN]?.matched == true) {
            transitionTo(FarmState.SELECT_MODE, "幫手畫面未出現，返回單人遊玩重試")
        }
    }

    private suspend fun handleConfirmDeck(
        matches: Map<TemplateId, MatchResult>,
        settings: AppSettings,
        dispatcher: GestureDispatcher,
        now: Long
    ) {
        if (matches[TemplateId.LOW_STAMINA_POPUP]?.matched == true) {
            transitionTo(FarmState.PRE_ENTRY_GUARDRAILS, "偵測到體力不足")
            return
        }
        if (matches[TemplateId.IN_BATTLE_ANCHOR]?.matched == true ||
            matches[TemplateId.BATTLE_LABEL_ANCHOR]?.matched == true ||
            matches[TemplateId.BATTLE_MENU_BTN]?.matched == true
        ) {
            enterCombat(now)
            return
        }

        if (matches[TemplateId.STAGE_TIP_POPUP]?.matched == true) {
            enterCombat(now)
            val okPt = matches[TemplateId.MODAL_OK_BTN]?.takeIf { it.matched }
                ?.let { NormalizedPoint(it.centerNormX, it.centerNormY) }
                ?: STAGE_TIP_OK_TAP_POINT
            performTap(dispatcher, okPt, settings, now, "偵測到「攻略關卡的關鍵」教學彈窗 → 點擊 OK（留在戰鬥中）")
            lastStageTipTapAtMs = now
            stateEnteredAtMs = now
            return
        }

        val startBtn = matches[TemplateId.START_QUEST_BTN]
        if (startBtn != null && startBtn.matched) {
            if (now - lastConfirmDeckTapAtMs >= CONFIRM_DECK_TAP_COOLDOWN_MS) {
                performTap(dispatcher, NormalizedPoint(startBtn.centerNormX, startBtn.centerNormY), settings, now, "點擊出擊")
                lastConfirmDeckTapAtMs = now
            }
            return
        }

        // Self-healing: if START_QUEST_BTN doesn't appear within 2.5s and HELPER_SCREEN_HEADER
        // is still visible (e.g. tap swallowed during list animation), bounce back to SELECT_HELPER!
        if (lastConfirmDeckTapAtMs == 0L &&
            now - stateEnteredAtMs >= CONFIRM_DECK_SELF_HEAL_MS &&
            matches[TemplateId.HELPER_SCREEN_HEADER]?.matched == true
        ) {
            transitionTo(FarmState.SELECT_HELPER, "出擊按鈕未出現且仍在幫手畫面，返回重選幫手")
        }
    }

    private fun enterCombat(now: Long) {
        currentRunEnteredCombat = true
        currentRunAborted = false
        awaitingGiveUpConfirm = false
        retireStage = 0
        retireStageEnteredAtMs = 0L
        lastConfirmDeckTapAtMs = 0L
        lastStageTipTapAtMs = 0L
        helperSelectAttempt = 0
        currentTurnCount = 0
        expectedSlot = 1
        consecutiveLowDiffShots = 0
        consecutiveMissingBattleAnchorFrames = 0
        playfieldSettlement.reset()
        questStartedAtMs = now
        lastCombatShotAtMs = 0L
        lastHighMotionAtMs = 0L
        postLaunchWaitUntilMs = 0L
        transitionTo(FarmState.IN_COMBAT, "進入戰鬥")
    }

    internal fun currentExpectedSlot(): Int = expectedSlot
    internal fun currentConsecutiveStillFrames(): Int = playfieldSettlement.consecutiveStillFrames

    private suspend fun handleInCombat(
        frame: RgbImage,
        templates: Map<TemplateId, VisionTemplate>,
        matches: Map<TemplateId, MatchResult>,
        settings: AppSettings,
        dispatcher: GestureDispatcher,
        frameDiff: Float,
        now: Long
    ) {
        // Priority 0: Miracle Can / Continue Can defeat popups -> ALWAYS decline by tapping right-hand「否」
        // BEFORE Priority 1 (CONFIRM_YES_BTN) so we can never accidentally spend a Miracle Can or Continue Can.
        if (matches[TemplateId.MIRACLE_CAN_POPUP]?.matched == true) {
            blacklistCurrentQuest("敗北（拒絕奇蹟罐）")
            currentRunAborted = true
            performTap(dispatcher, MIRACLE_CAN_NO_TAP_POINT, settings, now, "偵測到奇蹟罐視窗 → 嚴格點擊「否」")
            return
        }
        if (matches[TemplateId.CONTINUE_CAN_POPUP]?.matched == true) {
            blacklistCurrentQuest("敗北（拒絕接關罐）")
            currentRunAborted = true
            performTap(dispatcher, CONTINUE_CAN_NO_TAP_POINT, settings, now, "偵測到接關罐視窗 → 嚴格點擊「否」")
            return
        }

        // Priority 0b: Stage gimmick tutorial popup（「攻略關卡的關鍵」）-> tap MODAL_OK_BTN directly in-place & stay in IN_COMBAT
        if (matches[TemplateId.STAGE_TIP_POPUP]?.matched == true ||
            (currentTurnCount == 0 && matches[TemplateId.MODAL_OK_BTN]?.matched == true)
        ) {
            playfieldSettlement.reset()
            stateEnteredAtMs = now
            if (now - lastStageTipTapAtMs >= 600L) {
                val okPt = matches[TemplateId.MODAL_OK_BTN]?.takeIf { it.matched }
                    ?.let { NormalizedPoint(it.centerNormX, it.centerNormY) }
                    ?: STAGE_TIP_OK_TAP_POINT
                performTap(dispatcher, okPt, settings, now, "偵測到「攻略關卡的關鍵」教學彈窗 → 點擊 OK（留在戰鬥中）")
                lastStageTipTapAtMs = now
            }
            return
        }

        // Priority 1: Confirm Give Up / Auto-Retire confirmation dialog
        if (awaitingGiveUpConfirm || retireStage == 2) {
            val confirmYes = matches[TemplateId.CONFIRM_YES_BTN]
            if (confirmYes != null && confirmYes.matched) {
                performTap(dispatcher, NormalizedPoint(confirmYes.centerNormX, confirmYes.centerNormY), settings, now, "確認放棄 / 退出冒險")
                awaitingGiveUpConfirm = false
                retireStage = 0
                retireStageEnteredAtMs = 0L
                currentRunAborted = true
                transitionTo(FarmState.POST_QUEST_RESULTS, "已放棄，返回書庫列表")
                return
            }
        }

        // Priority 1b: Auto-Retire step 2 (tap RETIRE_QUEST_BTN inside battle menu)
        if (retireStage != 0) {
            if (retireStage == 1) {
                val retireBtn = matches[TemplateId.RETIRE_QUEST_BTN]
                if (retireBtn != null && retireBtn.matched) {
                    performTap(dispatcher, NormalizedPoint(retireBtn.centerNormX, retireBtn.centerNormY), settings, now, "點擊「退出冒險」")
                    retireStage = 2
                    retireStageEnteredAtMs = now
                    return
                }
            }
            if (now - retireStageEnteredAtMs >= RETIRE_FLOW_TIMEOUT_MS) {
                retireStage = 0
                retireStageEnteredAtMs = 0L
                pauseWithAlert("自動退關逾時", "退出冒險流程逾時，已安全暫停")
                return
            }
            return
        }

        // Priority 2: Defeat / Continue popup -> STRICTLY tap GIVE_UP_BTN (or CONFIRM_YES_BTN on「真的要放棄嗎？」), NEVER continue with Orbs
        val continuePopup = matches[TemplateId.CONTINUE_POPUP]
        val giveUpBtn = matches[TemplateId.GIVE_UP_BTN]
        if ((continuePopup != null && continuePopup.matched) || (giveUpBtn != null && giveUpBtn.matched)) {
            val targetBtn = giveUpBtn?.takeIf { it.matched }
                ?: if (continuePopup?.matched == true) matches[TemplateId.CONFIRM_YES_BTN]?.takeIf { it.matched } else null
            if (targetBtn != null) {
                blacklistCurrentQuest("敗北放棄")
                currentRunAborted = true
                if (targetBtn.templateId == TemplateId.GIVE_UP_BTN) {
                    performTap(dispatcher, NormalizedPoint(targetBtn.centerNormX, targetBtn.centerNormY), settings, now, "偵測到敗北視窗 → 嚴格點擊「放棄」")
                    awaitingGiveUpConfirm = true
                } else {
                    performTap(dispatcher, NormalizedPoint(targetBtn.centerNormX, targetBtn.centerNormY), settings, now, "偵測到敗北放棄確認（「真的要放棄嗎？」）→ 嚴格點擊「是」")
                    awaitingGiveUpConfirm = false
                }
            } else {
                logRepository.append(currentState, "偵測到敗北視窗，等待「放棄」按鈕（嚴禁接關）", "WARN")
            }
            return
        }

        // Priority 4: Clear banner or Result buttons -> immediate transition to POST_QUEST_RESULTS
        if (matches[TemplateId.CLEAR_BANNER]?.matched == true ||
            matches[TemplateId.RESULT_OK_BTN]?.matched == true ||
            matches[TemplateId.MODAL_OK_BTN]?.matched == true
        ) {
            lastRapidSkipAtMs = 0L
            postQuestNavStarted = false
            transitionTo(FarmState.POST_QUEST_RESULTS, "戰鬥結束，進入高速結算")
            return
        }

        if (matches[TemplateId.LIBRARY_HEADER]?.matched == true) {
            finishRunAndReturnToLibrary(now)
            return
        }

        // Priority 5: Anti-Time-Sink Bailout (Max Turns or Max Seconds)
        // Use clean retire flow (MENU -> RETIRE_QUEST_BTN -> CONFIRM_YES_BTN) when templates exist;
        // otherwise cleanly pause + alert.
        val elapsedSec = ((now - questStartedAtMs) / 1000L).toInt()
        if (currentTurnCount >= settings.maxTurnsPerQuest || elapsedSec >= settings.maxSecondsPerQuest) {
            val reason = if (currentTurnCount >= settings.maxTurnsPerQuest) {
                "超過回合上限 ($currentTurnCount/${settings.maxTurnsPerQuest})"
            } else {
                "超過時間上限 (${elapsedSec}s/${settings.maxSecondsPerQuest}s)"
            }
            blacklistCurrentQuest(reason)
            currentRunAborted = true
            val canAutoRetire = templates.containsKey(TemplateId.RETIRE_QUEST_BTN) &&
                templates.containsKey(TemplateId.CONFIRM_YES_BTN)
            val menuBtn = matches[TemplateId.BATTLE_MENU_BTN]
            if (canAutoRetire && menuBtn != null && menuBtn.matched) {
                performTap(dispatcher, NormalizedPoint(menuBtn.centerNormX, menuBtn.centerNormY), settings, now, "觸發自動退關 ($reason) → 點擊 MENU")
                retireStage = 1
                retireStageEnteredAtMs = now
            } else {
                pauseWithAlert("關卡超時已暫停", "關卡已 $reason，已自動加入黑名單並暫停")
            }
            return
        }

        // Priority 6: In-battle anchor + Playfield motion settlement + Post-shot launch verification
        val inBattle = matches[TemplateId.IN_BATTLE_ANCHOR]?.matched == true ||
            matches[TemplateId.BATTLE_LABEL_ANCHOR]?.matched == true ||
            matches[TemplateId.BATTLE_MENU_BTN]?.matched == true
        val interruptPresent = matches[TemplateId.MIRACLE_CAN_POPUP]?.matched == true ||
            matches[TemplateId.CONTINUE_CAN_POPUP]?.matched == true ||
            matches[TemplateId.STAGE_TIP_POPUP]?.matched == true ||
            matches[TemplateId.CONTINUE_POPUP]?.matched == true ||
            matches[TemplateId.CLEAR_BANNER]?.matched == true ||
            matches[TemplateId.RESULT_OK_BTN]?.matched == true

        if (!inBattle || interruptPresent) {
            playfieldSettlement.reset()
            lastBadgeSnapshot = emptyList()
            consecutiveStationaryBadgeFrames = 0
            // Instant IN_COMBAT -> POST_QUEST_RESULTS handoff:
            // Once at least 1 shot has been fired, if both battle anchors vanish for 2 consecutive
            // frames (~350-500ms) with no defeat/library screen, enter turbo result skipping immediately.
            val noBlockingScreen = matches[TemplateId.MIRACLE_CAN_POPUP]?.matched != true &&
                matches[TemplateId.CONTINUE_CAN_POPUP]?.matched != true &&
                matches[TemplateId.STAGE_TIP_POPUP]?.matched != true &&
                matches[TemplateId.CONTINUE_POPUP]?.matched != true &&
                matches[TemplateId.GIVE_UP_BTN]?.matched != true &&
                matches[TemplateId.LIBRARY_HEADER]?.matched != true
            if (!inBattle && currentTurnCount >= 1 && noBlockingScreen) {
                consecutiveMissingBattleAnchorFrames++
                if (consecutiveMissingBattleAnchorFrames >= MISSING_ANCHOR_HANDOFF_FRAMES) {
                    consecutiveMissingBattleAnchorFrames = 0
                    lastRapidSkipAtMs = 0L
                    postQuestButtonCooldownUntilMs = 0L
                    postQuestSafeTapCount = 0
                    postQuestNavStarted = false
                    transitionTo(FarmState.POST_QUEST_RESULTS, "戰鬥錨點連續消失 $MISSING_ANCHOR_HANDOFF_FRAMES 幀，進入極速結算")
                }
            } else {
                consecutiveMissingBattleAnchorFrames = 0
            }
            return
        }
        consecutiveMissingBattleAnchorFrames = 0

        // Brief post-launch settle wait (1.15s) before resuming stillness checks
        if (now < postLaunchWaitUntilMs) {
            playfieldSettlement.reset()
            lastBadgeSnapshot = emptyList()
            consecutiveStationaryBadgeFrames = 0
            return
        }

        // On Turn 1 right after entering combat, wait up to 12s until the red "1st/2nd/3rd/4th" badges appear
        // (prevents firing during the Battle 1 stage-title intro banner, which previously shifted
        // expectedSlot 1P -> 2P out of sync for the rest of the quest!).
        if (currentTurnCount == 0 &&
            stateEnteredAtMs > 0L &&
            (now - stateEnteredAtMs) < 12_000L &&
            !combatVision.hasPlayfieldAllyBadges(frame)
        ) {
            playfieldSettlement.reset()
            return
        }

        val prevFrame = playfieldSettlement.lastFrame()
        val motionDelta = playfieldSettlement.update(frame)
        val trimmedMotionDelta = playfieldSettlement.lastTrimmedMotionDelta
        // Only classify as a true high-motion friendship combo when BOTH mean >= 12 AND trimmed70 >= 7.5
        // (or extreme mean >= 18). Heavy diagonal Frozen blizzards (~12.6 mean, ~6.4 trimmed70) must NOT
        // falsely reset lastHighMotionAtMs or stall stationary-badge settlement!
        val isRealHighMotionCombo = prevFrame != null && (
            motionDelta >= EXTREME_COMBO_DELTA ||
                (motionDelta >= HIGH_MOTION_COMBO_DELTA && trimmedMotionDelta >= HIGH_MOTION_TRIMMED_DELTA)
            )
        if (isRealHighMotionCombo) {
            lastHighMotionAtMs = now
            consecutiveLowDiffShots = 0
            lastBadgeSnapshot = emptyList()
            consecutiveStationaryBadgeFrames = 0
        } else if (playfieldSettlement.consecutiveStillFrames < REQUIRED_STILL_FRAMES) {
            // Stationary-badge settlement fallback for full-screen breathing glows & heavy blizzards
            // (Volcano heat pulse, Forest sunbeams, Frozen snowstorms):
            // if >= 2 ally badges sit still (< 0.015 drift) for 3 consecutive ticks while trimmed70 < 9.0,
            // allow firing in ~540ms without stalling 4.5s on forceResumeCombat.
            val curBadges = combatVision.detectVisibleAllyCenters(frame)
            if (prevFrame != null &&
                trimmedMotionDelta < STATIONARY_BADGE_MAX_TRIMMED_DELTA &&
                curBadges.size >= 2 &&
                lastBadgeSnapshot.size >= 2
            ) {
                val stableMatches = curBadges.count { cur ->
                    lastBadgeSnapshot.any { prev ->
                        kotlin.math.hypot(
                            (cur.x - prev.x).toDouble(),
                            (cur.y - prev.y).toDouble()
                        ) < STATIONARY_BADGE_MAX_DRIFT
                    }
                }
                if (stableMatches >= 2 && stableMatches == curBadges.size) {
                    consecutiveStationaryBadgeFrames++
                } else {
                    consecutiveStationaryBadgeFrames = 0
                }
            } else {
                consecutiveStationaryBadgeFrames = 0
            }
            lastBadgeSnapshot = curBadges
        } else {
            lastBadgeSnapshot = emptyList()
            consecutiveStationaryBadgeFrames = 0
        }

        // Only Ready to Shoot when IN_BATTLE is true AND:
        //   - >= 2 consecutive still frames (global mean < 5.5 OR trimmed 70% mean < 4.2), OR
        //   - >= 3 consecutive ticks with stationary ally badges under weather/glow (trimmed70 < 9.0), OR
        //   - smart 4.5s auto-resume failsafe after real high-motion combo animations end.
        val idleAnchorMs = maxOf(lastCombatShotAtMs, lastHighMotionAtMs, stateEnteredAtMs)
        val badgesSettled = consecutiveStationaryBadgeFrames >= REQUIRED_STATIONARY_BADGE_FRAMES
        val forceResumeCombat = idleAnchorMs > 0L &&
            !isRealHighMotionCombo &&
            (now - idleAnchorMs) >= COMBAT_IDLE_FORCE_SHOT_MS
        if (playfieldSettlement.consecutiveStillFrames < REQUIRED_STILL_FRAMES && !badgesSettled && !forceResumeCombat) {
            return
        }
        if (forceResumeCombat && playfieldSettlement.consecutiveStillFrames < REQUIRED_STILL_FRAMES && !badgesSettled) {
            logRepository.append(
                currentState,
                "場地特效持續動畫超過 ${COMBAT_IDLE_FORCE_SHOT_MS / 1000}s（delta=${"%.1f".format(motionDelta)}, trim70=${"%.1f".format(trimmedMotionDelta)}），自動恢復彈射 [ANOMALY] state=${currentState.name} reason=force_resume_combat",
                "WARN"
            )
            lastCombatShotAtMs = now
        }

        val activeSlotIdx = combatVision.detectActivePortraitSlot(
            frame = frame,
            previousFrame = prevFrame,
            expectedSlotIndex = expectedSlot - 1
        )

        var shotFrame = frame
        var shotDecision = selectCombatShotDetailed(shotFrame, settings, expectedSlotIndex = activeSlotIdx)
        // If SMART_ALLY_AIM temporarily missed the active slot's badge (e.g. boss sprite or spark overlap),
        // wait up to 2 extra polls (200ms each) and re-sample before falling back.
        var resampleAttempt = 0
        while (shotDecision.aimResult == null &&
            consecutiveLowDiffShots < CYCLE_FALLBACK_LOW_DIFF_LIMIT &&
            resampleAttempt < AIM_RESAMPLE_MAX_ATTEMPTS
        ) {
            resampleAttempt++
            sleeper(AIM_RESAMPLE_DELAY_MS)
            val resampled = frameProvider() ?: break
            shotFrame = resampled
            shotDecision = selectCombatShotDetailed(shotFrame, settings, expectedSlotIndex = activeSlotIdx)
        }
        val drag = shotDecision.drag
        val preShotActivePos = shotDecision.aimResult?.activeUnit
        val preShotSlot = activeSlotIdx
        val dispatched = dispatcher.slingshotDrag(drag.start, drag.end, settings.dragDurationMs)
        if (saveShotSnapshots) {
            onSaveShotSnapshot(
                shotFrame,
                ShotDebugMetadata(
                    turnNumber = currentTurnCount + 1,
                    slotNumber = activeSlotIdx + 1,
                    mode = shotDecision.mode,
                    confidence = shotDecision.confidence,
                    aimResult = shotDecision.aimResult,
                    dragVector = drag
                )
            )
        }
        logRepository.append(
            currentState,
            "T${currentTurnCount + 1} [${activeSlotIdx + 1}P|${shotDecision.mode}|c=${"%.2f".format(shotDecision.confidence)}] 彈射 ${drag.launchAngleDeg.toInt()}° (${"%.2f".format(drag.start.x)},${"%.2f".format(drag.start.y)}) -> (${"%.2f".format(drag.end.x)},${"%.2f".format(drag.end.y)}) [SHOT] run=${completedRuns + 1} turn=${currentTurnCount + 1} slot=${activeSlotIdx + 1} mode=${shotDecision.mode} conf=${"%.2f".format(shotDecision.confidence)} angle=${"%.1f".format(drag.launchAngleDeg)} dispatched=$dispatched"
        )
        if (!dispatched) {
            logRepository.append(
                currentState,
                "彈射拖曳手勢派發失敗或被系統取消 (T${currentTurnCount + 1}) [ANOMALY] state=${currentState.name} reason=slingshot_dispatch_failed",
                "WARN"
            )
            consecutiveLowDiffShots++
            playfieldSettlement.reset()
            lastActionAtMs = now
            return
        }
        lastActionAtMs = now

        // Early-exit Post-Shot Launch Verification: up to 3 samples at 220ms (660ms max).
        // Anti-desync guardrail:
        //   - When preShotActivePos != null: if active unit's badge is still at the exact same spot
        //     (< 0.035), NEVER advance expectedSlot even if enemy/background effects spike >= 9.5f.
        //     Confirm launch only when the active badge disappears or moves >= 0.045 with spike >= 7.0f.
        //   - When preShotActivePos == null: require spike >= 11.0f.
        var maxSpike = 0f
        var prevSampled = shotFrame
        var launched = false
        for (i in 0 until POST_SHOT_VERIFY_MAX_SAMPLES) {
            sleeper(POST_SHOT_VERIFY_STEP_MS)
            val postFrame = frameProvider() ?: continue
            val dFromStart = combatVision.computePlayfieldMotionDelta(shotFrame, postFrame)
            val dFromPrev = combatVision.computePlayfieldMotionDelta(prevSampled, postFrame)
            if (dFromStart > maxSpike) maxSpike = dFromStart
            if (dFromPrev > maxSpike) maxSpike = dFromPrev
            prevSampled = postFrame
            if (preShotActivePos != null) {
                val postSlotPos = combatVision.locateSlotBallPosition(postFrame, preShotSlot)
                val movedDist = if (postSlotPos != null) {
                    kotlin.math.hypot(
                        (postSlotPos.x - preShotActivePos.x).toDouble(),
                        (postSlotPos.y - preShotActivePos.y).toDouble()
                    )
                } else {
                    Double.POSITIVE_INFINITY
                }
                if (movedDist < CombatVision.LAUNCH_BADGE_STILL_MAX_DIST) {
                    continue
                }
                if (movedDist >= CombatVision.LAUNCH_BADGE_MOVED_MIN_DIST &&
                    maxSpike >= CombatVision.LAUNCH_MOVED_SPIKE_THRESHOLD
                ) {
                    launched = true
                    break
                }
            } else if (maxSpike >= CombatVision.LAUNCH_NO_ACTIVE_SPIKE_THRESHOLD) {
                val anchorTemplates = templates.filterKeys {
                    it == TemplateId.IN_BATTLE_ANCHOR ||
                        it == TemplateId.BATTLE_LABEL_ANCHOR ||
                        it == TemplateId.BATTLE_MENU_BTN
                }
                val stillInBattle = if (frameMatcher is DefaultFrameMatcher && anchorTemplates.isEmpty()) {
                    true
                } else {
                    val anchorMatches = frameMatcher.matchAll(postFrame, anchorTemplates, settings.matchThreshold)
                    anchorMatches[TemplateId.IN_BATTLE_ANCHOR]?.matched == true ||
                        anchorMatches[TemplateId.BATTLE_LABEL_ANCHOR]?.matched == true ||
                        anchorMatches[TemplateId.BATTLE_MENU_BTN]?.matched == true
                }
                if (stillInBattle) {
                    launched = true
                    break
                }
            }
        }

        if (launched) {
            currentTurnCount++
            expectedSlot = (expectedSlot % 4) + 1
            consecutiveLowDiffShots = 0
            playfieldSettlement.reset()
            lastBadgeSnapshot = emptyList()
            consecutiveStationaryBadgeFrames = 0
            val afterNow = clockMs()
            lastCombatShotAtMs = afterNow
            postLaunchWaitUntilMs = afterNow + POST_LAUNCH_SETTLE_WAIT_MS
            logRepository.append(
                currentState,
                "發射確認 (spike=${"%.1f".format(maxSpike)}) [SHOT_RESULT] launched=true spike=${"%.1f".format(maxSpike)}"
            )
            publishTelemetry(afterNow)
        } else {
            consecutiveLowDiffShots++
            playfieldSettlement.reset()
            logRepository.append(
                currentState,
                "Shot did not trigger motion (mid-transition/enemy turn), retrying (delta=${"%.1f".format(maxSpike)}) [SHOT_RESULT] launched=false spike=${"%.1f".format(maxSpike)}",
                "WARN"
            )
        }
    }

    internal data class ShotDecision(
        val drag: SlingshotDragVector,
        val mode: String, // FIXED, SMART, FALLBACK
        val confidence: Float,
        val aimResult: AllyAimResult?
    )

    internal fun selectCombatShot(
        frame: RgbImage,
        settings: AppSettings,
        expectedSlotIndex: Int = expectedSlot - 1
    ): SlingshotDragVector = selectCombatShotDetailed(frame, settings, expectedSlotIndex).drag

    internal fun selectCombatShotDetailed(
        frame: RgbImage,
        settings: AppSettings,
        expectedSlotIndex: Int = expectedSlot - 1
    ): ShotDecision {
        // Safe center playfield start (far from bottom portraits and screen edges)
        val startX = 0.50f
        val startY = 0.52f
        val pullHeightFrac = CombatVision.DEFAULT_PULL_HEIGHT_FRACTION
        val nextTurn = currentTurnCount + 1

        // Emergency stuck-turn diagonal sweep fallback after consecutive failed/stalled shots
        if (consecutiveLowDiffShots >= CYCLE_FALLBACK_LOW_DIFF_LIMIT) {
            logRepository.append(currentState, "連續 $CYCLE_FALLBACK_LOW_DIFF_LIMIT 回合畫面無明顯變化，改用對角友情掃場角度脫困")
            consecutiveLowDiffShots = 0
            val angle = nextCycleAngle()
            val drag = combatVision.buildSafeSlingshotForLaunchAngle(
                launchAngleDeg = angle,
                startX = startX,
                startY = startY,
                pullDistance = pullHeightFrac,
                screenWidth = frame.width,
                screenHeight = frame.height
            )
            return ShotDecision(drag = drag, mode = "FALLBACK", confidence = 0f, aimResult = null)
        }

        val aim = combatVision.computeAllyAim(
            frame = frame,
            expectedSlotIndex = expectedSlotIndex,
            nudgeFromCardinal = consecutiveLowDiffShots >= 1
        )
        val validSmartAim = aim != null &&
            aim.confidence >= CombatVision.SMART_AIM_MIN_CONFIDENCE &&
            aim.activeUnit.y in 0.10f..0.76f &&
            aim.targetAlly.y in 0.10f..0.76f &&
            kotlin.math.hypot(
                (aim.targetAlly.x - aim.activeUnit.x).toDouble(),
                (aim.targetAlly.y - aim.activeUnit.y).toDouble()
            ) >= 0.08

        if (validSmartAim && aim != null) {
            val drag = combatVision.buildSafeSlingshotForUnitVector(
                ux = aim.launchUx,
                uy = aim.launchUy,
                screenWidth = frame.width,
                screenHeight = frame.height,
                startX = startX,
                startY = startY,
                pullHeightFraction = pullHeightFrac
            )
            return ShotDecision(drag = drag, mode = "SMART", confidence = aim.confidence, aimResult = aim)
        }

        val drag = if (nextTurn == 1) {
            val rad = TURN1_FALLBACK_SWEEP_ANGLE_DEG * kotlin.math.PI / 180.0
            combatVision.buildSafeSlingshotForUnitVector(
                ux = kotlin.math.cos(rad),
                uy = -kotlin.math.sin(rad),
                screenWidth = frame.width,
                screenHeight = frame.height,
                startX = startX,
                startY = startY,
                pullHeightFraction = pullHeightFrac
            )
        } else {
            // Never aim at the empty-air midpoint between scattered allies.
            // Prefer 4P (on 1P..3P's turn) or the single visible ally closest to arena center;
            // fall back to CYCLE_ANGLES_DEG only when < 2 allies are visible.
            val arenaCenter = NormalizedPoint(startX, startY)
            val visibleAllies = combatVision.detectVisibleAllyCenters(frame)
            val slot4Pos = if (expectedSlotIndex in 0..2) combatVision.locateSlotBallPosition(frame, 3) else null
            val fallbackTarget: NormalizedPoint? = when {
                slot4Pos != null && kotlin.math.hypot(
                    (slot4Pos.x - startX).toDouble(),
                    (slot4Pos.y - startY).toDouble()
                ) >= 0.05 -> slot4Pos
                visibleAllies.size >= 2 -> visibleAllies
                    .filter {
                        kotlin.math.hypot(
                            (it.x - startX).toDouble(),
                            (it.y - startY).toDouble()
                        ) >= 0.05
                    }
                    .minByOrNull {
                        kotlin.math.hypot(
                            (it.x - startX).toDouble() * frame.width,
                            (it.y - startY).toDouble() * frame.height
                        )
                    }
                else -> null
            }
            if (fallbackTarget != null) {
                val centerAim = combatVision.computeAimVector(
                    activeUnit = arenaCenter,
                    targetAlly = fallbackTarget,
                    screenWidth = frame.width,
                    screenHeight = frame.height,
                    applyWallBounceGuard = false
                )
                combatVision.buildSafeSlingshotForUnitVector(
                    ux = centerAim.launchUx,
                    uy = centerAim.launchUy,
                    screenWidth = frame.width,
                    screenHeight = frame.height,
                    startX = startX,
                    startY = startY,
                    pullHeightFraction = pullHeightFrac
                )
            } else {
                combatVision.buildSafeSlingshotForLaunchAngle(
                    launchAngleDeg = nextCycleAngle(),
                    startX = startX,
                    startY = startY,
                    pullDistance = pullHeightFrac,
                    screenWidth = frame.width,
                    screenHeight = frame.height
                )
            }
        }
        return ShotDecision(
            drag = drag,
            mode = "FALLBACK",
            confidence = aim?.confidence ?: 0f,
            aimResult = aim
        )
    }

    private fun nextCycleAngle(): Double {
        val angle = CYCLE_ANGLES_DEG[shotCycleIndex % CYCLE_ANGLES_DEG.size]
        shotCycleIndex++
        return angle
    }

    private suspend fun handlePostQuestResults(
        templates: Map<TemplateId, VisionTemplate>,
        matches: Map<TemplateId, MatchResult>,
        settings: AppSettings,
        dispatcher: GestureDispatcher,
        now: Long
    ) {
        // Priority 1: Returned to 追憶書庫 -> instant telemetry update & transition to LIBRARY_LIST
        if (matches[TemplateId.LIBRARY_HEADER]?.matched == true) {
            finishRunAndReturnToLibrary(now)
            return
        }

        // Priority 1a: Miracle Can / Continue Can / Stage Tip / Defeat guardrails (NEVER rapid-tap dead-zone or spend items/Orbs)
        if (matches[TemplateId.MIRACLE_CAN_POPUP]?.matched == true) {
            blacklistCurrentQuest("敗北（拒絕奇蹟罐）")
            currentRunAborted = true
            dispatcher.tap(MIRACLE_CAN_NO_TAP_POINT, nextPostQuestTapDurationMs())
            lastActionAtMs = now
            postQuestButtonCooldownUntilMs = now + 600L
            logRepository.append(currentState, "結算期間偵測到奇蹟罐視窗 → 嚴格點擊「否」")
            return
        }
        if (matches[TemplateId.CONTINUE_CAN_POPUP]?.matched == true) {
            blacklistCurrentQuest("敗北（拒絕接關罐）")
            currentRunAborted = true
            dispatcher.tap(CONTINUE_CAN_NO_TAP_POINT, nextPostQuestTapDurationMs())
            lastActionAtMs = now
            postQuestButtonCooldownUntilMs = now + 600L
            logRepository.append(currentState, "結算期間偵測到接關罐視窗 → 嚴格點擊「否」")
            return
        }
        if (matches[TemplateId.STAGE_TIP_POPUP]?.matched == true) {
            dispatcher.tap(STAGE_TIP_OK_TAP_POINT, nextPostQuestTapDurationMs())
            lastActionAtMs = now
            postQuestButtonCooldownUntilMs = now + 400L
            logRepository.append(currentState, "偵測到「攻略關卡的關鍵」教學彈窗 → 點擊 OK")
            return
        }
        if (awaitingGiveUpConfirm && matches[TemplateId.CONFIRM_YES_BTN]?.matched == true) {
            val yes = matches[TemplateId.CONFIRM_YES_BTN]!!
            dispatcher.tap(NormalizedPoint(yes.centerNormX, yes.centerNormY), nextPostQuestTapDurationMs())
            awaitingGiveUpConfirm = false
            currentRunAborted = true
            lastActionAtMs = now
            postQuestButtonCooldownUntilMs = now + nextPostQuestButtonCooldownMs()
            logRepository.append(currentState, "結算期間確認放棄冒險")
            return
        }
        val defeatContinuePopup = matches[TemplateId.CONTINUE_POPUP]
        val defeatGiveUpBtn = matches[TemplateId.GIVE_UP_BTN]
        if (defeatContinuePopup?.matched == true || defeatGiveUpBtn?.matched == true) {
            val targetBtn = defeatGiveUpBtn?.takeIf { it.matched }
                ?: if (defeatContinuePopup?.matched == true) matches[TemplateId.CONFIRM_YES_BTN]?.takeIf { it.matched } else null
            if (targetBtn != null) {
                blacklistCurrentQuest("敗北放棄")
                currentRunAborted = true
                dispatcher.tap(NormalizedPoint(targetBtn.centerNormX, targetBtn.centerNormY), nextPostQuestTapDurationMs())
                lastActionAtMs = now
                postQuestButtonCooldownUntilMs = now + nextPostQuestButtonCooldownMs()
                if (targetBtn.templateId == TemplateId.GIVE_UP_BTN) {
                    awaitingGiveUpConfirm = true
                    logRepository.append(currentState, "結算期間偵測到敗北視窗 → 嚴格點擊「放棄」")
                } else {
                    awaitingGiveUpConfirm = false
                    logRepository.append(currentState, "結算期間偵測到敗北放棄確認（「真的要放棄嗎？」）→ 嚴格點擊「是」")
                }
            } else {
                logRepository.append(currentState, "結算期間偵測到敗北視窗，等待「放棄」按鈕（嚴禁接關）", "WARN")
            }
            return
        }

        // Priority 1b: Boss Warning / stage cut-in recovery -> if HP bar or BATTLE label reappears, bounce right back to IN_COMBAT!
        if ((matches[TemplateId.IN_BATTLE_ANCHOR]?.matched == true ||
                matches[TemplateId.BATTLE_LABEL_ANCHOR]?.matched == true) &&
            matches[TemplateId.MIRACLE_CAN_POPUP]?.matched != true &&
            matches[TemplateId.CONTINUE_CAN_POPUP]?.matched != true &&
            matches[TemplateId.STAGE_TIP_POPUP]?.matched != true &&
            matches[TemplateId.CONTINUE_POPUP]?.matched != true &&
            matches[TemplateId.GIVE_UP_BTN]?.matched != true &&
            matches[TemplateId.RESULT_OK_BTN]?.matched != true &&
            matches[TemplateId.CLEAR_SUMMARY_OK_LEFT]?.matched != true &&
            matches[TemplateId.MODAL_OK_BTN]?.matched != true &&
            matches[TemplateId.CLEAR_BANNER]?.matched != true
        ) {
            playfieldSettlement.reset()
            consecutiveMissingBattleAnchorFrames = 0
            transitionTo(FarmState.IN_COMBAT, "偵測到戰鬥 HP 條恢復（Boss 過場結束），返回戰鬥")
            return
        }

        // Priority 2: Box Full guardrail
        if (matches[TemplateId.BOX_FULL_POPUP]?.matched == true) {
            if (settings.pauseOnBoxFull) {
                pauseWithAlert("怪物箱已滿", "怪物箱已滿，請先整理怪物箱（絕不使用寶珠擴充）")
            } else {
                stopWithAlert("怪物箱已滿", "怪物箱已滿，已自動停止")
            }
            return
        }

        // Brief post-button cooldown (220..280ms) after tapping OK / Cancel / Back
        if (now < postQuestButtonCooldownUntilMs) {
            return
        }

        // Priority 4b: EX Stage ("EXTRA CHANCE!") -> strictly tap 放棄 across 1, 2, or 3+ chained
        // double-confirmation popups ("放棄" → "確定要放棄嗎？" → "真的要放棄嗎？" [放棄 / 是]).
        // Uses a 650ms cooldown (prevents stale-frame double-taps hitting 取消 on the opposite side)
        // and keeps the confirm window alive across consecutive dialogs until the EX chain finishes.
        val inExConfirmWindow = now < extraChanceConfirmUntilMs
        val exFinalBtn = matches[TemplateId.EXTRA_CHANCE_FINAL_CONFIRM_BTN]?.takeIf { it.matched }
        val exGiveUpBtn = matches[TemplateId.EXTRA_CHANCE_GIVE_UP_BTN]?.takeIf { it.matched }
        val exConfirmYesBtn = if (inExConfirmWindow) matches[TemplateId.CONFIRM_YES_BTN]?.takeIf { it.matched } else null
        val exTapTarget = exFinalBtn ?: exGiveUpBtn ?: exConfirmYesBtn
        if (exTapTarget != null) {
            extraChanceConfirmCount++
            val label = when (exTapTarget.templateId) {
                TemplateId.EXTRA_CHANCE_FINAL_CONFIRM_BTN -> "EX 最終確認彈窗（第 $extraChanceConfirmCount 次）→ 點擊「真的要放棄」"
                TemplateId.CONFIRM_YES_BTN -> "EX 再次確認彈窗（第 $extraChanceConfirmCount 次）→ 點擊「是」確認放棄"
                else -> if (extraChanceConfirmCount == 1) {
                    "偵測到 EX 追加關卡（EXTRA CHANCE!）→ 自動點擊「放棄」"
                } else {
                    "EX 二次／再次確認彈窗（第 $extraChanceConfirmCount 次）→ 點擊「放棄」"
                }
            }
            dispatcher.tap(NormalizedPoint(exTapTarget.centerNormX, exTapTarget.centerNormY), nextPostQuestTapDurationMs())
            lastActionAtMs = now
            postQuestButtonCooldownUntilMs = now + EXTRA_CHANCE_TAP_COOLDOWN_MS
            extraChanceConfirmUntilMs = now + EXTRA_CHANCE_CONFIRM_WINDOW_MS
            extraChanceSafeTapHoldUntilMs = now + EXTRA_CHANCE_SAFE_TAP_HOLD_MS
            postQuestSafeTapCount = 0
            stateEnteredAtMs = now
            logRepository.append(currentState, label)
            return
        }

        // Priority 5b: Returned to Adventure Hub or Home Screen after reward summary -> re-enter 追憶書庫!
        // Use a dedicated 1.2s navigation cooldown and disable rapid safe-zone tapping so we NEVER
        // double-tap into 活動冒險 or scroll the Adventure Hub wheel during screen fade-in.
        matches[TemplateId.ADVENTURE_LIBRARY_BTN]?.takeIf { it.matched }?.let { btn ->
            clearExtraChanceState()
            postQuestNavStarted = true
            dispatcher.tap(NormalizedPoint(btn.centerNormX, btn.centerNormY), nextPostQuestTapDurationMs())
            lastActionAtMs = now
            postQuestButtonCooldownUntilMs = now + HOME_HUB_NAV_COOLDOWN_MS
            stateEnteredAtMs = now
            logRepository.append(currentState, "結算完成：點擊冒險選單「追憶書庫」")
            return
        }
        matches[TemplateId.HOME_ADVENTURE_BTN]?.takeIf { it.matched }?.let { btn ->
            clearExtraChanceState()
            postQuestNavStarted = true
            dispatcher.longPress(NormalizedPoint(btn.centerNormX, btn.centerNormY), HOME_SHORTCUT_HOLD_MS)
            lastActionAtMs = now
            postQuestButtonCooldownUntilMs = now + HOME_HUB_NAV_COOLDOWN_MS
            stateEnteredAtMs = now
            logRepository.append(currentState, "結算返回主選單：長按「冒險 (SHORT CUT)」1.5 秒直達追憶書庫")
            return
        }

        // Priority 6: Result OK (bottom drops bar, full or HUD-safe left half) OR Modal OK
        matches[TemplateId.RESULT_OK_BTN]?.takeIf { it.matched }?.let { btn ->
            performPostQuestButtonTap(dispatcher, NormalizedPoint(btn.centerNormX, btn.centerNormY), now, "點擊結算 OK")
            stateEnteredAtMs = now
            return
        }
        matches[TemplateId.CLEAR_SUMMARY_OK_LEFT]?.takeIf { it.matched }?.let { btn ->
            performPostQuestButtonTap(dispatcher, NormalizedPoint(btn.centerNormX, btn.centerNormY), now, "點擊結算 OK（避開懸浮列）")
            stateEnteredAtMs = now
            return
        }
        matches[TemplateId.MODAL_OK_BTN]?.takeIf { it.matched }?.let { btn ->
            performPostQuestButtonTap(dispatcher, NormalizedPoint(btn.centerNormX, btn.centerNormY), now, "點擊結算彈窗 OK")
            stateEnteredAtMs = now
            return
        }

        // Once we have reached the Home Screen / Adventure Hub navigation phase, OR right after
        // tapping an EX give-up button while waiting for a 2nd/3rd confirmation modal to fade in,
        // DO NOT rapid-tap the safe dead-zone (prevents outside taps from cancelling EX modals).
        if (postQuestNavStarted || now < extraChanceSafeTapHoldUntilMs) {
            return
        }

        // Immediate animation fast-forwarding: tap safe top dead-zone (x: 0.50+-0.04, y: 0.14+-0.02)
        // State-scoped matching already runs every 80ms for RESULT_OK_BTN / CLEAR_SUMMARY_OK_LEFT / MODAL_OK_BTN.
        val skipIntervalMs = settings.rewardSkipSpeed.intervalMs
        if (now - lastRapidSkipAtMs >= skipIntervalMs) {
            lastRapidSkipAtMs = now
            val safePt = nextSafeDeadZoneTapPoint()
            dispatcher.tap(safePt, nextPostQuestTapDurationMs())
            lastActionAtMs = now
            postQuestSafeTapCount++
        }
    }

    private suspend fun performPostQuestButtonTap(
        dispatcher: GestureDispatcher,
        point: NormalizedPoint,
        now: Long,
        reason: String
    ) {
        val tapMs = nextPostQuestTapDurationMs()
        logRepository.append(currentState, reason)
        dispatcher.tap(point.clamped(), tapMs)
        lastActionAtMs = now
        postQuestButtonCooldownUntilMs = now + nextPostQuestButtonCooldownMs()
        postQuestSafeTapCount = 0
    }

    private fun nextPostQuestTapDurationMs(): Long =
        random.nextLong(POST_QUEST_TAP_MIN_MS, POST_QUEST_TAP_MAX_MS + 1L)

    private fun nextPostQuestButtonCooldownMs(): Long =
        random.nextLong(POST_QUEST_BTN_COOLDOWN_MIN_MS, POST_QUEST_BTN_COOLDOWN_MAX_MS + 1L)

    internal fun nextSafeDeadZoneTapPoint(): NormalizedPoint {
        val x = (0.50 + random.nextDouble(-0.04, 0.04)).toFloat().coerceIn(0.46f, 0.54f)
        val y = (0.14 + random.nextDouble(-0.02, 0.02)).toFloat().coerceIn(0.12f, 0.16f)
        return NormalizedPoint(x, y)
    }

    private suspend fun handleWatchdogs(
        matches: Map<TemplateId, MatchResult>,
        settings: AppSettings,
        dispatcher: GestureDispatcher,
        now: Long,
        topMatches: List<MatchResult>
    ): Boolean {
        if (currentState == FarmState.IN_COMBAT ||
            currentState == FarmState.IDLE ||
            currentState == FarmState.PAUSED ||
            currentState == FarmState.STOPPED
        ) {
            return false
        }

        val stuckMs = now - stateEnteredAtMs
        if (stuckMs > NON_COMBAT_PAUSE_MS) {
            val topStr = topMatches.joinToString { "${it.templateId.name}:${"%.2f".format(it.score)}" }
            logRepository.append(currentState, "看門狗逾時 (>50s) top5=[$topStr] [ANOMALY] state=${currentState.name} reason=watchdog_timeout", "ERROR")
            pauseWithAlert("狀態卡住已暫停", "在「${currentState.labelZh}」停留超過 50 秒，已自動暫停")
            return true
        }

        if (stuckMs > NON_COMBAT_RECOVER_MS && !watchdogDismissAttempted) {
            watchdogDismissAttempted = true
            val topStr = topMatches.joinToString { "${it.templateId.name}:${"%.2f".format(it.score)}" }
            logRepository.append(currentState, "看門狗觸發 (>30s) top5=[$topStr] [ANOMALY] state=${currentState.name} reason=watchdog_recover", "WARN")
            val dismiss = matches[TemplateId.RESULT_OK_BTN]?.takeIf { it.matched }
            if (dismiss != null) {
                performTap(dispatcher, NormalizedPoint(dismiss.centerNormX, dismiss.centerNormY), settings, now, "看門狗安全關閉視窗")
            } else {
                performTap(dispatcher, SAFE_TOP_NEUTRAL_SKIP, settings, now, "看門狗點擊安全上方空白區嘗試恢復")
            }
            return true
        }
        return false
    }

    private fun finishRunAndReturnToLibrary(now: Long) {
        val settings = settingsProvider().sanitized()
        if (currentRunEnteredCombat && !currentRunAborted) {
            completedRuns++
            estimatedOrbs += settings.orbsPerClear
            val clearDurMs = if (questStartedAtMs > 0L) (now - questStartedAtMs).coerceAtLeast(1000L) else 0L
            if (clearDurMs > 0L) {
                totalClearDurationMs += clearDurMs
            }
            val clearSec = clearDurMs / 1000.0
            logRepository.append(
                FarmState.POST_QUEST_RESULTS,
                "通關成功！累計 $completedRuns 場，預估寶珠 +${settings.orbsPerClear}（總計 $estimatedOrbs 顆） [RUN_DONE] runs=$completedRuns clearSec=${"%.1f".format(clearSec)} turns=$currentTurnCount"
            )
        }
        currentRunEnteredCombat = false
        currentRunAborted = false
        awaitingGiveUpConfirm = false
        retireStage = 0
        retireStageEnteredAtMs = 0L
        awaitingStaminaConfirm = false
        clearExtraChanceState()
        currentTurnCount = 0

        publishTelemetry(now)

        if (settings.maxRuns > 0 && completedRuns >= settings.maxRuns) {
            stopWithAlert("農珠目標達成", "已完成 $completedRuns/${settings.maxRuns} 場（預估獲得 $estimatedOrbs 顆寶珠）")
        } else {
            val progressText = if (settings.maxRuns > 0) "$completedRuns/${settings.maxRuns}" else "累計 $completedRuns 場"
            transitionTo(FarmState.LIBRARY_LIST, "返回追憶書庫列表 ($progressText)")
        }
    }

    private fun blacklistCurrentQuest(reason: String) {
        val fp = currentQuestFingerprint
        if (fp != null && !isFingerprintBlacklisted(fp)) {
            blacklistedQuests.add(fp)
        }
        skippedQuests++
        logRepository.append(currentState, "已將目前關卡加入本次黑名單（原因：$reason，已略過 $skippedQuests 關）", "WARN")
        publishTelemetry(clockMs())
    }

    private fun questRowBannerRect(rowTap: NormalizedPoint): NormalizedRect = NormalizedRect(
        left = 0.08f,
        top = (rowTap.y - 0.06f).coerceIn(0.05f, 0.90f),
        right = 0.92f,
        bottom = (rowTap.y + 0.06f).coerceIn(0.10f, 0.95f)
    )

    private suspend fun performTap(
        dispatcher: GestureDispatcher,
        point: NormalizedPoint,
        settings: AppSettings,
        now: Long,
        description: String
    ) {
        logRepository.append(
            currentState,
            "$description (${"%.2f".format(point.x)}, ${"%.2f".format(point.y)})"
        )
        dispatcher.tap(point, settings.tapDurationMs)
        lastActionAtMs = now
    }

    private fun clearExtraChanceState() {
        extraChanceConfirmUntilMs = 0L
        extraChanceSafeTapHoldUntilMs = 0L
        extraChanceConfirmCount = 0
    }

    private fun tapPoint(id: TapPointId): NormalizedPoint =
        tapPointsProvider()[id] ?: id.defaultPoint

    private fun transitionTo(next: FarmState, reason: String) {
        val prev = currentState
        currentState = next
        stateEnteredAtMs = clockMs()
        watchdogDismissAttempted = false
        if (next == FarmState.CONFIRM_DECK) {
            lastConfirmDeckTapAtMs = 0L
        }
        logRepository.append(next, "${prev.shortCode} -> ${next.shortCode}：$reason [STATE] from=${prev.name} to=${next.name}")
        _snapshot.value = _snapshot.value.copy(
            state = next,
            lastReason = reason
        )
    }

    private fun resetTransientFlags() {
        currentRunEnteredCombat = false
        currentRunAborted = false
        awaitingStaminaConfirm = false
        awaitingStaminaOk = false
        goldenBellStage = 0
        goldenBellStageEnteredAtMs = 0L
        lastGoldenBellAttemptAtMs = 0L
        lastBadgeSnapshot = emptyList()
        consecutiveStationaryBadgeFrames = 0
        awaitingGiveUpConfirm = false
        retireStage = 0
        retireStageEnteredAtMs = 0L
        drawerTimeoutQuestFingerprint = null
        consecutiveDrawerTimeouts = 0
        lastLibrarySwipeAtMs = 0L
        lastScrolledGridHashes = emptyList()
        lastConfirmDeckTapAtMs = 0L
        lastStageTipTapAtMs = 0L
        clearExtraChanceState()
        helperSelectAttempt = 0
        currentTurnCount = 0
        expectedSlot = 1
        consecutiveLowDiffShots = 0
        consecutiveMissingBattleAnchorFrames = 0
        playfieldSettlement.reset()
        consecutiveStagnantScrolls = 0
        consecutiveTickErrors = 0
        firstNullFrameAtMs = 0L
        lastNullFrameLogAtMs = 0L
        watchdogDismissAttempted = false
        lastActionAtMs = 0L
        lastCombatShotAtMs = 0L
        postLaunchWaitUntilMs = 0L
        lastRapidSkipAtMs = 0L
        postQuestButtonCooldownUntilMs = 0L
        postQuestSafeTapCount = 0
        postQuestNavStarted = false
    }

    private fun publishSnapshot(isRunning: Boolean, isPaused: Boolean, reason: String) {
        val now = clockMs()
        _snapshot.value = _snapshot.value.copy(
            state = currentState,
            isRunning = isRunning,
            isPaused = isPaused,
            lastReason = reason
        )
        publishTelemetry(now)
    }

    private fun publishTelemetry(
        now: Long,
        topMatches: List<MatchResult> = _snapshot.value.topMatches,
        frameDiff: Float = _snapshot.value.lastFrameDiff
    ) {
        val settings = settingsProvider().sanitized()
        val elapsedHours = if (sessionStartedAtMs > 0L) {
            ((now - sessionStartedAtMs).coerceAtLeast(1000L)) / 3_600_000.0
        } else {
            0.0
        }
        val runsPerHour = if (elapsedHours > 0.0 && completedRuns > 0) {
            (completedRuns / elapsedHours).toFloat()
        } else {
            0f
        }
        val orbsPerHour = if (elapsedHours > 0.0 && estimatedOrbs > 0) {
            (estimatedOrbs / elapsedHours).toFloat()
        } else {
            0f
        }
        val avgClearSec = if (completedRuns > 0) {
            (totalClearDurationMs / completedRuns) / 1000f
        } else {
            0f
        }

        _snapshot.value = _snapshot.value.copy(
            state = currentState,
            completedRuns = completedRuns,
            skippedQuests = skippedQuests,
            estimatedOrbs = estimatedOrbs,
            maxRuns = settings.maxRuns,
            currentTurnCount = currentTurnCount,
            avgClearSeconds = avgClearSec,
            runsPerHour = runsPerHour,
            orbsPerHour = orbsPerHour,
            blacklistedCount = blacklistedQuests.size,
            topMatches = topMatches,
            lastFrameDiff = frameDiff,
            lastFrameTimeMs = now
        )
    }

    companion object {
        const val MENU_POLL_MS = 80L
        const val COMBAT_POLL_MS = 180L
        const val POST_QUEST_POLL_MS = 80L
        const val MAX_CONSECUTIVE_TICK_ERRORS = 5
        const val NULL_FRAME_STALL_TIMEOUT_MS = 5_000L
        const val NULL_FRAME_HEARTBEAT_LOG_MS = 2_000L
        const val POST_QUEST_TAP_MIN_MS = 60L
        const val POST_QUEST_TAP_MAX_MS = 75L
        const val POST_QUEST_BTN_COOLDOWN_MIN_MS = 110L
        const val POST_QUEST_BTN_COOLDOWN_MAX_MS = 150L
        const val HOME_SHORTCUT_HOLD_MS = 1000L
        const val HOME_HUB_NAV_COOLDOWN_MS = 600L
        const val HIGH_MOTION_COMBO_DELTA = 12.0f
        const val HIGH_MOTION_TRIMMED_DELTA = 7.5f
        const val EXTREME_COMBO_DELTA = 18.0f
        const val STATIONARY_BADGE_MAX_TRIMMED_DELTA = 9.0f
        const val MISSING_ANCHOR_HANDOFF_FRAMES = 2
        const val MIN_LAUNCH_SETTLE_MS = 700L
        const val POST_LAUNCH_SETTLE_WAIT_MS = 700L
        const val CONFIRM_DECK_TAP_COOLDOWN_MS = 900L
        const val MAX_DRAWER_TIMEOUTS_PER_QUEST = 3
        const val RETIRE_FLOW_TIMEOUT_MS = 10_000L
        const val AIM_RESAMPLE_MAX_ATTEMPTS = 2
        const val AIM_RESAMPLE_DELAY_MS = 200L
        const val REQUIRED_STATIONARY_BADGE_FRAMES = 3
        const val STATIONARY_BADGE_MAX_DRIFT = 0.015
        const val GOLDEN_BELL_FLOW_TIMEOUT_MS = 18_000L
        const val GOLDEN_BELL_RETRY_COOLDOWN_MS = 60_000L
        const val EXTRA_CHANCE_TAP_COOLDOWN_MS = 650L
        const val EXTRA_CHANCE_SAFE_TAP_HOLD_MS = 1_800L
        const val EXTRA_CHANCE_CONFIRM_WINDOW_MS = 12_000L
        const val POST_SHOT_VERIFY_STEP_MS = 220L // up to 3 samples (660ms max) with early-exit on motion spike
        const val POST_SHOT_VERIFY_MAX_SAMPLES = 3
        const val CYCLE_FALLBACK_LOW_DIFF_LIMIT = 3
        const val REQUIRED_STILL_FRAMES = 2
        const val RAPID_SKIP_INTERVAL_MS = 90L
        const val COMBAT_IDLE_FORCE_SHOT_MS = 4_500L

        const val STAMINA_MIN_HIGH_CONFIDENCE = 0.88f
        const val LIBRARY_SETTLE_MAX_FRAME_DIFF = 0.012f
        const val LIBRARY_SWIPE_SETTLE_MS = 400L
        const val GRID_TILE_MIN_LUMA_STD = 30.0f
        const val GRID_TILE_MIN_MEAN_CHROMA = 12.0f
        const val BLACKLIST_MAX_RGB_DISTANCE = 32.0f
        const val STAGNANT_FRAME_DIFF = 0.008f
        const val MAX_UNCHANGED_SCROLLS = 6
        const val DHASH_MAX_HAMMING = 5
        const val NON_COMBAT_RECOVER_MS = 30_000L
        const val NON_COMBAT_PAUSE_MS = 50_000L
        const val DIFFICULTY_DRAWER_WAIT_MS = 2_800L
        const val MENU_SELF_HEAL_MS = 3_500L
        const val HELPER_SETTLE_MS = 220L
        const val CONFIRM_DECK_SELF_HEAL_MS = 2_500L

        private val GLOBAL_SAFETY_TEMPLATES: Set<TemplateId> = setOf(
            TemplateId.BOX_FULL_POPUP,
            TemplateId.CONFIRM_YES_BTN
        )

        private val GOLDEN_BELL_TEMPLATES: Set<TemplateId> = setOf(
            TemplateId.INSUFFICIENT_POINTS_POPUP,
            TemplateId.USE_GOLDEN_BELL_BTN,
            TemplateId.GOLDEN_BELL_ZERO_PT_OPTION
        )

        private val STATE_TEMPLATES: Map<FarmState, Set<TemplateId>> = mapOf(
            FarmState.IN_COMBAT to (GLOBAL_SAFETY_TEMPLATES + setOf(
                TemplateId.IN_BATTLE_ANCHOR,
                TemplateId.BATTLE_LABEL_ANCHOR,
                TemplateId.BATTLE_MENU_BTN,
                TemplateId.RETIRE_QUEST_BTN,
                TemplateId.MIRACLE_CAN_POPUP,
                TemplateId.CONTINUE_CAN_POPUP,
                TemplateId.STAGE_TIP_POPUP,
                TemplateId.CONTINUE_POPUP,
                TemplateId.GIVE_UP_BTN,
                TemplateId.CLEAR_BANNER,
                TemplateId.LIBRARY_HEADER
            )),
            FarmState.POST_QUEST_RESULTS to (GLOBAL_SAFETY_TEMPLATES + setOf(
                TemplateId.RESULT_OK_BTN,
                TemplateId.MODAL_OK_BTN,
                TemplateId.LIBRARY_HEADER,
                TemplateId.IN_BATTLE_ANCHOR,
                TemplateId.BATTLE_LABEL_ANCHOR,
                TemplateId.MIRACLE_CAN_POPUP,
                TemplateId.CONTINUE_CAN_POPUP,
                TemplateId.STAGE_TIP_POPUP,
                TemplateId.CONTINUE_POPUP,
                TemplateId.GIVE_UP_BTN,
                TemplateId.CLEAR_SUMMARY_OK_LEFT,
                TemplateId.EXTRA_CHANCE_GIVE_UP_BTN,
                TemplateId.EXTRA_CHANCE_FINAL_CONFIRM_BTN,
                TemplateId.HOME_ADVENTURE_BTN,
                TemplateId.ADVENTURE_LIBRARY_BTN,
                TemplateId.CLEAR_BANNER
            )),
            FarmState.LIBRARY_LIST to (GLOBAL_SAFETY_TEMPLATES + GOLDEN_BELL_TEMPLATES + setOf(
                TemplateId.RESULT_OK_BTN,
                TemplateId.MODAL_OK_BTN,
                TemplateId.LIBRARY_HEADER,
                TemplateId.DIFFICULTY_DETAIL_BTN,
                TemplateId.SOLO_PLAY_BTN,
                TemplateId.HELPER_SCREEN_HEADER,
                TemplateId.START_QUEST_BTN,
                TemplateId.IN_BATTLE_ANCHOR,
                TemplateId.BATTLE_LABEL_ANCHOR,
                TemplateId.CLEAR_BANNER,
                TemplateId.CLEAR_SUMMARY_OK_LEFT,
                TemplateId.EXTRA_CHANCE_GIVE_UP_BTN,
                TemplateId.EXTRA_CHANCE_FINAL_CONFIRM_BTN,
                TemplateId.HOME_ADVENTURE_BTN,
                TemplateId.ADVENTURE_LIBRARY_BTN
            )),
            FarmState.SELECT_DIFFICULTY to (GLOBAL_SAFETY_TEMPLATES + setOf(
                TemplateId.LIBRARY_HEADER,
                TemplateId.DIFFICULTY_DETAIL_BTN,
                TemplateId.CLEARED_STAMP,
                TemplateId.SOLO_PLAY_BTN,
                TemplateId.LOW_STAMINA_POPUP,
                TemplateId.HELPER_SCREEN_HEADER
            )),
            FarmState.SELECT_MODE to (GLOBAL_SAFETY_TEMPLATES + setOf(
                TemplateId.SOLO_PLAY_BTN,
                TemplateId.LOW_STAMINA_POPUP,
                TemplateId.HELPER_SCREEN_HEADER,
                TemplateId.START_QUEST_BTN,
                TemplateId.DIFFICULTY_DETAIL_BTN,
                TemplateId.LIBRARY_HEADER
            )),
            FarmState.PRE_ENTRY_GUARDRAILS to (GLOBAL_SAFETY_TEMPLATES + setOf(
                TemplateId.RESULT_OK_BTN,
                TemplateId.MODAL_OK_BTN,
                TemplateId.LOW_STAMINA_POPUP,
                TemplateId.USE_STAMINA_MIN_BTN,
                TemplateId.HELPER_SCREEN_HEADER,
                TemplateId.START_QUEST_BTN,
                TemplateId.SOLO_PLAY_BTN
            )),
            FarmState.SELECT_HELPER to (GLOBAL_SAFETY_TEMPLATES + setOf(
                TemplateId.HELPER_SCREEN_HEADER,
                TemplateId.LOW_STAMINA_POPUP,
                TemplateId.START_QUEST_BTN,
                TemplateId.SOLO_PLAY_BTN
            )),
            FarmState.CONFIRM_DECK to (GLOBAL_SAFETY_TEMPLATES + setOf(
                TemplateId.START_QUEST_BTN,
                TemplateId.LOW_STAMINA_POPUP,
                TemplateId.HELPER_SCREEN_HEADER,
                TemplateId.IN_BATTLE_ANCHOR,
                TemplateId.BATTLE_LABEL_ANCHOR,
                TemplateId.BATTLE_MENU_BTN,
                TemplateId.STAGE_TIP_POPUP,
                TemplateId.MODAL_OK_BTN
            ))
        )

        /**
         * Returns only the templates relevant to `state` (always including global safety/interrupt
         * guardrails), skipping heavy unrelated templates such as the 178x182 SOLO_PLAY_BTN during
         * IN_COMBAT and POST_QUEST_RESULTS for 3x-4x faster vision ticks.
         * Golden Bell templates are included only in LIBRARY_LIST or when `includeGoldenBell` is true.
         */
        fun relevantTemplatesForState(
            state: FarmState,
            all: Map<TemplateId, VisionTemplate>,
            includeOkButtons: Boolean = false,
            includeGoldenBell: Boolean = false
        ): Map<TemplateId, VisionTemplate> {
            val allowed = STATE_TEMPLATES[state] ?: return all
            if (all.isEmpty()) return all
            val filtered = LinkedHashMap<TemplateId, VisionTemplate>(allowed.size + 5)
            for ((id, tpl) in all) {
                if (id in allowed ||
                    (includeOkButtons && (id == TemplateId.RESULT_OK_BTN || id == TemplateId.MODAL_OK_BTN)) ||
                    (includeGoldenBell && id in GOLDEN_BELL_TEMPLATES)
                ) {
                    filtered[id] = tpl
                }
            }
            return filtered
        }

        const val DIFFICULTY_BAR_SAFE_TAP_X = 0.42f
        const val GRID_5COL_COUNT = 5
        const val GRID_5COL_ROWS = 2
        const val GRID_5COL_FIRST_X = 0.130f
        const val GRID_5COL_STRIDE_X = 0.1815f
        const val GRID_5COL_FIRST_Y = 0.540f
        const val GRID_5COL_STRIDE_Y = 0.1005f
        const val GRID_5COL_TILE_HALF_W = 0.068f
        const val GRID_5COL_TILE_HALF_H = 0.036f

        const val TURN1_FALLBACK_SWEEP_ANGLE_DEG = 7.5
        val CYCLE_ANGLES_DEG = listOf(35.0, 145.0, 50.0, 130.0, 28.0, 152.0)
        val SAFE_TOP_NEUTRAL_SKIP = NormalizedPoint(0.50f, 0.14f)
        val MIRACLE_CAN_NO_TAP_POINT = NormalizedPoint(0.688f, 0.641f)
        val CONTINUE_CAN_NO_TAP_POINT = NormalizedPoint(0.688f, 0.643f)
        val STAGE_TIP_OK_TAP_POINT = NormalizedPoint(0.499f, 0.677f)

        /**
         * Pure state classifier respecting priority: SELECT_DIFFICULTY is always evaluated
         * BEFORE LIBRARY_LIST because LIBRARY_HEADER remains visible while the drawer is open.
         */
        fun inferScreenState(matches: Map<TemplateId, MatchResult>): FarmState? = when {
            matches[TemplateId.MIRACLE_CAN_POPUP]?.matched == true ||
                matches[TemplateId.CONTINUE_CAN_POPUP]?.matched == true ||
                matches[TemplateId.STAGE_TIP_POPUP]?.matched == true ||
                matches[TemplateId.CONTINUE_POPUP]?.matched == true ||
                matches[TemplateId.GIVE_UP_BTN]?.matched == true -> FarmState.IN_COMBAT
            matches[TemplateId.CLEAR_BANNER]?.matched == true ||
                matches[TemplateId.RESULT_OK_BTN]?.matched == true ||
                matches[TemplateId.CLEAR_SUMMARY_OK_LEFT]?.matched == true ||
                matches[TemplateId.MODAL_OK_BTN]?.matched == true ||
                matches[TemplateId.EXTRA_CHANCE_GIVE_UP_BTN]?.matched == true ||
                matches[TemplateId.EXTRA_CHANCE_FINAL_CONFIRM_BTN]?.matched == true ||
                matches[TemplateId.HOME_ADVENTURE_BTN]?.matched == true ||
                matches[TemplateId.ADVENTURE_LIBRARY_BTN]?.matched == true -> FarmState.POST_QUEST_RESULTS
            matches[TemplateId.IN_BATTLE_ANCHOR]?.matched == true ||
                matches[TemplateId.BATTLE_LABEL_ANCHOR]?.matched == true ||
                matches[TemplateId.BATTLE_MENU_BTN]?.matched == true -> FarmState.IN_COMBAT
            matches[TemplateId.START_QUEST_BTN]?.matched == true -> FarmState.CONFIRM_DECK
            matches[TemplateId.HELPER_SCREEN_HEADER]?.matched == true -> FarmState.SELECT_HELPER
            matches[TemplateId.SOLO_PLAY_BTN]?.matched == true -> FarmState.SELECT_MODE
            matches[TemplateId.DIFFICULTY_DETAIL_BTN]?.matched == true -> FarmState.SELECT_DIFFICULTY
            matches[TemplateId.LIBRARY_HEADER]?.matched == true -> FarmState.LIBRARY_LIST
            else -> null
        }

        fun gridQuestTapPoint(colIndex: Int, rowIndex: Int = 0): NormalizedPoint {
            val col = colIndex.coerceIn(0, GRID_5COL_COUNT - 1)
            val row = rowIndex.coerceIn(0, GRID_5COL_ROWS - 1)
            return NormalizedPoint(
                x = (GRID_5COL_FIRST_X + col * GRID_5COL_STRIDE_X).coerceIn(0.05f, 0.95f),
                y = (GRID_5COL_FIRST_Y + row * GRID_5COL_STRIDE_Y).coerceIn(0.10f, 0.90f)
            )
        }

        fun gridQuestTileRect(colIndex: Int, rowIndex: Int = 0): NormalizedRect {
            val pt = gridQuestTapPoint(colIndex, rowIndex)
            return NormalizedRect(
                left = (pt.x - GRID_5COL_TILE_HALF_W).coerceIn(0f, 1f),
                top = (pt.y - GRID_5COL_TILE_HALF_H).coerceIn(0f, 1f),
                right = (pt.x + GRID_5COL_TILE_HALF_W).coerceIn(0f, 1f),
                bottom = (pt.y + GRID_5COL_TILE_HALF_H).coerceIn(0f, 1f)
            )
        }

        fun isValidQuestTile(stats: PerceptualHash.TileVisualStats): Boolean =
            stats.lumaStdDev >= GRID_TILE_MIN_LUMA_STD &&
                stats.meanChroma >= GRID_TILE_MIN_MEAN_CHROMA

        fun isValidQuestTile(frame: RgbImage, region: NormalizedRect): Boolean =
            isValidQuestTile(PerceptualHash.computeTileStats(frame, region))

        fun isSameQuestFingerprint(a: QuestFingerprint, b: QuestFingerprint): Boolean {
            if (!PerceptualHash.isSimilar(a.dHash, b.dHash, DHASH_MAX_HAMMING)) {
                return false
            }
            if (a.hasColor && b.hasColor) {
                val dr = a.meanR - b.meanR
                val dg = a.meanG - b.meanG
                val db = a.meanB - b.meanB
                val rgbDist = kotlin.math.sqrt((dr * dr + dg * dg + db * db) / 3f)
                return rgbDist <= BLACKLIST_MAX_RGB_DISTANCE
            }
            return true
        }
    }

    data class QuestFingerprint(
        val dHash: Long,
        val meanR: Float = -1f,
        val meanG: Float = -1f,
        val meanB: Float = -1f
    ) {
        val hasColor: Boolean get() = meanR >= 0f && meanG >= 0f && meanB >= 0f
    }
}

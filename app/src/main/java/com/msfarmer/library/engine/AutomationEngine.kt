package com.msfarmer.library.engine

import com.msfarmer.library.accessibility.GestureDispatcher
import com.msfarmer.library.data.LogRepository
import com.msfarmer.library.model.AppSettings
import com.msfarmer.library.model.CombatAimingStrategy
import com.msfarmer.library.model.DifficultyRoutingMode
import com.msfarmer.library.model.EngineSnapshot
import com.msfarmer.library.model.FarmState
import com.msfarmer.library.model.HelperSelectionMode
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

class DefaultFrameMatcher(private val visionEngine: VisionEngine) : FrameMatcher {
    override fun matchAll(
        frame: RgbImage,
        templates: Map<TemplateId, VisionTemplate>,
        threshold: Float
    ): Map<TemplateId, MatchResult> {
        val prepared = visionEngine.prepareFrame(frame)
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
    private var networkRetryCount: Int = 0
    private var consecutiveStagnantScrolls: Int = 0
    private var shotCycleIndex: Int = 0

    // Active quest / retire / helper flags
    private var currentQuestHash: Long? = null
    private val blacklistedQuestHashes = mutableListOf<Long>()
    private var currentRunEnteredCombat: Boolean = false
    private var currentRunAborted: Boolean = false
    private var awaitingStaminaConfirm: Boolean = false
    private var awaitingStaminaOk: Boolean = false
    private var awaitingGoldenBellConfirm: Boolean = false
    private var awaitingGoldenBellOk: Boolean = false
    private var awaitingGiveUpConfirm: Boolean = false
    private var awaitingExtraChanceConfirm: Boolean = false
    private var retireStage: Int = 0 // 0=none, 1=menu tapped, 2=retire tapped
    private var selfHelperTabTapped: Boolean = false
    private var helperSelectAttempt: Int = 0

    // Bell Sprint Mode (60-minute countdown)
    private var bellSprintEndsAtMs: Long = 0L
    private var bellSprintActive: Boolean = false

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
        transitionTo(FarmState.LIBRARY_LIST, "開始高效率追憶書庫農珠（目標 ${settings.maxRuns} 場）")
        publishSnapshot(isRunning = true, isPaused = false, reason = "運作中")

        loopJob = scope.launch {
            while (isActive && _snapshot.value.isRunning) {
                if (_snapshot.value.isPaused) {
                    sleeper(300L)
                    continue
                }
                val tickStart = clockMs()
                runSingleTick()
                val elapsed = (clockMs() - tickStart).coerceAtLeast(0L)
                val targetPoll = currentPollIntervalMs()
                val remaining = (targetPoll - elapsed).coerceAtLeast(30L)
                sleeper(remaining)
            }
        }
    }

    fun toggleBellSprint(): Boolean {
        setBellSprint(!bellSprintActive)
        return bellSprintActive
    }

    fun setBellSprint(enabled: Boolean) {
        bellSprintActive = enabled
        bellSprintEndsAtMs = if (enabled) clockMs() + BELL_SPRINT_DURATION_MS else 0L
        logRepository.append(
            currentState,
            if (enabled) "已啟動「任選鈴」60 分鐘衝刺模式（180ms 極速輪詢＋自動體力罐）"
            else "已關閉「任選鈴」衝刺模式"
        )
        publishTelemetry(clockMs())
    }

    fun clearSessionBlacklist() {
        blacklistedQuestHashes.clear()
        logRepository.append(currentState, "已清除本次工作階段關卡黑名單")
        publishTelemetry(clockMs())
    }

    fun isHashBlacklisted(hash: Long): Boolean =
        blacklistedQuestHashes.any { PerceptualHash.isSimilar(it, hash, DHASH_MAX_HAMMING) }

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
        networkRetryCount = 0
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
            else -> if (bellSprintActive) BELL_SPRINT_MENU_POLL_MS else MENU_POLL_MS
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

        // Check Bell Sprint countdown expiration
        if (bellSprintActive && now >= bellSprintEndsAtMs) {
            bellSprintActive = false
            bellSprintEndsAtMs = 0L
            logRepository.append(currentState, "任選鈴 60 分鐘衝刺時間已結束，自動切回一般模式", "WARN")
            onAlert("任選鈴衝刺結束", "60 分鐘倒數結束！本次已完成 $completedRuns 場（約 $estimatedOrbs 顆寶珠）")
        }

        val frame = frameProvider()
        if (frame == null) {
            logRepository.append(currentState, "等待螢幕擷取畫面...", "WARN")
            return
        }

        val templates = templatesProvider()
        val scopedTemplates = relevantTemplatesForState(currentState, templates)
        val frameDiff = frameDiffDetector.computeDiffAndUpdate(frame)
        val matches = frameMatcher.matchAll(frame, scopedTemplates, settings.matchThreshold)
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
        val minDebounce = if (bellSprintActive) 120L else 160L
        if (currentState != FarmState.IN_COMBAT &&
            currentState != FarmState.POST_QUEST_RESULTS &&
            now - lastActionAtMs < minDebounce
        ) {
            return
        }

        when (currentState) {
            FarmState.LIBRARY_LIST -> handleLibraryList(frame, templates, matches, settings, dispatcher, frameDiff, now)
            FarmState.SELECT_DIFFICULTY -> handleSelectDifficulty(frame, templates, matches, settings, dispatcher, now)
            FarmState.SELECT_MODE -> handleSelectMode(matches, settings, dispatcher, now)
            FarmState.PRE_ENTRY_GUARDRAILS -> handlePreEntryGuardrails(matches, settings, dispatcher, now)
            FarmState.SELECT_HELPER -> handleSelectHelper(matches, settings, dispatcher, now)
            FarmState.CONFIRM_DECK -> handleConfirmDeck(matches, settings, dispatcher, now)
            FarmState.IN_COMBAT -> handleInCombat(frame, matches, settings, dispatcher, frameDiff, now)
            FarmState.POST_QUEST_RESULTS -> handlePostQuestResults(templates, matches, settings, dispatcher, now)
            FarmState.WATCHDOG_RECOVERY -> handleWatchdogRecovery(matches, settings, dispatcher, now)
            FarmState.IDLE, FarmState.PAUSED, FarmState.STOPPED -> Unit
        }
    }

    private suspend fun handleGlobalInterrupts(
        matches: Map<TemplateId, MatchResult>,
        settings: AppSettings,
        dispatcher: GestureDispatcher,
        now: Long
    ): Boolean {
        // 1. Date Reset Guard (04:00換日)
        if (settings.dateResetGuard && matches[TemplateId.DATE_CHANGE_POPUP]?.matched == true) {
            pauseWithAlert("偵測到換日提示", "遊戲日期已變更，請返回主畫面確認後再繼續")
            return true
        }

        // 2. Network Error Auto-Retry (up to 5 times)
        val netRetry = matches[TemplateId.NETWORK_ERROR_RETRY_BTN]
        if (netRetry != null && netRetry.matched) {
            if (settings.autoRetryNetwork && networkRetryCount < MAX_NETWORK_RETRIES) {
                networkRetryCount++
                performTap(
                    dispatcher,
                    NormalizedPoint(netRetry.centerNormX, netRetry.centerNormY),
                    settings,
                    now,
                    "偵測到連線錯誤，自動點擊重試 ($networkRetryCount/$MAX_NETWORK_RETRIES)"
                )
                return true
            } else {
                pauseWithAlert("連線錯誤已暫停", "連續網路重試達上限 ($MAX_NETWORK_RETRIES 次)，請檢查網路連線")
                return true
            }
        } else {
            networkRetryCount = 0
        }

        // 3. Monster Box Full -> HARD GUARDRAIL: Pause + Alert, NEVER expand with orbs
        if (matches[TemplateId.BOX_FULL_POPUP]?.matched == true) {
            if (settings.pauseOnBoxFull) {
                pauseWithAlert("怪物箱已滿", "怪物箱已滿，請先整理怪物箱（絕不使用寶珠擴充）")
            } else {
                stopWithAlert("怪物箱已滿", "怪物箱已滿，已自動停止")
            }
            return true
        }

        // 4. Insufficient Library Points -> Auto-use Golden Bell (任選鈴, 2hr 0pt) with strict high-confidence
        // guardrail (NEVER tap Orbs!), or stop cleanly if Golden Bell button is not safely detected.
        if (awaitingGoldenBellOk) {
            val okBtn = matches[TemplateId.MODAL_OK_BTN]?.takeIf { it.matched }
                ?: matches[TemplateId.RESULT_OK_BTN]?.takeIf { it.matched }
            if (okBtn != null) {
                performTap(dispatcher, NormalizedPoint(okBtn.centerNormX, okBtn.centerNormY), settings, now, "任選鈴已啟用，點擊 OK 繼續")
                awaitingGoldenBellOk = false
                stateEnteredAtMs = now
                return true
            }
        }
        if (awaitingGoldenBellConfirm) {
            val confirmYes = matches[TemplateId.CONFIRM_YES_BTN]
            if (confirmYes != null && confirmYes.matched) {
                performTap(dispatcher, NormalizedPoint(confirmYes.centerNormX, confirmYes.centerNormY), settings, now, "確認使用任選鈴（開啟 2 小時 0 pt 免費遊玩）")
                awaitingGoldenBellConfirm = false
                awaitingGoldenBellOk = true
                setBellSprint(true)
                return true
            }
        }
        if (matches[TemplateId.INSUFFICIENT_POINTS_POPUP]?.matched == true) {
            if (settings.autoUseGoldenBell) {
                val bellBtn = matches[TemplateId.USE_GOLDEN_BELL_BTN]
                if (bellBtn != null && bellBtn.matched && bellBtn.score >= STAMINA_MIN_HIGH_CONFIDENCE) {
                    performTap(
                        dispatcher,
                        NormalizedPoint(bellBtn.centerNormX, bellBtn.centerNormY),
                        settings,
                        now,
                        "書庫點數耗盡 → 自動使用任選鈴 (score=${"%.2f".format(bellBtn.score)})"
                    )
                    awaitingGoldenBellConfirm = true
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
        templates: Map<TemplateId, VisionTemplate>,
        matches: Map<TemplateId, MatchResult>,
        settings: AppSettings,
        dispatcher: GestureDispatcher,
        frameDiff: Float,
        now: Long
    ) {
        if (completedRuns >= settings.maxRuns) {
            stopWithAlert("農珠目標達成", "已完成 $completedRuns/${settings.maxRuns} 場（預估獲得 $estimatedOrbs 顆寶珠）")
            return
        }

        if (matches[TemplateId.NO_QUESTS_LEFT]?.matched == true) {
            stopWithAlert("追憶書庫已完成", "追憶書庫可領取關卡已完成！總計 $completedRuns 場（略過 $skippedQuests 場）")
            return
        }

        // State priority: always evaluate downstream screens AND SELECT_DIFFICULTY BEFORE LIBRARY_LIST
        // (because LIBRARY_HEADER remains visible while the difficulty drawer is open).
        if (matches[TemplateId.MODAL_OK_BTN]?.matched == true ||
            matches[TemplateId.RESULT_OK_BTN]?.matched == true ||
            matches[TemplateId.CLEAR_SUMMARY_OK_LEFT]?.matched == true ||
            matches[TemplateId.EXTRA_CHANCE_GIVE_UP_BTN]?.matched == true ||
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
            selfHelperTabTapped = false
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
            (matches[TemplateId.DIFFICULTY_DETAIL_BTN]?.matched == true ||
                matches[TemplateId.DIFFICULTY_BTN]?.matched == true)
        ) {
            transitionTo(FarmState.SELECT_DIFFICULTY, "偵測到難易度抽屜（優先於書庫列表）")
            handleSelectDifficulty(frame, templates, matches, settings, dispatcher, now)
            return
        }

        if (matches[TemplateId.LIBRARY_HEADER]?.matched != true) {
            matches[TemplateId.RESULT_OK_BTN]?.takeIf { it.matched }?.let { ok ->
                performTap(dispatcher, NormalizedPoint(ok.centerNormX, ok.centerNormY), settings, now, "關閉殘留結算視窗")
            }
            return
        }

        when (settings.libraryViewMode) {
            LibraryViewMode.GRID_5COL -> {
                for (col in 0 until GRID_5COL_COUNT) {
                    val pt = gridQuestTapPoint(col)
                    val tileRect = gridQuestTileRect(col)
                    val tileHash = PerceptualHash.computeDHash(frame, tileRect)
                    if (!isHashBlacklisted(tileHash)) {
                        consecutiveStagnantScrolls = 0
                        currentQuestHash = tileHash
                        performTap(dispatcher, pt, settings, now, "點擊未黑名單關卡（網格第 ${col + 1} 欄）")
                        transitionTo(FarmState.SELECT_DIFFICULTY, "進入難易度選擇")
                        return
                    }
                }
            }
            LibraryViewMode.LIST_ROWS -> {
                val rowIds = listOf(TapPointId.QUEST_ROW_1, TapPointId.QUEST_ROW_2, TapPointId.QUEST_ROW_3)
                for (rowId in rowIds) {
                    val pt = tapPoint(rowId)
                    val rowRect = questRowBannerRect(pt)
                    val rowHash = PerceptualHash.computeDHash(frame, rowRect)
                    if (!isHashBlacklisted(rowHash)) {
                        consecutiveStagnantScrolls = 0
                        currentQuestHash = rowHash
                        performTap(dispatcher, pt, settings, now, "點擊未黑名單關卡 (${rowId.labelZh})")
                        transitionTo(FarmState.SELECT_DIFFICULTY, "進入難易度選擇")
                        return
                    }
                }
            }
        }

        // All visible quests are blacklisted -> scroll down and rescan
        if (frameDiff < STAGNANT_FRAME_DIFF) {
            consecutiveStagnantScrolls++
        } else {
            consecutiveStagnantScrolls = 0
        }
        if (consecutiveStagnantScrolls >= MAX_UNCHANGED_SCROLLS) {
            stopWithAlert("無更多可刷關卡", "連續捲動 $MAX_UNCHANGED_SCROLLS 次無變化，剩餘關卡皆在略過名單中")
            return
        }
        logRepository.append(currentState, "目前可見關卡皆在黑名單內，向下捲動列表 ($consecutiveStagnantScrolls/$MAX_UNCHANGED_SCROLLS)")
        dispatcher.swipe(
            start = NormalizedPoint(0.50f, 0.72f),
            end = NormalizedPoint(0.50f, 0.35f),
            durationMs = 420L
        )
        lastActionAtMs = now
    }

    private suspend fun handleSelectDifficulty(
        frame: RgbImage,
        templates: Map<TemplateId, VisionTemplate>,
        matches: Map<TemplateId, MatchResult>,
        settings: AppSettings,
        dispatcher: GestureDispatcher,
        now: Long
    ) {
        // ★5以下限制 auto-skip & blacklist
        if (settings.skipStar5Restricted && matches[TemplateId.STAR5_RESTRICTION_BADGE]?.matched == true) {
            blacklistCurrentQuest("★5以下限制")
            val cancelBtn = matches[TemplateId.FRIEND_REQUEST_CANCEL_BTN]?.takeIf { it.matched }
                ?: matches[TemplateId.RESULT_OK_BTN]?.takeIf { it.matched }
            val cancelPt = if (cancelBtn != null) {
                NormalizedPoint(cancelBtn.centerNormX, cancelBtn.centerNormY)
            } else {
                NormalizedPoint(0.15f, 0.12f) // top-left back / close drawer
            }
            performTap(dispatcher, cancelPt, settings, now, "略過 ★5以下限制關卡並返回列表")
            transitionTo(FarmState.LIBRARY_LIST, "已將 ★5以下限制關卡加入黑名單")
            return
        }

        if (matches[TemplateId.SOLO_PLAY_BTN]?.matched == true) {
            transitionTo(FarmState.SELECT_MODE, "進入遊玩方式選擇")
            return
        }
        if (matches[TemplateId.LOW_STAMINA_POPUP]?.matched == true) {
            transitionTo(FarmState.PRE_ENTRY_GUARDRAILS, "偵測到體力不足")
            return
        }
        if (matches[TemplateId.HELPER_SCREEN_HEADER]?.matched == true) {
            selfHelperTabTapped = false
            helperSelectAttempt = 0
            transitionTo(FarmState.SELECT_HELPER, "進入選擇幫手")
            return
        }

        val pickLowest = when (settings.difficultyRoutingMode) {
            DifficultyRoutingMode.AUTO_SMART -> {
                val alreadyCleared = matches[TemplateId.CLEARED_STAMP]?.matched == true
                if (alreadyCleared) {
                    logRepository.append(currentState, "AUTO_SMART：偵測到「過關！」→ 選擇最低難度省體省點數")
                    true
                } else {
                    logRepository.append(currentState, "AUTO_SMART：未過關新關卡 → 選擇最高難度一次全破")
                    false
                }
            }
            DifficultyRoutingMode.HIGHEST_FIRST -> false
            DifficultyRoutingMode.LOWEST_FIRST -> true
        }

        // Universal difficulty row matching via cyan 詳情 button (works for 究極/極/上級/中級)
        val detailTpl = templates[TemplateId.DIFFICULTY_DETAIL_BTN]
        if (detailTpl != null) {
            val prepared = quickVisionEngine.prepareFrame(frame)
            val rows = quickVisionEngine.findAllVerticalMatches(
                preparedFrame = prepared,
                template = detailTpl,
                threshold = settings.matchThreshold
            )
            if (rows.isNotEmpty()) {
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
            // Drawer still didn't open after timeout -> return to LIBRARY_LIST to retry tapping the quest
            if (matches[TemplateId.LIBRARY_HEADER]?.matched == true) {
                transitionTo(FarmState.LIBRARY_LIST, "等待難易度抽屜逾時，返回書庫列表重試點擊關卡")
                return
            }
        }

        // Fallback to calibrated tap slots when DIFFICULTY_DETAIL_BTN template is absent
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
            selfHelperTabTapped = false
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
            if (matches[TemplateId.DIFFICULTY_DETAIL_BTN]?.matched == true ||
                matches[TemplateId.DIFFICULTY_BTN]?.matched == true
            ) {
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
            val effectiveStaminaMode = if (bellSprintActive) StaminaMode.USE_STAMINA_MIN else settings.staminaMode
            if (effectiveStaminaMode == StaminaMode.USE_STAMINA_MIN) {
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
            selfHelperTabTapped = false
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
            // Wait briefly (~450ms) after entering SELECT_HELPER so the helper list finishes animating
            // before tapping the self-helper card.
            if (now - stateEnteredAtMs < HELPER_SETTLE_MS) {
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

        val startBtn = matches[TemplateId.START_QUEST_BTN]
        if (startBtn != null && startBtn.matched) {
            performTap(dispatcher, NormalizedPoint(startBtn.centerNormX, startBtn.centerNormY), settings, now, "點擊出擊")
            enterCombat(now)
            return
        }

        // Self-healing: if START_QUEST_BTN doesn't appear within 2.5s and HELPER_SCREEN_HEADER
        // is still visible (e.g. tap swallowed during list animation), bounce back to SELECT_HELPER!
        if (now - stateEnteredAtMs >= CONFIRM_DECK_SELF_HEAL_MS &&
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
        matches: Map<TemplateId, MatchResult>,
        settings: AppSettings,
        dispatcher: GestureDispatcher,
        frameDiff: Float,
        now: Long
    ) {
        // Priority 1: Confirm Give Up / Auto-Retire confirmation dialog
        if (awaitingGiveUpConfirm || retireStage == 2) {
            val confirmYes = matches[TemplateId.CONFIRM_YES_BTN]
            if (confirmYes != null && confirmYes.matched) {
                performTap(dispatcher, NormalizedPoint(confirmYes.centerNormX, confirmYes.centerNormY), settings, now, "確認放棄 / 退出冒險")
                awaitingGiveUpConfirm = false
                retireStage = 0
                currentRunAborted = true
                transitionTo(FarmState.POST_QUEST_RESULTS, "已退關，返回書庫列表")
                return
            }
        }

        // Priority 2: Auto-Retire step 2 (tap RETIRE_QUEST_BTN inside battle menu)
        if (retireStage == 1) {
            val retireBtn = matches[TemplateId.RETIRE_QUEST_BTN]
            if (retireBtn != null && retireBtn.matched) {
                performTap(dispatcher, NormalizedPoint(retireBtn.centerNormX, retireBtn.centerNormY), settings, now, "點擊「退出冒險」")
                retireStage = 2
                return
            }
        }

        // Priority 3: Defeat / Continue popup -> STRICTLY tap GIVE_UP_BTN, NEVER continue with Orbs
        val continuePopup = matches[TemplateId.CONTINUE_POPUP]
        val giveUpBtn = matches[TemplateId.GIVE_UP_BTN]
        if ((continuePopup != null && continuePopup.matched) || (giveUpBtn != null && giveUpBtn.matched)) {
            if (giveUpBtn != null && giveUpBtn.matched) {
                blacklistCurrentQuest("敗北放棄")
                performTap(dispatcher, NormalizedPoint(giveUpBtn.centerNormX, giveUpBtn.centerNormY), settings, now, "偵測到敗北視窗 → 嚴格點擊「放棄」")
                awaitingGiveUpConfirm = true
                currentRunAborted = true
            } else {
                logRepository.append(currentState, "偵測到敗北視窗，等待「放棄」按鈕（嚴禁接關）", "WARN")
            }
            return
        }

        // Priority 4: Clear banner or Result buttons -> immediate transition to POST_QUEST_RESULTS
        if (matches[TemplateId.CLEAR_BANNER]?.matched == true ||
            matches[TemplateId.RESULT_OK_BTN]?.matched == true ||
            matches[TemplateId.MODAL_OK_BTN]?.matched == true ||
            matches[TemplateId.FRIEND_REQUEST_CANCEL_BTN]?.matched == true ||
            matches[TemplateId.BACK_TO_LIST_BTN]?.matched == true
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
        val elapsedSec = ((now - questStartedAtMs) / 1000L).toInt()
        if (retireStage == 0 && (currentTurnCount >= settings.maxTurnsPerQuest || elapsedSec >= settings.maxSecondsPerQuest)) {
            val reason = if (currentTurnCount >= settings.maxTurnsPerQuest) {
                "超過回合上限 ($currentTurnCount/${settings.maxTurnsPerQuest})"
            } else {
                "超過時間上限 (${elapsedSec}s/${settings.maxSecondsPerQuest}s)"
            }
            blacklistCurrentQuest(reason)
            val menuBtn = matches[TemplateId.BATTLE_MENU_BTN]
            if (menuBtn != null && menuBtn.matched) {
                performTap(dispatcher, NormalizedPoint(menuBtn.centerNormX, menuBtn.centerNormY), settings, now, "觸發自動退關 ($reason) → 點擊 MENU")
                retireStage = 1
                currentRunAborted = true
            } else {
                pauseWithAlert("超時未偵測到 MENU", "關卡已 $reason，但未擷取戰鬥 MENU 按鈕，已自動暫停")
            }
            return
        }

        // Priority 6: In-battle anchor + Playfield motion settlement + Post-shot launch verification
        val inBattle = matches[TemplateId.IN_BATTLE_ANCHOR]?.matched == true ||
            matches[TemplateId.BATTLE_LABEL_ANCHOR]?.matched == true ||
            matches[TemplateId.BATTLE_MENU_BTN]?.matched == true
        val interruptPresent = matches[TemplateId.CONTINUE_POPUP]?.matched == true ||
            matches[TemplateId.CLEAR_BANNER]?.matched == true ||
            matches[TemplateId.RESULT_OK_BTN]?.matched == true

        if (!inBattle || retireStage != 0 || interruptPresent) {
            playfieldSettlement.reset()
            // Instant IN_COMBAT -> POST_QUEST_RESULTS handoff:
            // Once at least 1 shot has been fired, if both battle anchors vanish for 2 consecutive
            // frames (~350-500ms) with no defeat/network/library screen, enter turbo result skipping immediately.
            val noBlockingScreen = matches[TemplateId.CONTINUE_POPUP]?.matched != true &&
                matches[TemplateId.GIVE_UP_BTN]?.matched != true &&
                matches[TemplateId.NETWORK_ERROR_RETRY_BTN]?.matched != true &&
                matches[TemplateId.LIBRARY_HEADER]?.matched != true
            if (!inBattle && currentTurnCount >= 1 && retireStage == 0 && noBlockingScreen) {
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

        // Brief post-launch settle wait (1.4s) before resuming stillness checks
        if (now < postLaunchWaitUntilMs) {
            playfieldSettlement.reset()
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
        if (motionDelta >= HIGH_MOTION_COMBO_DELTA) {
            lastHighMotionAtMs = now
            consecutiveLowDiffShots = 0
        }

        // Only Ready to Shoot when IN_BATTLE is true AND >= 2 consecutive still frames (delta < 5.5).
        // Smart auto-resume failsafe: starts counting 6.5s ONLY AFTER high-motion combo animations
        // (delta >= 12.0) have ended, so long friendship combos (e.g. 162 Hits) are NEVER interrupted
        // while animated Gravity Barriers (steady delta 6..10) still auto-resume cleanly!
        val idleAnchorMs = maxOf(lastCombatShotAtMs, lastHighMotionAtMs, stateEnteredAtMs)
        val forceResumeCombat = idleAnchorMs > 0L &&
            motionDelta < HIGH_MOTION_COMBO_DELTA &&
            (now - idleAnchorMs) >= COMBAT_IDLE_FORCE_SHOT_MS
        if (playfieldSettlement.consecutiveStillFrames < REQUIRED_STILL_FRAMES && !forceResumeCombat) {
            return
        }
        if (forceResumeCombat && playfieldSettlement.consecutiveStillFrames < REQUIRED_STILL_FRAMES) {
            logRepository.append(
                currentState,
                "場地特效持續動畫超過 ${COMBAT_IDLE_FORCE_SHOT_MS / 1000}s（delta=${"%.1f".format(motionDelta)}），自動恢復彈射 [ANOMALY] state=${currentState.name} reason=force_resume_combat",
                "WARN"
            )
            lastCombatShotAtMs = now
        }

        val activeSlotIdx = combatVision.detectActivePortraitSlot(
            frame = frame,
            previousFrame = prevFrame,
            expectedSlotIndex = expectedSlot - 1
        )

        // Auto Strike Shot (SS) when next turn >= ssMinTurn and SS_READY_BADGE matches
        if (settings.autoUseSS &&
            (currentTurnCount + 1) >= settings.ssMinTurn &&
            matches[TemplateId.SS_READY_BADGE]?.matched == true
        ) {
            val portraitPt = combatVision.portraitTapPoint(activeSlotIdx)
            logRepository.append(currentState, "第 ${currentTurnCount + 1} 回合自動發動 SS（角色 ${activeSlotIdx + 1}P）")
            dispatcher.tap(portraitPt, settings.tapDurationMs)
            sleeper(SS_ACTIVATE_DELAY_MS)
        }

        var shotFrame = frame
        var shotDecision = selectCombatShotDetailed(shotFrame, settings, expectedSlotIndex = activeSlotIdx)
        // If SMART_ALLY_AIM temporarily missed the active slot's badge (e.g. boss sprite overlap),
        // wait 1 extra poll (180ms) and re-sample once before falling back.
        if (settings.combatAimingStrategy == CombatAimingStrategy.SMART_ALLY_AIM &&
            shotDecision.aimResult == null &&
            consecutiveLowDiffShots < CYCLE_FALLBACK_LOW_DIFF_LIMIT
        ) {
            sleeper(COMBAT_POLL_MS)
            val resampled = frameProvider()
            if (resampled != null) {
                shotFrame = resampled
                shotDecision = selectCombatShotDetailed(shotFrame, settings, expectedSlotIndex = activeSlotIdx)
            }
        }
        val drag = shotDecision.drag
        val preShotActivePos = shotDecision.aimResult?.activeUnit
        val preShotSlot = activeSlotIdx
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
        val dispatched = dispatcher.slingshotDrag(drag.start, drag.end, settings.dragDurationMs)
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
        // Confirm launch ONLY when:
        //   1) maxSpike >= LAUNCH_SPIKE_THRESHOLD (9.5f), OR
        //   2) maxSpike >= LAUNCH_MOVED_SPIKE_THRESHOLD (7.0f) AND active unit badge disappeared or moved >= 0.05.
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
            if (maxSpike >= CombatVision.LAUNCH_SPIKE_THRESHOLD) {
                launched = true
                break
            }
            if (maxSpike >= CombatVision.LAUNCH_MOVED_SPIKE_THRESHOLD && preShotActivePos != null) {
                val postSlotPos = combatVision.locateSlotBallPosition(postFrame, preShotSlot)
                val movedOrGone = postSlotPos == null || kotlin.math.hypot(
                    (postSlotPos.x - preShotActivePos.x).toDouble(),
                    (postSlotPos.y - preShotActivePos.y).toDouble()
                ) >= CombatVision.LAUNCH_BADGE_MOVED_MIN_DIST
                if (movedOrGone) {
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

        when (settings.combatAimingStrategy) {
            CombatAimingStrategy.CYCLE_ANGLES -> {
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
            CombatAimingStrategy.FIXED_OPENING_THEN_SMART -> {
                if (nextTurn == 1) {
                    val drag = combatVision.buildSafeSlingshotForLaunchAngle(
                        launchAngleDeg = settings.turn1OpeningAngleDeg.toDouble(),
                        startX = startX,
                        startY = startY,
                        pullDistance = pullHeightFrac,
                        screenWidth = frame.width,
                        screenHeight = frame.height
                    )
                    return ShotDecision(drag = drag, mode = "FIXED", confidence = 1f, aimResult = null)
                }
                if (nextTurn == 2) {
                    val drag = combatVision.buildSafeSlingshotForLaunchAngle(
                        launchAngleDeg = settings.turn2OpeningAngleDeg.toDouble(),
                        startX = startX,
                        startY = startY,
                        pullDistance = pullHeightFrac,
                        screenWidth = frame.width,
                        screenHeight = frame.height
                    )
                    return ShotDecision(drag = drag, mode = "FIXED", confidence = 1f, aimResult = null)
                }
            }
            CombatAimingStrategy.SMART_ALLY_AIM -> {
                // Let CombatVision compute the real Turn 1 vector (1P -> 4P with 3.5° micro-tilt)
                // instead of hardcoding 16° (which flew over 3rd and 4th).
                // If Turn 1 detection fails below, we fall back to a shallow 7.5° sweep.
            }
        }

        // Turn 2+ confidence-gated hybrid aiming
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

        val drag = if (nextTurn == 1 && settings.combatAimingStrategy == CombatAimingStrategy.SMART_ALLY_AIM) {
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
            // Aim from arena center toward the mean of detected visible allies instead of blindly firing into a wall
            val visibleAllies = combatVision.detectVisibleAllyCenters(frame)
            if (visibleAllies.isNotEmpty()) {
                val meanX = (visibleAllies.sumOf { it.x.toDouble() } / visibleAllies.size).toFloat()
                val meanY = (visibleAllies.sumOf { it.y.toDouble() } / visibleAllies.size).toFloat()
                val arenaCenter = NormalizedPoint(startX, startY)
                val meanTarget = NormalizedPoint(meanX, meanY)
                if (kotlin.math.hypot((meanX - startX).toDouble(), (meanY - startY).toDouble()) >= 0.05) {
                    val centerAim = combatVision.computeAimVector(
                        activeUnit = arenaCenter,
                        targetAlly = meanTarget,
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

        // Priority 1b: Boss Warning / stage cut-in recovery -> if HP bar or BATTLE label reappears, bounce right back to IN_COMBAT!
        if ((matches[TemplateId.IN_BATTLE_ANCHOR]?.matched == true ||
                matches[TemplateId.BATTLE_LABEL_ANCHOR]?.matched == true) &&
            matches[TemplateId.RESULT_OK_BTN]?.matched != true &&
            matches[TemplateId.CLEAR_SUMMARY_OK_LEFT]?.matched != true &&
            matches[TemplateId.MODAL_OK_BTN]?.matched != true &&
            matches[TemplateId.CLEAR_BANNER]?.matched != true &&
            matches[TemplateId.BACK_TO_LIST_BTN]?.matched != true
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

        // Priority 3: Network Error Retry
        matches[TemplateId.NETWORK_ERROR_RETRY_BTN]?.takeIf { it.matched }?.let { retry ->
            val tapMs = nextPostQuestTapDurationMs()
            dispatcher.tap(NormalizedPoint(retry.centerNormX, retry.centerNormY), tapMs)
            lastActionAtMs = now
            postQuestButtonCooldownUntilMs = now + nextPostQuestButtonCooldownMs()
            logRepository.append(currentState, "結算中連線錯誤，點擊重試")
            return
        }

        // Brief post-button cooldown (220..280ms) after tapping OK / Cancel / Back
        if (now < postQuestButtonCooldownUntilMs) {
            return
        }

        // Priority 4: Friend Request Cancel
        matches[TemplateId.FRIEND_REQUEST_CANCEL_BTN]?.takeIf { it.matched }?.let { btn ->
            performPostQuestButtonTap(dispatcher, NormalizedPoint(btn.centerNormX, btn.centerNormY), now, "取消好友申請")
            return
        }

        // Priority 4b: EX Stage ("EXTRA CHANCE!") -> strictly tap 放棄 (NEVER waste time on EX stage)
        if (awaitingExtraChanceConfirm) {
            matches[TemplateId.CONFIRM_YES_BTN]?.takeIf { it.matched }?.let { yesBtn ->
                performPostQuestButtonTap(dispatcher, NormalizedPoint(yesBtn.centerNormX, yesBtn.centerNormY), now, "確認放棄 EX 追加關卡")
                awaitingExtraChanceConfirm = false
                stateEnteredAtMs = now
                return
            }
        }
        matches[TemplateId.EXTRA_CHANCE_GIVE_UP_BTN]?.takeIf { it.matched }?.let { btn ->
            performPostQuestButtonTap(dispatcher, NormalizedPoint(btn.centerNormX, btn.centerNormY), now, "偵測到 EX 追加關卡（EXTRA CHANCE!）→ 自動點擊「放棄」")
            awaitingExtraChanceConfirm = true
            stateEnteredAtMs = now
            return
        }

        // Priority 5: Back to Quest List (NEVER tap 再挑戰一次)
        matches[TemplateId.BACK_TO_LIST_BTN]?.takeIf { it.matched }?.let { btn ->
            performPostQuestButtonTap(dispatcher, NormalizedPoint(btn.centerNormX, btn.centerNormY), now, "點擊回到冒險列表")
            stateEnteredAtMs = now
            return
        }

        // Priority 5b: Returned to Adventure Hub or Home Screen after reward summary -> re-enter 追憶書庫!
        // Use a dedicated 1.2s navigation cooldown and disable rapid safe-zone tapping so we NEVER
        // double-tap into 活動冒險 or scroll the Adventure Hub wheel during screen fade-in.
        matches[TemplateId.ADVENTURE_LIBRARY_BTN]?.takeIf { it.matched }?.let { btn ->
            postQuestNavStarted = true
            dispatcher.tap(NormalizedPoint(btn.centerNormX, btn.centerNormY), nextPostQuestTapDurationMs())
            lastActionAtMs = now
            postQuestButtonCooldownUntilMs = now + HOME_HUB_NAV_COOLDOWN_MS
            stateEnteredAtMs = now
            logRepository.append(currentState, "結算完成：點擊冒險選單「追憶書庫」")
            return
        }
        matches[TemplateId.HOME_ADVENTURE_BTN]?.takeIf { it.matched }?.let { btn ->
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

        // Once we have reached the Home Screen / Adventure Hub navigation phase, DO NOT rapid-tap
        // the safe dead-zone (wait cleanly for 追憶書庫 / LIBRARY_HEADER to finish loading).
        if (postQuestNavStarted) {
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
                ?: matches[TemplateId.FRIEND_REQUEST_CANCEL_BTN]?.takeIf { it.matched }
                ?: matches[TemplateId.BACK_TO_LIST_BTN]?.takeIf { it.matched }
            if (dismiss != null) {
                performTap(dispatcher, NormalizedPoint(dismiss.centerNormX, dismiss.centerNormY), settings, now, "看門狗安全關閉視窗")
            } else {
                performTap(dispatcher, SAFE_TOP_NEUTRAL_SKIP, settings, now, "看門狗點擊安全上方空白區嘗試恢復")
            }
            return true
        }
        return false
    }

    private suspend fun handleWatchdogRecovery(
        matches: Map<TemplateId, MatchResult>,
        settings: AppSettings,
        dispatcher: GestureDispatcher,
        now: Long
    ) {
        if (matches[TemplateId.LIBRARY_HEADER]?.matched == true) {
            transitionTo(FarmState.LIBRARY_LIST, "已恢復至追憶書庫列表")
            return
        }
        matches[TemplateId.RESULT_OK_BTN]?.takeIf { it.matched }?.let { ok ->
            performTap(dispatcher, NormalizedPoint(ok.centerNormX, ok.centerNormY), settings, now, "恢復：點擊 OK")
        }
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
        awaitingStaminaConfirm = false
        retireStage = 0
        currentTurnCount = 0
        selfHelperTabTapped = false

        publishTelemetry(now)

        if (completedRuns >= settings.maxRuns) {
            stopWithAlert("農珠目標達成", "已完成 $completedRuns/${settings.maxRuns} 場（預估獲得 $estimatedOrbs 顆寶珠）")
        } else {
            transitionTo(FarmState.LIBRARY_LIST, "返回追憶書庫列表 ($completedRuns/${settings.maxRuns})")
        }
    }

    private fun blacklistCurrentQuest(reason: String) {
        val hash = currentQuestHash
        if (hash != null && !isHashBlacklisted(hash)) {
            blacklistedQuestHashes.add(hash)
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

    private fun tapPoint(id: TapPointId): NormalizedPoint =
        tapPointsProvider()[id] ?: id.defaultPoint

    private fun transitionTo(next: FarmState, reason: String) {
        val prev = currentState
        currentState = next
        stateEnteredAtMs = clockMs()
        watchdogDismissAttempted = false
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
        awaitingGoldenBellConfirm = false
        awaitingGoldenBellOk = false
        awaitingGiveUpConfirm = false
        awaitingExtraChanceConfirm = false
        retireStage = 0
        helperSelectAttempt = 0
        selfHelperTabTapped = false
        currentTurnCount = 0
        expectedSlot = 1
        consecutiveLowDiffShots = 0
        consecutiveMissingBattleAnchorFrames = 0
        playfieldSettlement.reset()
        networkRetryCount = 0
        consecutiveStagnantScrolls = 0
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
        val remainingBell = if (bellSprintActive) (bellSprintEndsAtMs - now).coerceAtLeast(0L) else 0L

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
            bellSprintActive = bellSprintActive,
            bellSprintRemainingMs = remainingBell,
            blacklistedCount = blacklistedQuestHashes.size,
            topMatches = topMatches,
            lastFrameDiff = frameDiff,
            lastFrameTimeMs = now
        )
    }

    companion object {
        const val BELL_SPRINT_MENU_POLL_MS = 100L
        const val MENU_POLL_MS = 120L
        const val COMBAT_POLL_MS = 180L
        const val POST_QUEST_POLL_MS = 80L
        const val POST_QUEST_TAP_MIN_MS = 60L
        const val POST_QUEST_TAP_MAX_MS = 75L
        const val POST_QUEST_BTN_COOLDOWN_MIN_MS = 110L
        const val POST_QUEST_BTN_COOLDOWN_MAX_MS = 150L
        const val HOME_SHORTCUT_HOLD_MS = 1500L
        const val HOME_HUB_NAV_COOLDOWN_MS = 900L
        const val HIGH_MOTION_COMBO_DELTA = 12.0f
        const val MISSING_ANCHOR_HANDOFF_FRAMES = 2
        const val MIN_LAUNCH_SETTLE_MS = 1150L
        const val POST_LAUNCH_SETTLE_WAIT_MS = 1150L
        const val POST_SHOT_VERIFY_STEP_MS = 220L // up to 3 samples (660ms max) with early-exit on motion spike
        const val POST_SHOT_VERIFY_MAX_SAMPLES = 3
        const val CYCLE_FALLBACK_LOW_DIFF_LIMIT = 3
        const val REQUIRED_STILL_FRAMES = 2
        const val SS_ACTIVATE_DELAY_MS = 250L
        const val RAPID_SKIP_INTERVAL_MS = 90L
        const val COMBAT_IDLE_FORCE_SHOT_MS = 4_500L
        const val BELL_SPRINT_DURATION_MS = 120L * 60L * 1000L // 2 hours (120 minutes)

        const val STAMINA_MIN_HIGH_CONFIDENCE = 0.88f
        const val STAGNANT_FRAME_DIFF = 0.008f
        const val MAX_UNCHANGED_SCROLLS = 6
        const val MAX_NETWORK_RETRIES = 5
        const val DHASH_MAX_HAMMING = 8
        const val NON_COMBAT_RECOVER_MS = 30_000L
        const val NON_COMBAT_PAUSE_MS = 50_000L
        const val DIFFICULTY_DRAWER_WAIT_MS = 2_800L
        const val MENU_SELF_HEAL_MS = 3_500L
        const val HELPER_SETTLE_MS = 220L
        const val CONFIRM_DECK_SELF_HEAL_MS = 2_500L

        private val GLOBAL_SAFETY_TEMPLATES: Set<TemplateId> = setOf(
            TemplateId.BOX_FULL_POPUP,
            TemplateId.INSUFFICIENT_POINTS_POPUP,
            TemplateId.USE_GOLDEN_BELL_BTN,
            TemplateId.CONFIRM_YES_BTN,
            TemplateId.NETWORK_ERROR_RETRY_BTN,
            TemplateId.DATE_CHANGE_POPUP,
            TemplateId.MODAL_OK_BTN,
            TemplateId.RESULT_OK_BTN
        )

        private val STATE_TEMPLATES: Map<FarmState, Set<TemplateId>> = mapOf(
            FarmState.IN_COMBAT to (GLOBAL_SAFETY_TEMPLATES + setOf(
                TemplateId.IN_BATTLE_ANCHOR,
                TemplateId.BATTLE_LABEL_ANCHOR,
                TemplateId.BATTLE_MENU_BTN,
                TemplateId.CONTINUE_POPUP,
                TemplateId.GIVE_UP_BTN,
                TemplateId.RETIRE_QUEST_BTN,
                TemplateId.SS_READY_BADGE,
                TemplateId.CLEAR_BANNER,
                TemplateId.FRIEND_REQUEST_CANCEL_BTN,
                TemplateId.BACK_TO_LIST_BTN,
                TemplateId.LIBRARY_HEADER
            )),
            FarmState.POST_QUEST_RESULTS to (GLOBAL_SAFETY_TEMPLATES + setOf(
                TemplateId.LIBRARY_HEADER,
                TemplateId.IN_BATTLE_ANCHOR,
                TemplateId.BATTLE_LABEL_ANCHOR,
                TemplateId.CLEAR_SUMMARY_OK_LEFT,
                TemplateId.EXTRA_CHANCE_GIVE_UP_BTN,
                TemplateId.FRIEND_REQUEST_CANCEL_BTN,
                TemplateId.BACK_TO_LIST_BTN,
                TemplateId.HOME_ADVENTURE_BTN,
                TemplateId.ADVENTURE_LIBRARY_BTN,
                TemplateId.CLEAR_BANNER
            )),
            FarmState.LIBRARY_LIST to (GLOBAL_SAFETY_TEMPLATES + setOf(
                TemplateId.LIBRARY_HEADER,
                TemplateId.NO_QUESTS_LEFT,
                TemplateId.DIFFICULTY_DETAIL_BTN,
                TemplateId.DIFFICULTY_BTN,
                TemplateId.SOLO_PLAY_BTN,
                TemplateId.HELPER_SCREEN_HEADER,
                TemplateId.START_QUEST_BTN,
                TemplateId.IN_BATTLE_ANCHOR,
                TemplateId.BATTLE_LABEL_ANCHOR,
                TemplateId.CLEAR_BANNER,
                TemplateId.CLEAR_SUMMARY_OK_LEFT,
                TemplateId.EXTRA_CHANCE_GIVE_UP_BTN,
                TemplateId.HOME_ADVENTURE_BTN,
                TemplateId.ADVENTURE_LIBRARY_BTN,
                TemplateId.FRIEND_REQUEST_CANCEL_BTN,
                TemplateId.BACK_TO_LIST_BTN
            )),
            FarmState.SELECT_DIFFICULTY to (GLOBAL_SAFETY_TEMPLATES + setOf(
                TemplateId.LIBRARY_HEADER,
                TemplateId.DIFFICULTY_DETAIL_BTN,
                TemplateId.DIFFICULTY_BTN,
                TemplateId.CLEARED_STAMP,
                TemplateId.STAR5_RESTRICTION_BADGE,
                TemplateId.SOLO_PLAY_BTN,
                TemplateId.LOW_STAMINA_POPUP,
                TemplateId.HELPER_SCREEN_HEADER,
                TemplateId.FRIEND_REQUEST_CANCEL_BTN,
                TemplateId.BACK_TO_LIST_BTN
            )),
            FarmState.SELECT_MODE to (GLOBAL_SAFETY_TEMPLATES + setOf(
                TemplateId.SOLO_PLAY_BTN,
                TemplateId.LOW_STAMINA_POPUP,
                TemplateId.HELPER_SCREEN_HEADER,
                TemplateId.START_QUEST_BTN,
                TemplateId.DIFFICULTY_DETAIL_BTN,
                TemplateId.DIFFICULTY_BTN,
                TemplateId.LIBRARY_HEADER,
                TemplateId.FRIEND_REQUEST_CANCEL_BTN,
                TemplateId.BACK_TO_LIST_BTN
            )),
            FarmState.PRE_ENTRY_GUARDRAILS to (GLOBAL_SAFETY_TEMPLATES + setOf(
                TemplateId.LOW_STAMINA_POPUP,
                TemplateId.USE_STAMINA_MIN_BTN,
                TemplateId.HELPER_SCREEN_HEADER,
                TemplateId.START_QUEST_BTN,
                TemplateId.SOLO_PLAY_BTN,
                TemplateId.FRIEND_REQUEST_CANCEL_BTN,
                TemplateId.BACK_TO_LIST_BTN
            )),
            FarmState.SELECT_HELPER to (GLOBAL_SAFETY_TEMPLATES + setOf(
                TemplateId.HELPER_SCREEN_HEADER,
                TemplateId.SELF_HELPER_TAB,
                TemplateId.LOW_STAMINA_POPUP,
                TemplateId.START_QUEST_BTN,
                TemplateId.SOLO_PLAY_BTN,
                TemplateId.FRIEND_REQUEST_CANCEL_BTN,
                TemplateId.BACK_TO_LIST_BTN
            )),
            FarmState.CONFIRM_DECK to (GLOBAL_SAFETY_TEMPLATES + setOf(
                TemplateId.START_QUEST_BTN,
                TemplateId.LOW_STAMINA_POPUP,
                TemplateId.HELPER_SCREEN_HEADER,
                TemplateId.IN_BATTLE_ANCHOR,
                TemplateId.BATTLE_LABEL_ANCHOR,
                TemplateId.BATTLE_MENU_BTN,
                TemplateId.FRIEND_REQUEST_CANCEL_BTN,
                TemplateId.BACK_TO_LIST_BTN
            ))
        )

        /**
         * Returns only the templates relevant to `state` (always including global safety/interrupt
         * guardrails), skipping heavy unrelated templates such as the 178x182 SOLO_PLAY_BTN during
         * IN_COMBAT and POST_QUEST_RESULTS for 3x-4x faster vision ticks.
         */
        fun relevantTemplatesForState(
            state: FarmState,
            all: Map<TemplateId, VisionTemplate>
        ): Map<TemplateId, VisionTemplate> {
            val allowed = STATE_TEMPLATES[state] ?: return all
            if (all.isEmpty()) return all
            val filtered = LinkedHashMap<TemplateId, VisionTemplate>(allowed.size)
            for ((id, tpl) in all) {
                if (id in allowed) {
                    filtered[id] = tpl
                }
            }
            return filtered
        }

        const val DIFFICULTY_BAR_SAFE_TAP_X = 0.42f
        const val GRID_5COL_COUNT = 5
        const val GRID_5COL_FIRST_X = 0.13f
        const val GRID_5COL_STRIDE_X = 0.185f
        const val GRID_5COL_FIRST_Y = 0.52f
        const val GRID_5COL_TILE_HALF_W = 0.09f
        const val GRID_5COL_TILE_HALF_H = 0.05f

        const val TURN1_FALLBACK_SWEEP_ANGLE_DEG = 7.5
        val CYCLE_ANGLES_DEG = listOf(35.0, 145.0, 50.0, 130.0, 28.0, 152.0)
        val SAFE_TOP_NEUTRAL_SKIP = NormalizedPoint(0.50f, 0.14f)

        /**
         * Pure state classifier respecting priority: SELECT_DIFFICULTY is always evaluated
         * BEFORE LIBRARY_LIST because LIBRARY_HEADER remains visible while the drawer is open.
         */
        fun inferScreenState(matches: Map<TemplateId, MatchResult>): FarmState? = when {
            matches[TemplateId.CLEAR_BANNER]?.matched == true ||
                matches[TemplateId.RESULT_OK_BTN]?.matched == true ||
                matches[TemplateId.CLEAR_SUMMARY_OK_LEFT]?.matched == true ||
                matches[TemplateId.MODAL_OK_BTN]?.matched == true ||
                matches[TemplateId.EXTRA_CHANCE_GIVE_UP_BTN]?.matched == true ||
                matches[TemplateId.BACK_TO_LIST_BTN]?.matched == true ||
                matches[TemplateId.HOME_ADVENTURE_BTN]?.matched == true ||
                matches[TemplateId.ADVENTURE_LIBRARY_BTN]?.matched == true -> FarmState.POST_QUEST_RESULTS
            matches[TemplateId.IN_BATTLE_ANCHOR]?.matched == true ||
                matches[TemplateId.BATTLE_LABEL_ANCHOR]?.matched == true ||
                matches[TemplateId.BATTLE_MENU_BTN]?.matched == true -> FarmState.IN_COMBAT
            matches[TemplateId.START_QUEST_BTN]?.matched == true -> FarmState.CONFIRM_DECK
            matches[TemplateId.HELPER_SCREEN_HEADER]?.matched == true -> FarmState.SELECT_HELPER
            matches[TemplateId.SOLO_PLAY_BTN]?.matched == true -> FarmState.SELECT_MODE
            matches[TemplateId.DIFFICULTY_DETAIL_BTN]?.matched == true ||
                matches[TemplateId.DIFFICULTY_BTN]?.matched == true -> FarmState.SELECT_DIFFICULTY
            matches[TemplateId.LIBRARY_HEADER]?.matched == true -> FarmState.LIBRARY_LIST
            else -> null
        }

        fun gridQuestTapPoint(colIndex: Int): NormalizedPoint {
            val col = colIndex.coerceIn(0, GRID_5COL_COUNT - 1)
            return NormalizedPoint(
                x = (GRID_5COL_FIRST_X + col * GRID_5COL_STRIDE_X).coerceIn(0.05f, 0.95f),
                y = GRID_5COL_FIRST_Y
            )
        }

        fun gridQuestTileRect(colIndex: Int): NormalizedRect {
            val pt = gridQuestTapPoint(colIndex)
            return NormalizedRect(
                left = (pt.x - GRID_5COL_TILE_HALF_W).coerceIn(0f, 1f),
                top = (pt.y - GRID_5COL_TILE_HALF_H).coerceIn(0f, 1f),
                right = (pt.x + GRID_5COL_TILE_HALF_W).coerceIn(0f, 1f),
                bottom = (pt.y + GRID_5COL_TILE_HALF_H).coerceIn(0f, 1f)
            )
        }
    }
}

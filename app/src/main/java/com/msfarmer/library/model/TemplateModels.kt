package com.msfarmer.library.model

data class NormalizedPoint(
    val x: Float,
    val y: Float
) {
    fun clamped(): NormalizedPoint = NormalizedPoint(
        x = x.coerceIn(0f, 1f),
        y = y.coerceIn(0f, 1f)
    )
}

data class NormalizedRect(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float
) {
    val width: Float get() = (right - left).coerceAtLeast(0f)
    val height: Float get() = (bottom - top).coerceAtLeast(0f)
    val centerX: Float get() = (left + right) * 0.5f
    val centerY: Float get() = (top + bottom) * 0.5f

    fun isValid(): Boolean = right > left && bottom > top &&
        left >= 0f && top >= 0f && right <= 1f && bottom <= 1f

    fun expanded(margin: Float): NormalizedRect = NormalizedRect(
        left = (left - margin).coerceIn(0f, 1f),
        top = (top - margin).coerceIn(0f, 1f),
        right = (right + margin).coerceIn(0f, 1f),
        bottom = (bottom + margin).coerceIn(0f, 1f)
    )
}

enum class TemplateCategory(val titleZh: String) {
    REQUIRED_CORE("必要核心模板（6 項 — 啟動前必備）"),
    EFFICIENCY_BOOSTERS("輔助戰鬥與導航模板"),
    SAFETY_GUARDRAILS("安全護欄模板（體力 / 怪物箱 / 斷線 / 好友）"),
    AUXILIARY("其他選用模板")
}

enum class TemplateId(
    val labelZh: String,
    val hintZh: String,
    val category: TemplateCategory,
    val defaultRoi: NormalizedRect
) {
    // 1. Core Required (7)
    LIBRARY_HEADER(
        "追憶書庫標題 / 篩選",
        "框選追憶書庫上方標題列或「篩選」按鈕",
        TemplateCategory.REQUIRED_CORE,
        NormalizedRect(0.05f, 0.04f, 0.95f, 0.22f)
    ),
    SOLO_PLAY_BTN(
        "單人遊玩按鈕",
        "框選「單人遊玩」按鈕（建議包含按鈕底色）",
        TemplateCategory.REQUIRED_CORE,
        NormalizedRect(0.10f, 0.35f, 0.90f, 0.72f)
    ),
    HELPER_SCREEN_HEADER(
        "選擇幫手標題",
        "框選「選擇幫手」頁面上方標題文字",
        TemplateCategory.REQUIRED_CORE,
        NormalizedRect(0.10f, 0.04f, 0.90f, 0.22f)
    ),
    START_QUEST_BTN(
        "出擊按鈕",
        "框選確認隊伍畫面的橘/紅色「出擊」按鈕",
        TemplateCategory.REQUIRED_CORE,
        NormalizedRect(0.20f, 0.65f, 0.85f, 0.92f)
    ),
    TURN_INDICATOR(
        "戰鬥中錨點（HP 條）",
        "框選戰鬥畫面左下角「HP」字樣（配合場地靜止偵測判定回合就緒）",
        TemplateCategory.REQUIRED_CORE,
        NormalizedRect(0.02f, 0.72f, 0.25f, 0.80f)
    ),
    RESULT_OK_BTN(
        "結算 OK / 確認按鈕",
        "框選過關獎勵、階級上升或初次過關獎勵的「OK」按鈕",
        TemplateCategory.REQUIRED_CORE,
        NormalizedRect(0.20f, 0.40f, 0.80f, 0.99f)
    ),
    GIVE_UP_BTN(
        "敗北「放棄」按鈕",
        "框選敗北接關視窗中的「放棄」按鈕（絕不點接關）",
        TemplateCategory.AUXILIARY,
        NormalizedRect(0.05f, 0.45f, 0.95f, 0.85f)
    ),

    // 2. Efficiency Boosters
    CLEARED_STAMP(
        "已過關印記「過關！」",
        "框選重置後關卡上的「過關！」印記，用於智慧切換最低難度",
        TemplateCategory.EFFICIENCY_BOOSTERS,
        NormalizedRect(0.05f, 0.20f, 0.95f, 0.80f)
    ),
    SELF_HELPER_TAB(
        "使用自己的角色分頁",
        "框選選擇幫手頁面上方「使用自己的角色」分頁按鈕",
        TemplateCategory.EFFICIENCY_BOOSTERS,
        NormalizedRect(0.35f, 0.12f, 0.96f, 0.28f)
    ),
    SS_READY_BADGE(
        "SS 就緒標示「OK!」",
        "框選底部角色頭像上的「OK!」發光字樣",
        TemplateCategory.EFFICIENCY_BOOSTERS,
        NormalizedRect(0.02f, 0.80f, 0.98f, 0.97f)
    ),
    STAR5_RESTRICTION_BADGE(
        "★5以下限制標示",
        "框選關卡或提示視窗中的「★5以下限制」字樣（自動加入黑名單略過）",
        TemplateCategory.EFFICIENCY_BOOSTERS,
        NormalizedRect(0.10f, 0.20f, 0.90f, 0.70f)
    ),
    BATTLE_MENU_BTN(
        "戰鬥右上角 MENU 按鈕",
        "框選戰鬥畫面右上角「MENU」按鈕（回合超時自動退關用）",
        TemplateCategory.EFFICIENCY_BOOSTERS,
        NormalizedRect(0.75f, 0.02f, 0.99f, 0.14f)
    ),
    RETIRE_QUEST_BTN(
        "退出冒險按鈕",
        "框選戰鬥選單中的「退出冒險」按鈕（超時自動退關用）",
        TemplateCategory.EFFICIENCY_BOOSTERS,
        NormalizedRect(0.15f, 0.40f, 0.85f, 0.85f)
    ),

    // 3. Safety Guardrails (6)
    LOW_STAMINA_POPUP(
        "體力不足彈窗",
        "框選「體力不足」標題文字",
        TemplateCategory.SAFETY_GUARDRAILS,
        NormalizedRect(0.15f, 0.20f, 0.85f, 0.45f)
    ),
    USE_STAMINA_MIN_BTN(
        "使用體力罐按鈕",
        "框選綠色「使用體力罐」按鈕（切勿框到寶珠！）",
        TemplateCategory.SAFETY_GUARDRAILS,
        NormalizedRect(0.10f, 0.40f, 0.90f, 0.78f)
    ),
    BOX_FULL_POPUP(
        "怪物箱已滿彈窗",
        "框選「怪物箱已滿」提示文字（偵測到立即暫停並通知）",
        TemplateCategory.SAFETY_GUARDRAILS,
        NormalizedRect(0.12f, 0.20f, 0.88f, 0.55f)
    ),
    INSUFFICIENT_POINTS_POPUP(
        "書庫點數不足彈窗",
        "框選「書庫點數不足」標題文字（偵測到後自動使用任選鈴或安全停止）",
        TemplateCategory.SAFETY_GUARDRAILS,
        NormalizedRect(0.15f, 0.10f, 0.85f, 0.45f)
    ),
    FRIEND_REQUEST_CANCEL_BTN(
        "好友申請「取消 / 不申請」",
        "框選過關後申請好友視窗的「取消」或「不申請」按鈕",
        TemplateCategory.SAFETY_GUARDRAILS,
        NormalizedRect(0.05f, 0.50f, 0.95f, 0.88f)
    ),
    NETWORK_ERROR_RETRY_BTN(
        "連線錯誤「重試」按鈕",
        "框選網路異常視窗的「重試」按鈕（最多自動重試 5 次）",
        TemplateCategory.SAFETY_GUARDRAILS,
        NormalizedRect(0.20f, 0.50f, 0.85f, 0.85f)
    ),

    // 4. Auxiliary
    CONFIRM_YES_BTN(
        "確認彈窗「是 / 回復」",
        "框選放棄、退出冒險或使用體力罐二次確認的「是」按鈕",
        TemplateCategory.AUXILIARY,
        NormalizedRect(0.10f, 0.44f, 0.92f, 0.86f)
    ),
    BACK_TO_LIST_BTN(
        "回到冒險列表按鈕",
        "框選結算後「回到冒險列表」按鈕（避開再挑戰一次）",
        TemplateCategory.AUXILIARY,
        NormalizedRect(0.05f, 0.60f, 0.95f, 0.95f)
    ),
    DATE_CHANGE_POPUP(
        "日期已變更 / 返回標題",
        "框選跨日 04:00 換日提示視窗（偵測到立即安全暫停）",
        TemplateCategory.AUXILIARY,
        NormalizedRect(0.12f, 0.25f, 0.88f, 0.65f)
    ),
    NO_QUESTS_LEFT(
        "無可領取關卡提示",
        "框選篩選後清單為空時的提示文字",
        TemplateCategory.AUXILIARY,
        NormalizedRect(0.10f, 0.30f, 0.90f, 0.68f)
    ),
    CONTINUE_POPUP(
        "敗北 / 要接關嗎彈窗",
        "框選敗北畫面的「要接關嗎？」標題",
        TemplateCategory.AUXILIARY,
        NormalizedRect(0.12f, 0.18f, 0.88f, 0.48f)
    ),
    CLEAR_BANNER(
        "過關 CLEAR 橫幅",
        "框選戰鬥結束時的 STAGE CLEAR 橫幅（觸發安全快轉結算）",
        TemplateCategory.AUXILIARY,
        NormalizedRect(0.10f, 0.20f, 0.90f, 0.60f)
    ),
    DIFFICULTY_BTN(
        "指定難易度按鈕",
        "選用：若想固定匹配特定難度文字可擷取此項",
        TemplateCategory.AUXILIARY,
        NormalizedRect(0.08f, 0.22f, 0.92f, 0.82f)
    ),
    DIFFICULTY_DETAIL_BTN(
        "難易度列「詳情」按鈕（通用）",
        "框選難易度抽屜右側青色「詳情」按鈕，可通用偵測所有難度列（究極/極/上級/中級）",
        TemplateCategory.AUXILIARY,
        NormalizedRect(0.74f, 0.40f, 0.94f, 0.85f)
    ),
    MODAL_OK_BTN(
        "結算彈窗 OK 按鈕（攻略提示 / 初次過關）",
        "框選過關後中央彈窗（攻略提示、初次過關獎勵、階級上升等）的橘色 OK 按鈕",
        TemplateCategory.AUXILIARY,
        NormalizedRect(0.20f, 0.40f, 0.80f, 0.99f)
    ),
    HOME_ADVENTURE_BTN(
        "主選單「冒險」按鈕",
        "框選主選單底部中央藍色「冒險」圓形按鈕，結算返回主選單時自動點回追憶書庫",
        TemplateCategory.AUXILIARY,
        NormalizedRect(0.32f, 0.68f, 0.68f, 0.88f)
    ),
    ADVENTURE_LIBRARY_BTN(
        "冒險選單「追憶書庫」入口",
        "框選冒險選單中央「追憶書庫」文字橫幅，自動進入追憶書庫繼續農珠",
        TemplateCategory.AUXILIARY,
        NormalizedRect(0.22f, 0.34f, 0.78f, 0.60f)
    ),
    USE_GOLDEN_BELL_BTN(
        "點數不足右下角「任選鈴」按鈕",
        "只框選右下角任選鈴按鈕左半的金色鈴鐺圖示（勿框到右側動態數量，避免次數減少後失效）",
        TemplateCategory.SAFETY_GUARDRAILS,
        NormalizedRect(0.60f, 0.68f, 0.96f, 0.92f)
    ),
    GOLDEN_BELL_ZERO_PT_OPTION(
        "任選鈴「全屬性的書庫點數消耗0」選項",
        "點擊右下角任選鈴後，框選「全屬性的書庫點數消耗0」按鈕（高信心安全護欄，絕不點寶珠）",
        TemplateCategory.SAFETY_GUARDRAILS,
        NormalizedRect(0.08f, 0.18f, 0.92f, 0.82f)
    ),
    CLEAR_SUMMARY_OK_LEFT(
        "結算畫面 OK 左半部（防懸浮列遮擋）",
        "框選結算畫面底部橘色 OK 按鈕左半部，即使右下角停靠懸浮控制列也能精準點擊",
        TemplateCategory.AUXILIARY,
        NormalizedRect(0.20f, 0.86f, 0.65f, 0.99f)
    ),
    BATTLE_LABEL_ANCHOR(
        "戰鬥中錨點（左下角金幣圖示）",
        "框選戰鬥畫面底部左側金幣圖示（不受 1P SS 發光與右下懸浮列遮擋）",
        TemplateCategory.AUXILIARY,
        NormalizedRect(0.08f, 0.89f, 0.22f, 0.96f)
    ),
    EXTRA_CHANCE_GIVE_UP_BTN(
        "EX 追加關卡「放棄」按鈕",
        "框選過關後跳出「EXTRA CHANCE! 追加關卡」彈窗右側（及二次／三次確認左側）的橘色「放棄」按鈕",
        TemplateCategory.AUXILIARY,
        NormalizedRect(0.10f, 0.44f, 0.92f, 0.86f)
    ),
    EXTRA_CHANCE_FINAL_CONFIRM_BTN(
        "EX 再次確認「真的要放棄」按鈕（選配）",
        "若特殊 EX 關卡跳出不同樣式或顏色的最終放棄確認按鈕（如紅底「放棄」或「確定」），可額外框選此項",
        TemplateCategory.AUXILIARY,
        NormalizedRect(0.10f, 0.44f, 0.92f, 0.86f)
    );

    val isRequiredCore: Boolean get() = category == TemplateCategory.REQUIRED_CORE

    companion object {
        /** Backward-compatible alias for TURN_INDICATOR repurposed as the static in-battle HP-bar anchor. */
        val IN_BATTLE_ANCHOR: TemplateId = TURN_INDICATOR

        fun fromStorageKey(key: String): TemplateId? = when (key) {
            "IN_BATTLE_ANCHOR" -> TURN_INDICATOR
            else -> runCatching { valueOf(key) }.getOrNull()
        }
    }
}

enum class TapPointId(
    val labelZh: String,
    val defaultPoint: NormalizedPoint
) {
    QUEST_ROW_1("書庫第 1 列關卡", NormalizedPoint(0.50f, 0.34f)),
    QUEST_ROW_2("書庫第 2 列關卡", NormalizedPoint(0.50f, 0.50f)),
    QUEST_ROW_3("書庫第 3 列關卡", NormalizedPoint(0.50f, 0.66f)),
    DIFFICULTY_TOP_SLOT("最高難度位置（最上方）", NormalizedPoint(0.42f, 0.47f)),
    DIFFICULTY_BOTTOM_SLOT("最低難度位置（最下方）", NormalizedPoint(0.42f, 0.68f)),
    HELPER_FIRST_SLOT("第一個幫手位置", NormalizedPoint(0.40f, 0.51f))
}

data class CalibratedTemplateMetadata(
    val id: TemplateId,
    val roi: NormalizedRect,
    val sourceWidth: Int,
    val sourceHeight: Int,
    val updatedAtMs: Long
)

data class MatchResult(
    val templateId: TemplateId,
    val matched: Boolean,
    val score: Float,
    val nccScore: Float = score,
    val colorDistance: Float = 0f,
    val centerNormX: Float,
    val centerNormY: Float
)

enum class FarmState(val labelZh: String, val shortCode: String) {
    IDLE("待機", "IDLE"),
    PAUSED("已暫停", "PAUSE"),
    STOPPED("已停止", "STOP"),
    LIBRARY_LIST("追憶書庫列表", "LIST"),
    SELECT_DIFFICULTY("選擇難易度", "DIFF"),
    SELECT_MODE("選擇遊玩方式", "MODE"),
    PRE_ENTRY_GUARDRAILS("出擊前安全檢查", "GUARD"),
    SELECT_HELPER("選擇幫手", "HELP"),
    CONFIRM_DECK("確認隊伍", "DECK"),
    IN_COMBAT("戰鬥中", "FIGHT"),
    POST_QUEST_RESULTS("過關結算", "CLEAR"),
    WATCHDOG_RECOVERY("異常恢復", "RECV")
}

data class LogEntry(
    val timestampMs: Long,
    val level: String,
    val state: FarmState,
    val message: String
)

data class EngineSnapshot(
    val state: FarmState = FarmState.IDLE,
    val isRunning: Boolean = false,
    val isPaused: Boolean = false,
    val completedRuns: Int = 0,
    val skippedQuests: Int = 0,
    val estimatedOrbs: Int = 0,
    val maxRuns: Int = 0,
    val currentTurnCount: Int = 0,
    val avgClearSeconds: Float = 0f,
    val runsPerHour: Float = 0f,
    val orbsPerHour: Float = 0f,
    val blacklistedCount: Int = 0,
    val lastReason: String = "",
    val topMatches: List<MatchResult> = emptyList(),
    val lastFrameDiff: Float = 0f,
    val lastFrameTimeMs: Long = 0L
)

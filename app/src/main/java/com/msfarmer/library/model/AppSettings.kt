package com.msfarmer.library.model

enum class LibraryViewMode(val labelZh: String, val descZh: String) {
    GRID_5COL("5 欄圖示網格（推薦）", "追憶書庫一覽 5 欄圖示模式，逐欄掃描並自動略過黑名單關卡"),
    LIST_ROWS("傳統列表模式", "由上而下掃描第 1~3 列關卡橫幅")
}

enum class DifficultyRoutingMode(val labelZh: String, val descZh: String) {
    AUTO_SMART("智慧自動分流（推薦）", "未過關選最高難度一次通關；已出現「過關！」則改選最低難度省體與書庫點數"),
    HIGHEST_FIRST("固定最高難度優先", "強制選擇最上方難度"),
    LOWEST_FIRST("固定最低難度優先", "強制選擇最下方難度")
}

enum class HelperSelectionMode(val labelZh: String, val descZh: String) {
    SELF_HELPER_FIRST("優先使用自己的角色（推薦）", "點擊「使用自己的角色」分頁，徹底免除好友申請彈窗並確保強友情輸出"),
    TOP_FRIEND_SLOT("直接選擇首位好友/幫手", "直接點擊列表第一位幫手")
}

enum class CombatAimingStrategy(val labelZh: String, val descZh: String) {
    SMART_ALLY_AIM("智慧瞄準隊友（推薦）", "自動偵測場上隊友位置觸發友情技，連續 2 回合卡關自動切換循環角度"),
    FIXED_OPENING_THEN_SMART("固定開場角度＋智慧瞄準", "第 1、2 回合使用自訂角度開局，第 3 回合起自動瞄準隊友"),
    CYCLE_ANGLES("6 角度循環彈射", "依序 25°/155°/40°/140°/65°/115° 橫掃清場")
}

enum class StaminaMode(val labelZh: String, val descZh: String) {
    STOP_ON_LOW_STAMINA("體力不足時自動停止", "最安全模式，絕不消耗道具或寶珠"),
    USE_STAMINA_MIN("僅使用體力罐回復", "嚴格安全護欄：只點擊體力罐，絕不點擊寶珠回復")
}

enum class RewardSkipSpeed(val intervalMs: Long, val labelZh: String, val descZh: String) {
    TURBO_90MS(90L, "超極速結算快轉 (90ms，預設)", "每 90ms 點擊上方安全區極速跳過開蛋與結算動畫"),
    FAST_170MS(170L, "極速結算快轉 (170ms)", "每 170ms 點擊上方安全區跳過開蛋與結算動畫"),
    NORMAL_300MS(300L, "穩定結算快轉 (300ms)", "若較慢模擬器漏偵測可改用 300ms 節奏")
}

data class AppSettings(
    val libraryViewMode: LibraryViewMode = LibraryViewMode.GRID_5COL,
    val difficultyRoutingMode: DifficultyRoutingMode = DifficultyRoutingMode.AUTO_SMART,
    val helperSelectionMode: HelperSelectionMode = HelperSelectionMode.SELF_HELPER_FIRST,
    val combatAimingStrategy: CombatAimingStrategy = CombatAimingStrategy.SMART_ALLY_AIM,
    val rewardSkipSpeed: RewardSkipSpeed = RewardSkipSpeed.TURBO_90MS,
    val turn1OpeningAngleDeg: Int = 55,
    val turn2OpeningAngleDeg: Int = 125,
    val autoUseSS: Boolean = true,
    val ssMinTurn: Int = 5,
    val maxTurnsPerQuest: Int = 30,
    val maxSecondsPerQuest: Int = 360,
    val skipStar5Restricted: Boolean = true,
    val staminaMode: StaminaMode = StaminaMode.USE_STAMINA_MIN,
    val autoUseGoldenBell: Boolean = true,
    val pauseOnBoxFull: Boolean = true,
    val autoRetryNetwork: Boolean = true,
    val dateResetGuard: Boolean = true,
    val maxRuns: Int = 30,
    val orbsPerClear: Int = 1,
    val matchThreshold: Float = 0.85f,
    val tapDurationMs: Long = 75L,
    val dragDurationMs: Long = 380L
) {
    fun sanitized(): AppSettings = copy(
        turn1OpeningAngleDeg = ((turn1OpeningAngleDeg % 360) + 360) % 360,
        turn2OpeningAngleDeg = ((turn2OpeningAngleDeg % 360) + 360) % 360,
        ssMinTurn = ssMinTurn.coerceIn(1, 20),
        maxTurnsPerQuest = maxTurnsPerQuest.coerceIn(6, 50),
        maxSecondsPerQuest = maxSecondsPerQuest.coerceIn(60, 900),
        maxRuns = maxRuns.coerceIn(1, 200),
        orbsPerClear = orbsPerClear.coerceIn(1, 2),
        matchThreshold = matchThreshold.coerceIn(0.75f, 0.95f),
        tapDurationMs = tapDurationMs.coerceIn(60L, 115L),
        dragDurationMs = dragDurationMs.coerceIn(300L, 520L)
    )
}

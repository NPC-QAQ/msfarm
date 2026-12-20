package com.msfarmer.library.model

enum class LibraryViewMode(val labelZh: String, val descZh: String) {
    GRID_5COL("5 欄圖示網格（推薦）", "追憶書庫一覽 5 欄圖示模式，逐欄掃描並自動略過黑名單關卡"),
    LIST_ROWS("傳統列表模式", "由上而下掃描第 1~3 列關卡橫幅")
}

enum class DifficultyRoutingMode(val labelZh: String, val descZh: String) {
    HIGHEST_FIRST("最高難度優先（預設）", "選擇最上方難度（如究極／極）一次通關"),
    LOWEST_FIRST("最低難度優先", "選擇最下方難度省體力與書庫點數")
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
    val difficultyRoutingMode: DifficultyRoutingMode = DifficultyRoutingMode.HIGHEST_FIRST,
    val rewardSkipSpeed: RewardSkipSpeed = RewardSkipSpeed.TURBO_90MS,
    val maxTurnsPerQuest: Int = 30,
    val maxSecondsPerQuest: Int = 360,
    val staminaMode: StaminaMode = StaminaMode.USE_STAMINA_MIN,
    val autoUseGoldenBell: Boolean = true,
    val pauseOnBoxFull: Boolean = true,
    val autoRetryNetwork: Boolean = true,
    val dateResetGuard: Boolean = true,
    val maxRuns: Int = 0, // 0 = unlimited runs
    val orbsPerClear: Int = 1,
    val matchThreshold: Float = 0.85f,
    val tapDurationMs: Long = 75L,
    val dragDurationMs: Long = 380L
) {
    fun sanitized(): AppSettings = copy(
        maxTurnsPerQuest = maxTurnsPerQuest.coerceIn(6, 50),
        maxSecondsPerQuest = maxSecondsPerQuest.coerceIn(60, 900),
        maxRuns = maxRuns.coerceIn(0, 200),
        orbsPerClear = orbsPerClear.coerceIn(1, 2),
        matchThreshold = matchThreshold.coerceIn(0.75f, 0.95f),
        tapDurationMs = tapDurationMs.coerceIn(60L, 115L),
        dragDurationMs = dragDurationMs.coerceIn(300L, 520L)
    )
}

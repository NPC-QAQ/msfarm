package com.msfarmer.library.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.msfarmer.library.model.AppSettings
import com.msfarmer.library.model.CombatAimingStrategy
import com.msfarmer.library.model.DifficultyRoutingMode
import com.msfarmer.library.model.HelperSelectionMode
import com.msfarmer.library.model.LibraryViewMode
import com.msfarmer.library.model.NormalizedPoint
import com.msfarmer.library.model.RewardSkipSpeed
import com.msfarmer.library.model.StaminaMode
import com.msfarmer.library.model.TapPointId
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "ms_farmer_settings_v2")

class SettingsRepository(private val context: Context) {

    private object Keys {
        val LIBRARY_VIEW_MODE = stringPreferencesKey("library_view_mode")
        val DIFFICULTY_ROUTING = stringPreferencesKey("difficulty_routing")
        val HELPER_MODE = stringPreferencesKey("helper_mode")
        val AIM_STRATEGY = stringPreferencesKey("aim_strategy")
        val TURN1_ANGLE = intPreferencesKey("turn1_angle")
        val TURN2_ANGLE = intPreferencesKey("turn2_angle")
        val AUTO_USE_SS = booleanPreferencesKey("auto_use_ss")
        val SS_MIN_TURN = intPreferencesKey("ss_min_turn")
        val MAX_TURNS_PER_QUEST = intPreferencesKey("max_turns_per_quest")
        val MAX_SECONDS_PER_QUEST = intPreferencesKey("max_seconds_per_quest")
        val SKIP_STAR5 = booleanPreferencesKey("skip_star5")
        val STAMINA_MODE = stringPreferencesKey("stamina_mode")
        val AUTO_USE_GOLDEN_BELL = booleanPreferencesKey("auto_use_golden_bell")
        val REWARD_SKIP_SPEED = stringPreferencesKey("reward_skip_speed")
        val PAUSE_ON_BOX_FULL = booleanPreferencesKey("pause_on_box_full")
        val AUTO_RETRY_NETWORK = booleanPreferencesKey("auto_retry_network")
        val DATE_RESET_GUARD = booleanPreferencesKey("date_reset_guard")
        val MAX_RUNS = intPreferencesKey("max_runs")
        val ORBS_PER_CLEAR = intPreferencesKey("orbs_per_clear")
        val MATCH_THRESHOLD = floatPreferencesKey("match_threshold")
        val TAP_DURATION_MS = longPreferencesKey("tap_duration_ms")
        val DRAG_DURATION_MS = longPreferencesKey("drag_duration_ms")
    }

    private fun tapXKey(id: TapPointId) = floatPreferencesKey("tap_${id.name}_x")
    private fun tapYKey(id: TapPointId) = floatPreferencesKey("tap_${id.name}_y")

    val settingsFlow: Flow<AppSettings> = context.dataStore.data.map { prefs ->
        decodeSettings(prefs)
    }

    val tapPointsFlow: Flow<Map<TapPointId, NormalizedPoint>> = context.dataStore.data.map { prefs ->
        TapPointId.entries.associateWith { id ->
            val x = prefs[tapXKey(id)] ?: id.defaultPoint.x
            val y = prefs[tapYKey(id)] ?: id.defaultPoint.y
            NormalizedPoint(x, y).clamped()
        }
    }

    private fun decodeSettings(prefs: Preferences): AppSettings {
        val viewMode = prefs[Keys.LIBRARY_VIEW_MODE]
            ?.let { runCatching { LibraryViewMode.valueOf(it) }.getOrNull() }
            ?: LibraryViewMode.GRID_5COL
        val diff = prefs[Keys.DIFFICULTY_ROUTING]
            ?.let { runCatching { DifficultyRoutingMode.valueOf(it) }.getOrNull() }
            ?: DifficultyRoutingMode.AUTO_SMART
        val helper = prefs[Keys.HELPER_MODE]
            ?.let { runCatching { HelperSelectionMode.valueOf(it) }.getOrNull() }
            ?: HelperSelectionMode.SELF_HELPER_FIRST
        val aim = prefs[Keys.AIM_STRATEGY]
            ?.let { runCatching { CombatAimingStrategy.valueOf(it) }.getOrNull() }
            ?: CombatAimingStrategy.SMART_ALLY_AIM
        val stamina = prefs[Keys.STAMINA_MODE]
            ?.let { runCatching { StaminaMode.valueOf(it) }.getOrNull() }
            ?: StaminaMode.USE_STAMINA_MIN
        val rewardSkip = prefs[Keys.REWARD_SKIP_SPEED]
            ?.let { runCatching { RewardSkipSpeed.valueOf(it) }.getOrNull() }
            ?: RewardSkipSpeed.FAST_170MS

        return AppSettings(
            libraryViewMode = viewMode,
            difficultyRoutingMode = diff,
            helperSelectionMode = helper,
            combatAimingStrategy = aim,
            rewardSkipSpeed = rewardSkip,
            turn1OpeningAngleDeg = prefs[Keys.TURN1_ANGLE] ?: 55,
            turn2OpeningAngleDeg = prefs[Keys.TURN2_ANGLE] ?: 125,
            autoUseSS = prefs[Keys.AUTO_USE_SS] ?: true,
            ssMinTurn = prefs[Keys.SS_MIN_TURN] ?: 5,
            maxTurnsPerQuest = (prefs[Keys.MAX_TURNS_PER_QUEST] ?: 30).let { if (it == 12) 30 else it },
            maxSecondsPerQuest = (prefs[Keys.MAX_SECONDS_PER_QUEST] ?: 360).let { if (it == 180) 360 else it },
            skipStar5Restricted = prefs[Keys.SKIP_STAR5] ?: true,
            staminaMode = stamina,
            autoUseGoldenBell = prefs[Keys.AUTO_USE_GOLDEN_BELL] ?: true,
            pauseOnBoxFull = prefs[Keys.PAUSE_ON_BOX_FULL] ?: true,
            autoRetryNetwork = prefs[Keys.AUTO_RETRY_NETWORK] ?: true,
            dateResetGuard = prefs[Keys.DATE_RESET_GUARD] ?: true,
            maxRuns = prefs[Keys.MAX_RUNS] ?: 30,
            orbsPerClear = prefs[Keys.ORBS_PER_CLEAR] ?: 1,
            matchThreshold = prefs[Keys.MATCH_THRESHOLD] ?: 0.85f,
            tapDurationMs = prefs[Keys.TAP_DURATION_MS] ?: 105L,
            dragDurationMs = prefs[Keys.DRAG_DURATION_MS] ?: 410L
        ).sanitized()
    }

    suspend fun updateSettings(transform: (AppSettings) -> AppSettings) {
        context.dataStore.edit { prefs ->
            val next = transform(decodeSettings(prefs)).sanitized()
            prefs[Keys.LIBRARY_VIEW_MODE] = next.libraryViewMode.name
            prefs[Keys.DIFFICULTY_ROUTING] = next.difficultyRoutingMode.name
            prefs[Keys.HELPER_MODE] = next.helperSelectionMode.name
            prefs[Keys.AIM_STRATEGY] = next.combatAimingStrategy.name
            prefs[Keys.TURN1_ANGLE] = next.turn1OpeningAngleDeg
            prefs[Keys.TURN2_ANGLE] = next.turn2OpeningAngleDeg
            prefs[Keys.AUTO_USE_SS] = next.autoUseSS
            prefs[Keys.SS_MIN_TURN] = next.ssMinTurn
            prefs[Keys.MAX_TURNS_PER_QUEST] = next.maxTurnsPerQuest
            prefs[Keys.MAX_SECONDS_PER_QUEST] = next.maxSecondsPerQuest
            prefs[Keys.SKIP_STAR5] = next.skipStar5Restricted
            prefs[Keys.STAMINA_MODE] = next.staminaMode.name
            prefs[Keys.AUTO_USE_GOLDEN_BELL] = next.autoUseGoldenBell
            prefs[Keys.REWARD_SKIP_SPEED] = next.rewardSkipSpeed.name
            prefs[Keys.PAUSE_ON_BOX_FULL] = next.pauseOnBoxFull
            prefs[Keys.AUTO_RETRY_NETWORK] = next.autoRetryNetwork
            prefs[Keys.DATE_RESET_GUARD] = next.dateResetGuard
            prefs[Keys.MAX_RUNS] = next.maxRuns
            prefs[Keys.ORBS_PER_CLEAR] = next.orbsPerClear
            prefs[Keys.MATCH_THRESHOLD] = next.matchThreshold
            prefs[Keys.TAP_DURATION_MS] = next.tapDurationMs
            prefs[Keys.DRAG_DURATION_MS] = next.dragDurationMs
        }
    }

    suspend fun replaceSettings(settings: AppSettings) {
        updateSettings { settings }
    }

    suspend fun saveTapPoint(id: TapPointId, point: NormalizedPoint) {
        val clamped = point.clamped()
        context.dataStore.edit { prefs ->
            prefs[tapXKey(id)] = clamped.x
            prefs[tapYKey(id)] = clamped.y
        }
    }

    suspend fun replaceTapPoints(points: Map<TapPointId, NormalizedPoint>) {
        context.dataStore.edit { prefs ->
            for ((id, pt) in points) {
                val c = pt.clamped()
                prefs[tapXKey(id)] = c.x
                prefs[tapYKey(id)] = c.y
            }
        }
    }

    suspend fun resetTapPoints() {
        context.dataStore.edit { prefs ->
            TapPointId.entries.forEach { id ->
                prefs.remove(tapXKey(id))
                prefs.remove(tapYKey(id))
            }
        }
    }
}

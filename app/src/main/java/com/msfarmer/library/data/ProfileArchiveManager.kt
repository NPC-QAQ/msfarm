package com.msfarmer.library.data

import com.msfarmer.library.model.AppSettings
import com.msfarmer.library.model.CalibratedTemplateMetadata
import com.msfarmer.library.model.CombatAimingStrategy
import com.msfarmer.library.model.DifficultyRoutingMode
import com.msfarmer.library.model.HelperSelectionMode
import com.msfarmer.library.model.LibraryViewMode
import com.msfarmer.library.model.NormalizedPoint
import com.msfarmer.library.model.NormalizedRect
import com.msfarmer.library.model.RewardSkipSpeed
import com.msfarmer.library.model.StaminaMode
import com.msfarmer.library.model.TapPointId
import com.msfarmer.library.model.TemplateId
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

data class ProfileBundle(
    val profileName: String,
    val settings: AppSettings,
    val tapPoints: Map<TapPointId, NormalizedPoint>,
    val templateMetadata: Map<TemplateId, CalibratedTemplateMetadata>,
    val templatePngBytes: Map<TemplateId, ByteArray>
)

/**
 * Pure-JVM .zip profile archive serializer for multi-device portability
 * (e.g. Emulator_720p.zip <-> Phone_1080p.zip).
 * Contains profile.json + templates/<TEMPLATE_ID>.png.
 */
object ProfileArchiveManager {

    private const val PROFILE_JSON_ENTRY = "profile.json"
    private const val TEMPLATES_PREFIX = "templates/"

    fun exportToZip(bundle: ProfileBundle, outputStream: OutputStream) {
        ZipOutputStream(outputStream).use { zos ->
            val jsonBytes = encodeProfileJson(bundle).toByteArray(StandardCharsets.UTF_8)
            zos.putNextEntry(ZipEntry(PROFILE_JSON_ENTRY))
            zos.write(jsonBytes)
            zos.closeEntry()

            for ((id, pngBytes) in bundle.templatePngBytes) {
                zos.putNextEntry(ZipEntry("$TEMPLATES_PREFIX${id.name}.png"))
                zos.write(pngBytes)
                zos.closeEntry()
            }
        }
    }

    fun importFromZip(inputStream: InputStream): ProfileBundle {
        var profileJsonText: String? = null
        val pngMap = mutableMapOf<TemplateId, ByteArray>()

        ZipInputStream(inputStream).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                if (!entry.isDirectory) {
                    val bytes = readEntryBytes(zis)
                    when {
                        entry.name == PROFILE_JSON_ENTRY -> {
                            profileJsonText = String(bytes, StandardCharsets.UTF_8)
                        }
                        entry.name.startsWith(TEMPLATES_PREFIX) && entry.name.endsWith(".png") -> {
                            val idName = entry.name
                                .removePrefix(TEMPLATES_PREFIX)
                                .removeSuffix(".png")
                            val tid = TemplateId.fromStorageKey(idName)
                            if (tid != null) {
                                pngMap[tid] = bytes
                            }
                        }
                    }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }

        val jsonText = profileJsonText
            ?: throw IllegalArgumentException("無效的設定檔封裝：缺少 profile.json")

        return decodeProfileJson(jsonText, pngMap)
    }

    private fun readEntryBytes(zis: ZipInputStream): ByteArray {
        val baos = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var read = zis.read(buf)
        while (read > 0) {
            baos.write(buf, 0, read)
            read = zis.read(buf)
        }
        return baos.toByteArray()
    }

    internal fun encodeProfileJson(bundle: ProfileBundle): String {
        val root = JSONObject()
        root.put("schemaVersion", 2)
        root.put("profileName", bundle.profileName)

        val s = bundle.settings.sanitized()
        val settingsObj = JSONObject().apply {
            put("libraryViewMode", s.libraryViewMode.name)
            put("difficultyRoutingMode", s.difficultyRoutingMode.name)
            put("helperSelectionMode", s.helperSelectionMode.name)
            put("combatAimingStrategy", s.combatAimingStrategy.name)
            put("rewardSkipSpeed", s.rewardSkipSpeed.name)
            put("turn1OpeningAngleDeg", s.turn1OpeningAngleDeg)
            put("turn2OpeningAngleDeg", s.turn2OpeningAngleDeg)
            put("autoUseSS", s.autoUseSS)
            put("ssMinTurn", s.ssMinTurn)
            put("maxTurnsPerQuest", s.maxTurnsPerQuest)
            put("maxSecondsPerQuest", s.maxSecondsPerQuest)
            put("skipStar5Restricted", s.skipStar5Restricted)
            put("staminaMode", s.staminaMode.name)
            put("autoUseGoldenBell", s.autoUseGoldenBell)
            put("pauseOnBoxFull", s.pauseOnBoxFull)
            put("autoRetryNetwork", s.autoRetryNetwork)
            put("dateResetGuard", s.dateResetGuard)
            put("maxRuns", s.maxRuns)
            put("orbsPerClear", s.orbsPerClear)
            put("matchThreshold", s.matchThreshold.toDouble())
            put("tapDurationMs", s.tapDurationMs)
            put("dragDurationMs", s.dragDurationMs)
        }
        root.put("settings", settingsObj)

        val tapsObj = JSONObject()
        for ((id, pt) in bundle.tapPoints) {
            tapsObj.put(id.name, JSONObject().apply {
                put("x", pt.x.toDouble())
                put("y", pt.y.toDouble())
            })
        }
        root.put("tapPoints", tapsObj)

        val tplsObj = JSONObject()
        for ((id, meta) in bundle.templateMetadata) {
            tplsObj.put(id.name, JSONObject().apply {
                put("left", meta.roi.left.toDouble())
                put("top", meta.roi.top.toDouble())
                put("right", meta.roi.right.toDouble())
                put("bottom", meta.roi.bottom.toDouble())
                put("sourceWidth", meta.sourceWidth)
                put("sourceHeight", meta.sourceHeight)
                put("updatedAtMs", meta.updatedAtMs)
            })
        }
        root.put("templates", tplsObj)
        return root.toString(2)
    }

    internal fun decodeProfileJson(
        jsonText: String,
        pngMap: Map<TemplateId, ByteArray>
    ): ProfileBundle {
        val root = JSONObject(jsonText)
        val profileName = root.optString("profileName", "ImportedProfile")

        val sObj = root.optJSONObject("settings") ?: JSONObject()
        val settings = AppSettings(
            libraryViewMode = sObj.optString("libraryViewMode")
                .let { runCatching { LibraryViewMode.valueOf(it) }.getOrNull() }
                ?: LibraryViewMode.GRID_5COL,
            difficultyRoutingMode = sObj.optString("difficultyRoutingMode")
                .let { runCatching { DifficultyRoutingMode.valueOf(it) }.getOrNull() }
                ?: DifficultyRoutingMode.AUTO_SMART,
            helperSelectionMode = sObj.optString("helperSelectionMode")
                .let { runCatching { HelperSelectionMode.valueOf(it) }.getOrNull() }
                ?: HelperSelectionMode.SELF_HELPER_FIRST,
            combatAimingStrategy = sObj.optString("combatAimingStrategy")
                .let { runCatching { CombatAimingStrategy.valueOf(it) }.getOrNull() }
                ?: CombatAimingStrategy.SMART_ALLY_AIM,
            rewardSkipSpeed = sObj.optString("rewardSkipSpeed")
                .let { runCatching { RewardSkipSpeed.valueOf(it) }.getOrNull() }
                ?: RewardSkipSpeed.FAST_170MS,
            turn1OpeningAngleDeg = sObj.optInt("turn1OpeningAngleDeg", 55),
            turn2OpeningAngleDeg = sObj.optInt("turn2OpeningAngleDeg", 125),
            autoUseSS = sObj.optBoolean("autoUseSS", true),
            ssMinTurn = sObj.optInt("ssMinTurn", 5),
            maxTurnsPerQuest = sObj.optInt("maxTurnsPerQuest", 30),
            maxSecondsPerQuest = sObj.optInt("maxSecondsPerQuest", 360),
            skipStar5Restricted = sObj.optBoolean("skipStar5Restricted", true),
            staminaMode = sObj.optString("staminaMode")
                .let { runCatching { StaminaMode.valueOf(it) }.getOrNull() }
                ?: StaminaMode.USE_STAMINA_MIN,
            autoUseGoldenBell = sObj.optBoolean("autoUseGoldenBell", true),
            pauseOnBoxFull = sObj.optBoolean("pauseOnBoxFull", true),
            autoRetryNetwork = sObj.optBoolean("autoRetryNetwork", true),
            dateResetGuard = sObj.optBoolean("dateResetGuard", true),
            maxRuns = sObj.optInt("maxRuns", 30),
            orbsPerClear = sObj.optInt("orbsPerClear", 1),
            matchThreshold = sObj.optDouble("matchThreshold", 0.85).toFloat(),
            tapDurationMs = sObj.optLong("tapDurationMs", 105L),
            dragDurationMs = sObj.optLong("dragDurationMs", 410L)
        ).sanitized()

        val tapPoints = mutableMapOf<TapPointId, NormalizedPoint>()
        val tapsObj = root.optJSONObject("tapPoints")
        for (id in TapPointId.entries) {
            val ptObj = tapsObj?.optJSONObject(id.name)
            tapPoints[id] = if (ptObj != null) {
                NormalizedPoint(
                    x = ptObj.optDouble("x", id.defaultPoint.x.toDouble()).toFloat(),
                    y = ptObj.optDouble("y", id.defaultPoint.y.toDouble()).toFloat()
                ).clamped()
            } else {
                id.defaultPoint
            }
        }

        val tplMeta = mutableMapOf<TemplateId, CalibratedTemplateMetadata>()
        val tplsObj = root.optJSONObject("templates")
        for (id in TemplateId.entries) {
            val mObj = (tplsObj?.optJSONObject(id.name)
                ?: if (id == TemplateId.IN_BATTLE_ANCHOR) tplsObj?.optJSONObject("IN_BATTLE_ANCHOR") else null)
                ?: continue
            if (!pngMap.containsKey(id)) continue
            val roi = NormalizedRect(
                left = mObj.optDouble("left", 0.0).toFloat(),
                top = mObj.optDouble("top", 0.0).toFloat(),
                right = mObj.optDouble("right", 0.0).toFloat(),
                bottom = mObj.optDouble("bottom", 0.0).toFloat()
            )
            if (!roi.isValid()) continue
            tplMeta[id] = CalibratedTemplateMetadata(
                id = id,
                roi = roi,
                sourceWidth = mObj.optInt("sourceWidth", 1080).coerceAtLeast(1),
                sourceHeight = mObj.optInt("sourceHeight", 1920).coerceAtLeast(1),
                updatedAtMs = mObj.optLong("updatedAtMs", System.currentTimeMillis())
            )
        }

        return ProfileBundle(
            profileName = profileName,
            settings = settings,
            tapPoints = tapPoints,
            templateMetadata = tplMeta,
            templatePngBytes = pngMap.filterKeys { tplMeta.containsKey(it) }
        )
    }
}

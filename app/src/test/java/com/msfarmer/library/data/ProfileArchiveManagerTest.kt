package com.msfarmer.library.data

import com.msfarmer.library.model.AppSettings
import com.msfarmer.library.model.CalibratedTemplateMetadata
import com.msfarmer.library.model.DifficultyRoutingMode
import com.msfarmer.library.model.NormalizedPoint
import com.msfarmer.library.model.NormalizedRect
import com.msfarmer.library.model.StaminaMode
import com.msfarmer.library.model.TapPointId
import com.msfarmer.library.model.TemplateId
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class ProfileArchiveManagerTest {

    @Test
    fun zipExportImportRoundTripPreservesSettingsTapPointsMetadataAndPngBytes() {
        val originalSettings = AppSettings(
            difficultyRoutingMode = DifficultyRoutingMode.LOWEST_FIRST,
            maxTurnsPerQuest = 15,
            maxSecondsPerQuest = 210,
            staminaMode = StaminaMode.USE_STAMINA_MIN,
            pauseOnBoxFull = true,
            autoRetryNetwork = true,
            dateResetGuard = true,
            maxRuns = 45,
            orbsPerClear = 2,
            matchThreshold = 0.87f,
            tapDurationMs = 100L,
            dragDurationMs = 480L
        )

        val tapPoints = TapPointId.entries.associateWith { id ->
            if (id == TapPointId.QUEST_ROW_1) NormalizedPoint(0.48f, 0.33f) else id.defaultPoint
        }

        val fakePng1 = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1, 2, 3, 4, 5)
        val fakePng2 = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 9, 8, 7, 6)

        val metadata = mapOf(
            TemplateId.LIBRARY_HEADER to CalibratedTemplateMetadata(
                id = TemplateId.LIBRARY_HEADER,
                roi = NormalizedRect(0.10f, 0.05f, 0.90f, 0.16f),
                sourceWidth = 720,
                sourceHeight = 1280,
                updatedAtMs = 1700000000000L
            ),
            TemplateId.START_QUEST_BTN to CalibratedTemplateMetadata(
                id = TemplateId.START_QUEST_BTN,
                roi = NormalizedRect(0.30f, 0.72f, 0.70f, 0.86f),
                sourceWidth = 720,
                sourceHeight = 1280,
                updatedAtMs = 1700000005000L
            )
        )

        val originalBundle = ProfileBundle(
            profileName = "Emulator_720p",
            settings = originalSettings,
            tapPoints = tapPoints,
            templateMetadata = metadata,
            templatePngBytes = mapOf(
                TemplateId.LIBRARY_HEADER to fakePng1,
                TemplateId.START_QUEST_BTN to fakePng2
            )
        )

        val baos = ByteArrayOutputStream()
        ProfileArchiveManager.exportToZip(originalBundle, baos)
        val imported = ProfileArchiveManager.importFromZip(ByteArrayInputStream(baos.toByteArray()))

        assertEquals("Emulator_720p", imported.profileName)
        assertEquals(originalSettings, imported.settings)
        assertEquals(0.48f, imported.tapPoints[TapPointId.QUEST_ROW_1]!!.x, 0.0001f)
        assertEquals(0.33f, imported.tapPoints[TapPointId.QUEST_ROW_1]!!.y, 0.0001f)
        assertEquals(2, imported.templateMetadata.size)
        assertEquals(
            0.72f,
            imported.templateMetadata[TemplateId.START_QUEST_BTN]!!.roi.top,
            0.0001f
        )
        assertArrayEquals(fakePng1, imported.templatePngBytes[TemplateId.LIBRARY_HEADER])
        assertArrayEquals(fakePng2, imported.templatePngBytes[TemplateId.START_QUEST_BTN])
    }

    @Test
    fun legacyProfileJsonWithRemovedKeysDecodesGracefully() {
        val legacyJson = """
            {
              "schemaVersion": 2,
              "profileName": "LegacyProfile",
              "settings": {
                "difficultyRoutingMode": "AUTO_SMART",
                "helperSelectionMode": "SELF_HELPER_FIRST",
                "combatAimingStrategy": "FIXED_OPENING_THEN_SMART",
                "turn1OpeningAngleDeg": 62,
                "turn2OpeningAngleDeg": 138,
                "autoUseSS": true,
                "ssMinTurn": 6,
                "skipStar5Restricted": true,
                "maxRuns": 50
              },
              "tapPoints": {},
              "templates": {}
            }
        """.trimIndent()
        val decoded = ProfileArchiveManager.decodeProfileJson(legacyJson, emptyMap())
        assertEquals("LegacyProfile", decoded.profileName)
        assertEquals(DifficultyRoutingMode.HIGHEST_FIRST, decoded.settings.difficultyRoutingMode)
        assertEquals(50, decoded.settings.maxRuns)
    }

    @Test
    fun requiredCoreTemplatesCountIsSixAndAllAreBundled() {
        val requiredCore = TemplateId.entries.filter { it.isRequiredCore }
        assertEquals(6, requiredCore.size)
        for (id in requiredCore) {
            assertEquals(true, id in TemplateRepository.BUNDLED_TEMPLATE_IDS)
        }
    }
}

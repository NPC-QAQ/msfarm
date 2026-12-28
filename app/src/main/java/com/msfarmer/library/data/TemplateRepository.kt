package com.msfarmer.library.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.msfarmer.library.model.CalibratedTemplateMetadata
import com.msfarmer.library.model.NormalizedRect
import com.msfarmer.library.model.TemplateId
import com.msfarmer.library.vision.RgbImage
import com.msfarmer.library.vision.VisionTemplate
import com.msfarmer.library.vision.toRgbImage
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

class TemplateRepository(context: Context) {

    private val appContext = context.applicationContext
    private val templatesDir = File(context.filesDir, "templates").apply { mkdirs() }
    private val metadataFile = File(templatesDir, "metadata.json")

    private val _metadata = MutableStateFlow<Map<TemplateId, CalibratedTemplateMetadata>>(emptyMap())
    val metadataFlow: StateFlow<Map<TemplateId, CalibratedTemplateMetadata>> = _metadata.asStateFlow()

    private val imageCache = mutableMapOf<TemplateId, RgbImage>()

    init {
        reloadAll()
    }

    fun templatePngFile(id: TemplateId): File = File(templatesDir, "${id.name}.png")

    @Synchronized
    fun reloadAll() {
        val loaded = mutableMapOf<TemplateId, CalibratedTemplateMetadata>()
        imageCache.clear()
        var storedBundledVersion = 0
        var storedApkUpdateTimeMs = 0L
        if (metadataFile.exists()) {
            runCatching {
                val root = JSONObject(metadataFile.readText())
                storedBundledVersion = root.optInt(META_KEY_BUNDLED_VERSION, 0)
                storedApkUpdateTimeMs = root.optLong(META_KEY_APK_UPDATE_TIME, 0L)
                for (id in TemplateId.entries) {
                    val obj = (root.optJSONObject(id.name)
                        ?: if (id == TemplateId.IN_BATTLE_ANCHOR) root.optJSONObject("IN_BATTLE_ANCHOR") else null)
                        ?: continue
                    val png = templatePngFile(id)
                    if (!png.exists()) continue
                    val roi = NormalizedRect(
                        left = obj.optDouble("left", 0.0).toFloat(),
                        top = obj.optDouble("top", 0.0).toFloat(),
                        right = obj.optDouble("right", 0.0).toFloat(),
                        bottom = obj.optDouble("bottom", 0.0).toFloat()
                    )
                    if (!roi.isValid()) continue
                    loaded[id] = CalibratedTemplateMetadata(
                        id = id,
                        roi = roi,
                        sourceWidth = obj.optInt("sourceWidth", 1080).coerceAtLeast(1),
                        sourceHeight = obj.optInt("sourceHeight", 1920).coerceAtLeast(1),
                        updatedAtMs = obj.optLong("updatedAtMs", png.lastModified())
                    )
                }
            }
        }
        val currentApkUpdateTimeMs = queryApkLastUpdateTimeMs()
        val forceRefreshBundled = storedBundledVersion < BUNDLED_ASSET_VERSION ||
            (currentApkUpdateTimeMs > 0L && currentApkUpdateTimeMs > storedApkUpdateTimeMs)
        var seeded = false
        for ((id, roi) in BUNDLED_DEFAULT_TEMPLATES) {
            if (forceRefreshBundled || id !in loaded) {
                if (seedBundledTemplate(loaded, id, roi)) {
                    seeded = true
                }
            }
        }
        if (seeded || forceRefreshBundled) {
            persistMetadata(loaded, currentApkUpdateTimeMs)
        }
        _metadata.value = loaded
    }

    private fun queryApkLastUpdateTimeMs(): Long = runCatching {
        @Suppress("DEPRECATION")
        appContext.packageManager.getPackageInfo(appContext.packageName, 0).lastUpdateTime
    }.getOrDefault(0L)

    private fun seedBundledTemplate(
        loaded: MutableMap<TemplateId, CalibratedTemplateMetadata>,
        id: TemplateId,
        roi: NormalizedRect
    ): Boolean = runCatching {
        val pngBytes = appContext.assets.open("default_templates/${id.name}.png").use { it.readBytes() }
        if (pngBytes.isEmpty()) return false
        templatePngFile(id).writeBytes(pngBytes)
        loaded[id] = CalibratedTemplateMetadata(
            id = id,
            roi = roi,
            sourceWidth = 540,
            sourceHeight = 960,
            updatedAtMs = System.currentTimeMillis()
        )
        true
    }.getOrDefault(false)

    companion object {
        const val BUNDLED_ASSET_VERSION = 7
        private const val META_KEY_BUNDLED_VERSION = "_bundledAssetVersion"
        private const val META_KEY_APK_UPDATE_TIME = "_bundledApkUpdateTimeMs"

        private val BUNDLED_DEFAULT_TEMPLATES: List<Pair<TemplateId, NormalizedRect>> = listOf(
            // Core navigation & battle templates (8)
            TemplateId.LIBRARY_HEADER to NormalizedRect(0.1630f, 0.1250f, 0.3889f, 0.1688f),
            TemplateId.SOLO_PLAY_BTN to NormalizedRect(0.1074f, 0.4375f, 0.4370f, 0.6271f),
            TemplateId.HELPER_SCREEN_HEADER to NormalizedRect(0.1630f, 0.1250f, 0.4148f, 0.1688f),
            TemplateId.START_QUEST_BTN to NormalizedRect(0.3852f, 0.7865f, 0.6148f, 0.8385f),
            TemplateId.TURN_INDICATOR to NormalizedRect(0.0222f, 0.7448f, 0.1481f, 0.7740f),
            TemplateId.RESULT_OK_BTN to NormalizedRect(0.3481f, 0.9344f, 0.6519f, 0.9865f),
            TemplateId.BATTLE_MENU_BTN to NormalizedRect(0.9000f, 0.8917f, 0.9852f, 0.9396f),
            TemplateId.DIFFICULTY_DETAIL_BTN to NormalizedRect(0.7870f, 0.4427f, 0.8981f, 0.5052f),
            // Auxiliary, recovery & safety guardrail templates (21)
            TemplateId.MODAL_OK_BTN to NormalizedRect(0.3796f, 0.6083f, 0.6204f, 0.6531f),
            TemplateId.HOME_ADVENTURE_BTN to NormalizedRect(0.4111f, 0.7604f, 0.5889f, 0.8229f),
            TemplateId.ADVENTURE_LIBRARY_BTN to NormalizedRect(0.3778f, 0.4542f, 0.6222f, 0.4875f),
            TemplateId.CLEAR_SUMMARY_OK_LEFT to NormalizedRect(0.3481f, 0.9396f, 0.5259f, 0.9833f),
            TemplateId.BATTLE_LABEL_ANCHOR to NormalizedRect(0.1204f, 0.9094f, 0.1833f, 0.9469f),
            TemplateId.EXTRA_CHANCE_GIVE_UP_BTN to NormalizedRect(0.5685f, 0.6010f, 0.8074f, 0.6448f),
            TemplateId.BOX_FULL_POPUP to NormalizedRect(0.3481f, 0.3812f, 0.6519f, 0.4229f),
            TemplateId.LOW_STAMINA_POPUP to NormalizedRect(0.3759f, 0.3635f, 0.6241f, 0.4052f),
            TemplateId.USE_STAMINA_MIN_BTN to NormalizedRect(0.3426f, 0.6854f, 0.6389f, 0.7542f),
            TemplateId.CONFIRM_YES_BTN to NormalizedRect(0.2722f, 0.5917f, 0.3500f, 0.6229f),
            TemplateId.CLEAR_BANNER to NormalizedRect(0.5259f, 0.3646f, 0.9519f, 0.4250f),
            TemplateId.RETIRE_QUEST_BTN to NormalizedRect(0.0593f, 0.7479f, 0.3296f, 0.7979f),
            TemplateId.CLEARED_STAMP to NormalizedRect(0.0519f, 0.4177f, 0.1815f, 0.4427f),
            TemplateId.GOLDEN_BELL_ZERO_PT_OPTION to NormalizedRect(0.0852f, 0.4635f, 0.9000f, 0.5052f),
            TemplateId.MIRACLE_CAN_POPUP to NormalizedRect(0.3630f, 0.3438f, 0.6407f, 0.4708f),
            TemplateId.CONTINUE_POPUP to NormalizedRect(0.2889f, 0.3583f, 0.7000f, 0.4062f),
            TemplateId.CONTINUE_CAN_POPUP to NormalizedRect(0.3407f, 0.3125f, 0.6593f, 0.3646f),
            TemplateId.STAGE_TIP_POPUP to NormalizedRect(0.2852f, 0.2875f, 0.7222f, 0.3313f),
            TemplateId.INSUFFICIENT_POINTS_POPUP to NormalizedRect(0.3111f, 0.2146f, 0.6889f, 0.2646f),
            TemplateId.USE_GOLDEN_BELL_BTN to NormalizedRect(0.7444f, 0.8406f, 0.8333f, 0.8948f),
            TemplateId.EXTRA_CHANCE_FINAL_CONFIRM_BTN to NormalizedRect(0.2519f, 0.6333f, 0.3741f, 0.6656f)
        )

        val BUNDLED_TEMPLATE_IDS: Set<TemplateId> = BUNDLED_DEFAULT_TEMPLATES.map { it.first }.toSet()
    }

    @Synchronized
    fun saveTemplate(
        id: TemplateId,
        croppedBitmap: Bitmap,
        roi: NormalizedRect,
        sourceWidth: Int,
        sourceHeight: Int
    ): CalibratedTemplateMetadata {
        val png = templatePngFile(id)
        FileOutputStream(png).use { out ->
            croppedBitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
        val meta = CalibratedTemplateMetadata(
            id = id,
            roi = roi,
            sourceWidth = sourceWidth.coerceAtLeast(1),
            sourceHeight = sourceHeight.coerceAtLeast(1),
            updatedAtMs = System.currentTimeMillis()
        )
        imageCache[id] = croppedBitmap.toRgbImage()
        val updated = _metadata.value.toMutableMap().apply { put(id, meta) }
        _metadata.value = updated
        persistMetadata(updated)
        return meta
    }

    @Synchronized
    fun deleteTemplate(id: TemplateId) {
        templatePngFile(id).delete()
        imageCache.remove(id)
        val updated = _metadata.value.toMutableMap().apply { remove(id) }
        _metadata.value = updated
        persistMetadata(updated)
    }

    fun loadThumbnail(id: TemplateId): Bitmap? {
        val png = templatePngFile(id)
        if (!png.exists()) return null
        return runCatching { BitmapFactory.decodeFile(png.absolutePath) }.getOrNull()
    }

    @Synchronized
    fun getVisionTemplate(id: TemplateId): VisionTemplate? {
        val meta = _metadata.value[id] ?: return null
        val cached = imageCache[id]
        val img = cached ?: run {
            val bmp = loadThumbnail(id) ?: return null
            val converted = bmp.toRgbImage()
            bmp.recycle()
            imageCache[id] = converted
            converted
        }
        return VisionTemplate(
            id = id,
            image = img,
            roi = meta.roi,
            sourceWidth = meta.sourceWidth,
            sourceHeight = meta.sourceHeight
        )
    }

    fun getAllVisionTemplates(): Map<TemplateId, VisionTemplate> {
        val result = mutableMapOf<TemplateId, VisionTemplate>()
        for (id in _metadata.value.keys) {
            getVisionTemplate(id)?.let { result[id] = it }
        }
        return result
    }

    fun missingRequiredTemplates(): List<TemplateId> =
        TemplateId.entries.filter { it.isRequiredCore && !_metadata.value.containsKey(it) }

    @Synchronized
    fun exportTemplatePngBytes(): Map<TemplateId, ByteArray> {
        val out = mutableMapOf<TemplateId, ByteArray>()
        for (id in _metadata.value.keys) {
            val f = templatePngFile(id)
            if (f.exists()) {
                out[id] = f.readBytes()
            }
        }
        return out
    }

    @Synchronized
    fun replaceAllFromProfile(
        metadata: Map<TemplateId, CalibratedTemplateMetadata>,
        pngBytes: Map<TemplateId, ByteArray>
    ) {
        for (id in TemplateId.entries) {
            val bytes = pngBytes[id]
            val meta = metadata[id]
            val f = templatePngFile(id)
            if (bytes != null && meta != null) {
                f.writeBytes(bytes)
            } else {
                f.delete()
            }
        }
        imageCache.clear()
        val validMeta = metadata.filterKeys { pngBytes.containsKey(it) }
        _metadata.value = validMeta
        persistMetadata(validMeta)
    }

    private fun persistMetadata(
        map: Map<TemplateId, CalibratedTemplateMetadata>,
        apkUpdateTimeMs: Long = queryApkLastUpdateTimeMs()
    ) {
        val root = JSONObject()
        root.put(META_KEY_BUNDLED_VERSION, BUNDLED_ASSET_VERSION)
        root.put(META_KEY_APK_UPDATE_TIME, apkUpdateTimeMs)
        for ((id, meta) in map) {
            val obj = JSONObject()
            obj.put("left", meta.roi.left.toDouble())
            obj.put("top", meta.roi.top.toDouble())
            obj.put("right", meta.roi.right.toDouble())
            obj.put("bottom", meta.roi.bottom.toDouble())
            obj.put("sourceWidth", meta.sourceWidth)
            obj.put("sourceHeight", meta.sourceHeight)
            obj.put("updatedAtMs", meta.updatedAtMs)
            root.put(id.name, obj)
        }
        metadataFile.writeText(root.toString(2))
    }
}

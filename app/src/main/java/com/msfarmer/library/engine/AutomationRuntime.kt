package com.msfarmer.library.engine

import android.content.Context
import android.net.Uri
import com.msfarmer.library.accessibility.AutoFarmAccessibilityService
import com.msfarmer.library.capture.ScreenCaptureManager
import com.msfarmer.library.data.LogRepository
import com.msfarmer.library.data.ProfileArchiveManager
import com.msfarmer.library.data.ProfileBundle
import com.msfarmer.library.data.SettingsRepository
import com.msfarmer.library.data.TemplateRepository
import com.msfarmer.library.model.AppSettings
import com.msfarmer.library.model.FarmState
import com.msfarmer.library.model.MatchResult
import com.msfarmer.library.model.NormalizedPoint
import com.msfarmer.library.model.TapPointId
import com.msfarmer.library.model.TemplateId
import com.msfarmer.library.ui.NotificationHelper
import com.msfarmer.library.vision.CombatVision
import com.msfarmer.library.vision.ShotSnapshotRecorder
import com.msfarmer.library.vision.VisionEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class AutomationRuntime private constructor(private val appContext: Context) {

    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val settingsRepository = SettingsRepository(appContext)
    val templateRepository = TemplateRepository(appContext)
    val logRepository = LogRepository()
    val screenCaptureManager = ScreenCaptureManager(appContext)
    val visionEngine = VisionEngine()
    val combatVision = CombatVision()
    val shotSnapshotRecorder = ShotSnapshotRecorder(appContext.getExternalFilesDir("shot_debug"))

    private val _currentSettings = MutableStateFlow(AppSettings())
    val currentSettings: StateFlow<AppSettings> = _currentSettings.asStateFlow()

    private val _currentTapPoints = MutableStateFlow(
        TapPointId.entries.associateWith { it.defaultPoint }
    )
    val currentTapPoints: StateFlow<Map<TapPointId, NormalizedPoint>> = _currentTapPoints.asStateFlow()

    val automationEngine = AutomationEngine(
        frameProvider = { screenCaptureManager.captureLatestRgbImage() },
        templatesProvider = { templateRepository.getAllVisionTemplates() },
        settingsProvider = { _currentSettings.value },
        tapPointsProvider = { _currentTapPoints.value },
        gestureDispatcherProvider = { AutoFarmAccessibilityService.instance },
        frameMatcher = DefaultFrameMatcher(visionEngine),
        logRepository = logRepository,
        combatVision = combatVision,
        onAlert = { title, message ->
            NotificationHelper.postAlertNotification(appContext, title, message)
        },
        saveShotSnapshots = true,
        onSaveShotSnapshot = { frame, meta ->
            shotSnapshotRecorder.save(frame, meta)
        }
    )

    init {
        NotificationHelper.ensureChannels(appContext)
        scope.launch {
            settingsRepository.settingsFlow.collect { _currentSettings.value = it }
        }
        scope.launch {
            settingsRepository.tapPointsFlow.collect { _currentTapPoints.value = it }
        }
    }

    fun startAutomation(): Result<Unit> {
        if (!screenCaptureManager.isActive.value) {
            return Result.failure(IllegalStateException("請先開啟螢幕擷取權限"))
        }
        if (AutoFarmAccessibilityService.instance == null) {
            return Result.failure(IllegalStateException("請先開啟無障礙手勢服務"))
        }
        val missing = templateRepository.missingRequiredTemplates()
        if (missing.isNotEmpty()) {
            val names = missing.joinToString("、") { it.labelZh }
            return Result.failure(IllegalStateException("尚有必要核心模板未擷取：$names"))
        }
        automationEngine.start(scope)
        return Result.success(Unit)
    }

    fun pauseAutomation(reason: String = "使用者暫停") {
        automationEngine.pause(reason)
    }

    fun resumeAutomation() {
        automationEngine.resume()
    }

    fun stopAutomation(reason: String = "使用者停止") {
        automationEngine.stop(reason)
    }

    fun toggleBellSprint(): Boolean = automationEngine.toggleBellSprint()

    fun testMatchNow(id: TemplateId): MatchResult? {
        val frame = screenCaptureManager.captureLatestRgbImage() ?: return null
        val tpl = templateRepository.getVisionTemplate(id) ?: return null
        val prepared = visionEngine.prepareFrame(frame)
        val result = visionEngine.matchTemplate(prepared, tpl, _currentSettings.value.matchThreshold)
        logRepository.append(
            FarmState.IDLE,
            "測試比對 [${id.labelZh}]: matched=${result.matched} score=${"%.3f".format(result.score)} (NCC=${"%.3f".format(result.nccScore)}, colorDist=${"%.3f".format(result.colorDistance)})"
        )
        return result
    }

    suspend fun exportProfileToUri(uri: Uri, profileName: String = "MSLibraryProfile"): Result<Int> =
        withContext(Dispatchers.IO) {
            runCatching {
                val pngs = templateRepository.exportTemplatePngBytes()
                val bundle = ProfileBundle(
                    profileName = profileName,
                    settings = _currentSettings.value,
                    tapPoints = _currentTapPoints.value,
                    templateMetadata = templateRepository.metadataFlow.value,
                    templatePngBytes = pngs
                )
                appContext.contentResolver.openOutputStream(uri)?.use { out ->
                    ProfileArchiveManager.exportToZip(bundle, out)
                } ?: throw IllegalStateException("無法開啟匯出檔案串流")
                logRepository.append(FarmState.IDLE, "已匯出設定檔封裝（含 ${pngs.size} 個按鈕模板）")
                pngs.size
            }
        }

    suspend fun importProfileFromUri(uri: Uri): Result<ProfileBundle> =
        withContext(Dispatchers.IO) {
            runCatching {
                val bundle = appContext.contentResolver.openInputStream(uri)?.use { input ->
                    ProfileArchiveManager.importFromZip(input)
                } ?: throw IllegalStateException("無法開啟匯入檔案串流")

                settingsRepository.replaceSettings(bundle.settings)
                settingsRepository.replaceTapPoints(bundle.tapPoints)
                templateRepository.replaceAllFromProfile(
                    metadata = bundle.templateMetadata,
                    pngBytes = bundle.templatePngBytes
                )
                logRepository.append(
                    FarmState.IDLE,
                    "已匯入設定檔 [${bundle.profileName}]（載入 ${bundle.templateMetadata.size} 個模板）"
                )
                bundle
            }
        }

    companion object {
        @Volatile
        private var instance: AutomationRuntime? = null

        fun get(context: Context): AutomationRuntime {
            return instance ?: synchronized(this) {
                instance ?: AutomationRuntime(context.applicationContext).also { instance = it }
            }
        }
    }
}

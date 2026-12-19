package com.msfarmer.library.ui

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.msfarmer.library.accessibility.AutoFarmAccessibilityService
import com.msfarmer.library.capture.ScreenCaptureService
import com.msfarmer.library.engine.AutomationRuntime
import com.msfarmer.library.model.AppSettings
import com.msfarmer.library.model.CalibratedTemplateMetadata
import com.msfarmer.library.model.CombatAimingStrategy
import com.msfarmer.library.model.DifficultyRoutingMode
import com.msfarmer.library.model.EngineSnapshot
import com.msfarmer.library.model.HelperSelectionMode
import com.msfarmer.library.model.LogEntry
import com.msfarmer.library.model.NormalizedPoint
import com.msfarmer.library.model.RewardSkipSpeed
import com.msfarmer.library.model.StaminaMode
import com.msfarmer.library.model.TapPointId
import com.msfarmer.library.model.TemplateCategory
import com.msfarmer.library.model.TemplateId
import com.msfarmer.library.overlay.OverlayService
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {

    private lateinit var runtime: AutomationRuntime

    private val capturePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            ScreenCaptureService.start(this, result.resultCode, result.data!!)
            Toast.makeText(this, "螢幕擷取已啟動", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this, "未授予螢幕擷取權限", Toast.LENGTH_SHORT).show()
        }
    }

    private val exportProfileLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip")
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        lifecycleScope.launch {
            runtime.exportProfileToUri(uri, "MSLibrary_${Build.MODEL}").fold(
                onSuccess = { count ->
                    Toast.makeText(this@MainActivity, "匯出成功（含 $count 個模板）", Toast.LENGTH_LONG).show()
                },
                onFailure = { err ->
                    Toast.makeText(this@MainActivity, "匯出失敗：${err.message}", Toast.LENGTH_LONG).show()
                }
            )
        }
    }

    private val importProfileLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        lifecycleScope.launch {
            runtime.importProfileFromUri(uri).fold(
                onSuccess = { bundle ->
                    Toast.makeText(
                        this@MainActivity,
                        "已匯入 [${bundle.profileName}]（${bundle.templateMetadata.size} 個模板）",
                        Toast.LENGTH_LONG
                    ).show()
                },
                onFailure = { err ->
                    Toast.makeText(this@MainActivity, "匯入失敗：${err.message}", Toast.LENGTH_LONG).show()
                }
            )
        }
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ -> }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        runtime = AutomationRuntime.get(applicationContext)

        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    primary = Color(0xFFFFB300),
                    secondary = Color(0xFF4FC3F7),
                    background = Color(0xFF10141F),
                    surface = Color(0xFF1A2030)
                )
            ) {
                MainAppScaffold(
                    runtime = runtime,
                    onRequestScreenCapture = { requestMediaProjection() },
                    onOpenAccessibilitySettings = {
                        startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                    },
                    onOpenOverlaySettings = {
                        val intent = Intent(
                            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            Uri.parse("package:$packageName")
                        )
                        startActivity(intent)
                    },
                    onRequestBatteryOptimization = { requestIgnoreBatteryOptimizations() },
                    onExportProfile = { exportProfileLauncher.launch("MSLibrary_Profile.zip") },
                    onImportProfile = { importProfileLauncher.launch(arrayOf("application/zip", "*/*")) }
                )
            }
        }
    }

    private fun requestMediaProjection() {
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        capturePermissionLauncher.launch(mpm.createScreenCaptureIntent())
    }

    @SuppressLint("BatteryLife")
    private fun requestIgnoreBatteryOptimizations() {
        val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:$packageName")
        }
        runCatching { startActivity(intent) }.onFailure {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MainAppScaffold(
    runtime: AutomationRuntime,
    onRequestScreenCapture: () -> Unit,
    onOpenAccessibilitySettings: () -> Unit,
    onOpenOverlaySettings: () -> Unit,
    onRequestBatteryOptimization: () -> Unit,
    onExportProfile: () -> Unit,
    onImportProfile: () -> Unit
) {
    var selectedTab by remember { mutableIntStateOf(0) }
    val snapshot by runtime.automationEngine.snapshot.collectAsState()
    val settings by runtime.currentSettings.collectAsState()
    val tapPoints by runtime.currentTapPoints.collectAsState()
    val templates by runtime.templateRepository.metadataFlow.collectAsState()
    val logs by runtime.logRepository.logs.collectAsState()
    val captureActive by runtime.screenCaptureManager.isActive.collectAsState()
    val accessibilityConnected by AutoFarmAccessibilityService.isConnected.collectAsState()
    val overlayVisible by OverlayService.isOverlayVisible.collectAsState()

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("怪物彈珠 追憶書庫高效率農珠", fontSize = 17.sp, fontWeight = FontWeight.Bold)
                        Text(
                            "狀態：${snapshot.state.labelZh} | 完成 ${snapshot.completedRuns}/${snapshot.maxRuns} | ${snapshot.orbsPerHour.toInt()} 珠/時",
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.secondary
                        )
                    }
                }
            )
        },
        bottomBar = {
            NavigationBar {
                NavigationBarItem(
                    selected = selectedTab == 0,
                    onClick = { selectedTab = 0 },
                    icon = { Icon(Icons.Default.Home, contentDescription = "總覽") },
                    label = { Text("總覽") }
                )
                NavigationBarItem(
                    selected = selectedTab == 1,
                    onClick = { selectedTab = 1 },
                    icon = { Icon(Icons.Default.Settings, contentDescription = "效率設定") },
                    label = { Text("效率設定") }
                )
                NavigationBarItem(
                    selected = selectedTab == 2,
                    onClick = { selectedTab = 2 },
                    icon = { Icon(Icons.Default.Build, contentDescription = "模板與設定檔") },
                    label = { Text("模板/匯出") }
                )
                NavigationBarItem(
                    selected = selectedTab == 3,
                    onClick = { selectedTab = 3 },
                    icon = { Icon(Icons.Default.Info, contentDescription = "統計與日誌") },
                    label = { Text("統計/日誌") }
                )
            }
        }
    ) { innerPadding ->
        Box(modifier = Modifier.padding(innerPadding).fillMaxSize()) {
            when (selectedTab) {
                0 -> DashboardScreen(
                    runtime = runtime,
                    snapshot = snapshot,
                    captureActive = captureActive,
                    accessibilityConnected = accessibilityConnected,
                    overlayVisible = overlayVisible,
                    templates = templates,
                    onRequestScreenCapture = onRequestScreenCapture,
                    onOpenAccessibilitySettings = onOpenAccessibilitySettings,
                    onOpenOverlaySettings = onOpenOverlaySettings,
                    onRequestBatteryOptimization = onRequestBatteryOptimization
                )
                1 -> EfficiencySettingsScreen(
                    runtime = runtime,
                    settings = settings,
                    tapPoints = tapPoints
                )
                2 -> TemplateProfileManagerScreen(
                    runtime = runtime,
                    templates = templates,
                    onExportProfile = onExportProfile,
                    onImportProfile = onImportProfile
                )
                3 -> AnalyticsDebugScreen(
                    snapshot = snapshot,
                    logs = logs,
                    onClearLogs = { runtime.logRepository.clear() },
                    onClearBlacklist = { runtime.automationEngine.clearSessionBlacklist() }
                )
            }
        }
    }
}

@Composable
private fun DashboardScreen(
    runtime: AutomationRuntime,
    snapshot: EngineSnapshot,
    captureActive: Boolean,
    accessibilityConnected: Boolean,
    overlayVisible: Boolean,
    templates: Map<TemplateId, CalibratedTemplateMetadata>,
    onRequestScreenCapture: () -> Unit,
    onOpenAccessibilitySettings: () -> Unit,
    onOpenOverlaySettings: () -> Unit,
    onRequestBatteryOptimization: () -> Unit
) {
    val context = LocalContext.current
    val overlayGranted = Settings.canDrawOverlays(context)
    val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
    val batteryIgnored = pm.isIgnoringBatteryOptimizations(context.packageName)
    val requiredCount = TemplateId.entries.count { it.isRequiredCore }
    val calibratedRequired = TemplateId.entries.count { it.isRequiredCore && templates.containsKey(it) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Speed Setup Checklist (Traditional Chinese)
        Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF1F2A44))) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("高效率出擊前設定清單（繁體中文版追憶書庫）", fontWeight = FontWeight.Bold, color = Color(0xFFFFD54F))
                Text("1. 在《怪物彈珠》打開「追憶書庫」→「篩選」→ 勾選「初次過關獎勵未領取」，並依序選擇「極 → 其他 → 究極」", fontSize = 13.sp)
                Text("2. 建議組隊：3 隻高火力廣範圍友情技「貫通」角 ＋ 1 隻高段數友情（對付蠍子）", fontSize = 13.sp)
                Text("3. 開啟遊戲內設定：關閉不必要的特效／語音（如可）以減少過場延遲", fontSize = 13.sp)
                Text(
                    "硬性安全護欄：絕不消耗寶珠接關／回體／擴箱；怪物箱滿與書庫點數耗盡皆自動保護停止。",
                    fontSize = 12.sp,
                    color = Color(0xFF81C784)
                )
            }
        }

        // Permissions Checklist Card
        Card {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("系統權限檢查表", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                PermissionRow(
                    title = "1. 無障礙手勢服務 (Accessibility)",
                    granted = accessibilityConnected,
                    buttonLabel = if (accessibilityConnected) "已開啟" else "前往開啟",
                    onClick = onOpenAccessibilitySettings
                )
                PermissionRow(
                    title = "2. 懸浮視窗權限 (Overlay)",
                    granted = overlayGranted,
                    buttonLabel = if (overlayGranted) "已允許" else "前往授權",
                    onClick = onOpenOverlaySettings
                )
                PermissionRow(
                    title = "3. 電池最佳化豁免（防背景休眠）",
                    granted = batteryIgnored,
                    buttonLabel = if (batteryIgnored) "已豁免" else "申請豁免",
                    onClick = onRequestBatteryOptimization
                )
                PermissionRow(
                    title = "4. 螢幕擷取權限 (MediaProjection)",
                    granted = captureActive,
                    buttonLabel = if (captureActive) "停止擷取" else "啟動擷取",
                    onClick = {
                        if (captureActive) ScreenCaptureService.stop(context)
                        else onRequestScreenCapture()
                    }
                )
            }
        }

        // Floating HUD & Bell Sprint Card
        Card {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("懸浮控制面板與任選鈴衝刺", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                Text(
                    "核心模板進度：$calibratedRequired / $requiredCount（已擷取總模板：${templates.size}）",
                    fontSize = 13.sp,
                    color = if (calibratedRequired == requiredCount) Color(0xFF81C784) else Color(0xFFFFB74D)
                )
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(
                        onClick = {
                            if (!overlayGranted) onOpenOverlaySettings()
                            else if (overlayVisible) OverlayService.stop(context)
                            else OverlayService.start(context)
                        },
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Default.PlayArrow, contentDescription = null)
                        Spacer(Modifier.width(4.dp))
                        Text(if (overlayVisible) "關閉懸浮列" else "開啟懸浮列")
                    }
                    OutlinedButton(
                        onClick = { runtime.toggleBellSprint() },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(if (snapshot.bellSprintActive) "🔔 關閉任選鈴" else "🔔 任選鈴 1H 衝刺")
                    }
                }
            }
        }
    }
}

@Composable
private fun PermissionRow(
    title: String,
    granted: Boolean,
    buttonLabel: String,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
            Icon(
                imageVector = if (granted) Icons.Default.CheckCircle else Icons.Default.Warning,
                contentDescription = null,
                tint = if (granted) Color(0xFF66BB6A) else Color(0xFFFFA726),
                modifier = Modifier.size(20.dp)
            )
            Spacer(Modifier.width(8.dp))
            Text(title, fontSize = 13.sp)
        }
        OutlinedButton(onClick = onClick) {
            Text(buttonLabel, fontSize = 12.sp)
        }
    }
}

@Composable
private fun EfficiencySettingsScreen(
    runtime: AutomationRuntime,
    settings: AppSettings,
    tapPoints: Map<TapPointId, NormalizedPoint>
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Difficulty Routing
        Card {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("難易度智慧分流模式", fontWeight = FontWeight.Bold)
                DifficultyRoutingMode.entries.forEach { mode ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(
                            selected = settings.difficultyRoutingMode == mode,
                            onClick = {
                                scope.launch {
                                    runtime.settingsRepository.updateSettings { it.copy(difficultyRoutingMode = mode) }
                                }
                            }
                        )
                        Column {
                            Text(mode.labelZh, fontWeight = FontWeight.Medium, fontSize = 14.sp)
                            Text(mode.descZh, fontSize = 11.5f.sp, color = Color.LightGray)
                        }
                    }
                }
            }
        }

        // Helper Selection
        Card {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("幫手選擇模式", fontWeight = FontWeight.Bold)
                HelperSelectionMode.entries.forEach { mode ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(
                            selected = settings.helperSelectionMode == mode,
                            onClick = {
                                scope.launch {
                                    runtime.settingsRepository.updateSettings { it.copy(helperSelectionMode = mode) }
                                }
                            }
                        )
                        Column {
                            Text(mode.labelZh, fontWeight = FontWeight.Medium, fontSize = 14.sp)
                            Text(mode.descZh, fontSize = 11.5f.sp, color = Color.LightGray)
                        }
                    }
                }
            }
        }

        // Combat Aiming Strategy & Turn 1/2 Angles
        Card {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("戰鬥瞄準策略（場地安全護欄 y ≤ 0.80）", fontWeight = FontWeight.Bold)
                CombatAimingStrategy.entries.forEach { strategy ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(
                            selected = settings.combatAimingStrategy == strategy,
                            onClick = {
                                scope.launch {
                                    runtime.settingsRepository.updateSettings { it.copy(combatAimingStrategy = strategy) }
                                }
                            }
                        )
                        Column {
                            Text(strategy.labelZh, fontWeight = FontWeight.Medium, fontSize = 14.sp)
                            Text(strategy.descZh, fontSize = 11.5f.sp, color = Color.LightGray)
                        }
                    }
                }

                if (settings.combatAimingStrategy == CombatAimingStrategy.FIXED_OPENING_THEN_SMART) {
                    Text("第 1 回合 (1P) 開場角度：${settings.turn1OpeningAngleDeg}°", fontSize = 13.sp)
                    Slider(
                        value = settings.turn1OpeningAngleDeg.toFloat(),
                        onValueChange = { v ->
                            scope.launch {
                                runtime.settingsRepository.updateSettings { it.copy(turn1OpeningAngleDeg = v.roundToInt()) }
                            }
                        },
                        valueRange = 0f..359f
                    )
                    Text("第 2 回合 (2P) 開場角度：${settings.turn2OpeningAngleDeg}°", fontSize = 13.sp)
                    Slider(
                        value = settings.turn2OpeningAngleDeg.toFloat(),
                        onValueChange = { v ->
                            scope.launch {
                                runtime.settingsRepository.updateSettings { it.copy(turn2OpeningAngleDeg = v.roundToInt()) }
                            }
                        },
                        valueRange = 0f..359f
                    )
                }
            }
        }

        // Auto-SS & Bailout & Safety Switches
        Card {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("自動 SS、超時退關與安全護欄", fontWeight = FontWeight.Bold)

                SettingSwitchRow(
                    title = "自動施放 Strike Shot (SS)",
                    subtitle = "達到指定回合且頭像顯示 OK! 時自動施放",
                    checked = settings.autoUseSS,
                    onCheckedChange = { c ->
                        scope.launch { runtime.settingsRepository.updateSettings { it.copy(autoUseSS = c) } }
                    }
                )
                if (settings.autoUseSS) {
                    Text("SS 最低施放回合：第 ${settings.ssMinTurn} 回合起", fontSize = 13.sp)
                    Slider(
                        value = settings.ssMinTurn.toFloat(),
                        onValueChange = { v ->
                            scope.launch { runtime.settingsRepository.updateSettings { it.copy(ssMinTurn = v.roundToInt()) } }
                        },
                        valueRange = 1f..12f
                    )
                }

                Text("單關最大回合上限（超過自動退關＋黑名單）：${settings.maxTurnsPerQuest} 回合", fontSize = 13.sp)
                Slider(
                    value = settings.maxTurnsPerQuest.toFloat(),
                    onValueChange = { v ->
                        scope.launch { runtime.settingsRepository.updateSettings { it.copy(maxTurnsPerQuest = v.roundToInt()) } }
                    },
                    valueRange = 6f..30f
                )

                Text("單關最長時間上限：${settings.maxSecondsPerQuest} 秒", fontSize = 13.sp)
                Slider(
                    value = settings.maxSecondsPerQuest.toFloat(),
                    onValueChange = { v ->
                        scope.launch { runtime.settingsRepository.updateSettings { it.copy(maxSecondsPerQuest = v.roundToInt()) } }
                    },
                    valueRange = 60f..360f
                )

                SettingSwitchRow(
                    title = "自動略過「★5以下限制」關卡",
                    subtitle = "偵測到後自動加入本次黑名單並跳過",
                    checked = settings.skipStar5Restricted,
                    onCheckedChange = { c ->
                        scope.launch { runtime.settingsRepository.updateSettings { it.copy(skipStar5Restricted = c) } }
                    }
                )
                SettingSwitchRow(
                    title = "怪物箱已滿立即暫停",
                    subtitle = "發出通知提醒整理，絕不點寶珠擴充",
                    checked = settings.pauseOnBoxFull,
                    onCheckedChange = { c ->
                        scope.launch { runtime.settingsRepository.updateSettings { it.copy(pauseOnBoxFull = c) } }
                    }
                )
                SettingSwitchRow(
                    title = "連線錯誤自動重試（最多 5 次）",
                    subtitle = "自動點擊重試按鈕避免中斷",
                    checked = settings.autoRetryNetwork,
                    onCheckedChange = { c ->
                        scope.launch { runtime.settingsRepository.updateSettings { it.copy(autoRetryNetwork = c) } }
                    }
                )
                SettingSwitchRow(
                    title = "04:00 換日偵測保護",
                    subtitle = "偵測到日期變更提示時安全暫停",
                    checked = settings.dateResetGuard,
                    onCheckedChange = { c ->
                        scope.launch { runtime.settingsRepository.updateSettings { it.copy(dateResetGuard = c) } }
                    }
                )
                SettingSwitchRow(
                    title = "絕級統計模式（每場 +2 寶珠）",
                    subtitle = "開啟後每過一關預估統計 +2 顆寶珠（預設 +1）",
                    checked = settings.orbsPerClear == 2,
                    onCheckedChange = { c ->
                        scope.launch { runtime.settingsRepository.updateSettings { it.copy(orbsPerClear = if (c) 2 else 1) } }
                    }
                )
            }
        }

        // Stamina & General Sliders
        Card {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("體力處理與觸控微調（嚴禁使用寶珠）", fontWeight = FontWeight.Bold)
                StaminaMode.entries.forEach { mode ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(
                            selected = settings.staminaMode == mode,
                            onClick = {
                                scope.launch { runtime.settingsRepository.updateSettings { it.copy(staminaMode = mode) } }
                            }
                        )
                        Column {
                            Text(mode.labelZh, fontWeight = FontWeight.Medium, fontSize = 14.sp)
                            Text(mode.descZh, fontSize = 11.5f.sp, color = Color.LightGray)
                        }
                    }
                }

                Text("結算快轉速度（Reward Skip Speed）", fontWeight = FontWeight.Bold)
                RewardSkipSpeed.entries.forEach { speed ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(
                            selected = settings.rewardSkipSpeed == speed,
                            onClick = {
                                scope.launch { runtime.settingsRepository.updateSettings { it.copy(rewardSkipSpeed = speed) } }
                            }
                        )
                        Column {
                            Text(speed.labelZh, fontWeight = FontWeight.Medium, fontSize = 14.sp)
                            Text(speed.descZh, fontSize = 11.5f.sp, color = Color.LightGray)
                        }
                    }
                }

                Text("最大執行場次：${settings.maxRuns} 場", fontSize = 13.sp)
                Slider(
                    value = settings.maxRuns.toFloat(),
                    onValueChange = { v ->
                        scope.launch { runtime.settingsRepository.updateSettings { it.copy(maxRuns = v.roundToInt()) } }
                    },
                    valueRange = 1f..200f
                )

                Text("模板比對門檻：${"%.2f".format(settings.matchThreshold)}", fontSize = 13.sp)
                Slider(
                    value = settings.matchThreshold,
                    onValueChange = { v ->
                        scope.launch { runtime.settingsRepository.updateSettings { it.copy(matchThreshold = v) } }
                    },
                    valueRange = 0.75f..0.95f
                )

                Text("點擊按壓時間：${settings.tapDurationMs} ms (60..115)", fontSize = 13.sp)
                Slider(
                    value = settings.tapDurationMs.toFloat(),
                    onValueChange = { v ->
                        scope.launch { runtime.settingsRepository.updateSettings { it.copy(tapDurationMs = v.roundToInt().toLong()) } }
                    },
                    valueRange = 60f..115f
                )

                Text("彈射拖曳時間：${settings.dragDurationMs} ms (300..520)", fontSize = 13.sp)
                Slider(
                    value = settings.dragDurationMs.toFloat(),
                    onValueChange = { v ->
                        scope.launch { runtime.settingsRepository.updateSettings { it.copy(dragDurationMs = v.roundToInt().toLong()) } }
                    },
                    valueRange = 300f..520f
                )
            }
        }

        // Custom Tap Points
        Card {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("自訂固定點擊點位（支援多比例自動縮放）", fontWeight = FontWeight.Bold)
                TapPointId.entries.forEach { id ->
                    val pt = tapPoints[id] ?: id.defaultPoint
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(id.labelZh, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                            Text("(${"%.3f".format(pt.x)}, ${"%.3f".format(pt.y)})", fontSize = 11.sp, color = Color.LightGray)
                        }
                        OutlinedButton(onClick = {
                            if (Settings.canDrawOverlays(context)) OverlayService.openTapCalibrator(context, id)
                            else Toast.makeText(context, "請先開啟懸浮視窗權限", Toast.LENGTH_SHORT).show()
                        }) {
                            Text("校準", fontSize = 12.sp)
                        }
                    }
                }
                OutlinedButton(
                    onClick = { scope.launch { runtime.settingsRepository.resetTapPoints() } },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("重設預設點位")
                }
            }
        }
    }
}

@Composable
private fun SettingSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, fontSize = 14.sp, fontWeight = FontWeight.Medium)
            Text(subtitle, fontSize = 11.sp, color = Color.LightGray)
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@Composable
private fun TemplateProfileManagerScreen(
    runtime: AutomationRuntime,
    templates: Map<TemplateId, CalibratedTemplateMetadata>,
    onExportProfile: () -> Unit,
    onImportProfile: () -> Unit
) {
    val context = LocalContext.current
    var testResultBanner by remember { mutableStateOf<String?>(null) }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        // Multi-Device Profile Export / Import Card
        item {
            Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF1D2939))) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("多裝置設定檔 (.zip) 匯出／匯入", fontWeight = FontWeight.Bold, color = Color(0xFF81D4FA))
                    Text(
                        "完整打包所有設定、點位與按鈕模板 PNG，可在模擬器 (720p) 與實體手機 (1080p) 間一鍵切換。",
                        fontSize = 12.sp,
                        color = Color.LightGray
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Button(onClick = onExportProfile, modifier = Modifier.weight(1f)) {
                            Text("匯出設定檔 .zip", fontSize = 12.sp)
                        }
                        OutlinedButton(onClick = onImportProfile, modifier = Modifier.weight(1f)) {
                            Text("匯入設定檔 .zip", fontSize = 12.sp)
                        }
                    }
                }
            }
        }

        if (testResultBanner != null) {
            item {
                Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF1B3A4B))) {
                    Text(
                        text = testResultBanner!!,
                        modifier = Modifier.padding(12.dp),
                        fontSize = 13.sp,
                        color = Color(0xFF80DEEA)
                    )
                }
            }
        }

        TemplateCategory.entries.forEach { category ->
            item {
                Text(
                    text = category.titleZh,
                    fontWeight = FontWeight.Bold,
                    fontSize = 14.5f.sp,
                    color = when (category) {
                        TemplateCategory.REQUIRED_CORE -> Color(0xFFFFD54F)
                        TemplateCategory.EFFICIENCY_BOOSTERS -> Color(0xFF81C784)
                        TemplateCategory.SAFETY_GUARDRAILS -> Color(0xFFFF8A65)
                        TemplateCategory.AUXILIARY -> Color(0xFF90CAF9)
                    },
                    modifier = Modifier.padding(top = 6.dp, bottom = 2.dp)
                )
            }
            val group = TemplateId.entries.filter { it.category == category }
            items(group, key = { it.name }) { id ->
                val meta = templates[id]
                val thumb: Bitmap? = remember(meta?.updatedAtMs) {
                    if (meta != null) runtime.templateRepository.loadThumbnail(id) else null
                }
                TemplateSlotCard(
                    id = id,
                    meta = meta,
                    thumbnail = thumb,
                    onCalibrate = {
                        if (!Settings.canDrawOverlays(context)) {
                            Toast.makeText(context, "請先允許懸浮視窗權限", Toast.LENGTH_SHORT).show()
                        } else if (!runtime.screenCaptureManager.isActive.value) {
                            Toast.makeText(context, "請先啟動螢幕擷取權限", Toast.LENGTH_SHORT).show()
                        } else {
                            OverlayService.openCalibrator(context, id)
                        }
                    },
                    onTestNow = {
                        val res = runtime.testMatchNow(id)
                        testResultBanner = if (res == null) {
                            "測試失敗：請確認已啟動螢幕擷取並擷取 [${id.labelZh}] 模板"
                        } else {
                            "[${id.labelZh}] ${if (res.matched) "匹配成功 ✓" else "未匹配 ✗"} | " +
                                "總分=${"%.3f".format(res.score)} (NCC=${"%.3f".format(res.nccScore)}, 色差=${"%.3f".format(res.colorDistance)})"
                        }
                    },
                    onDelete = { runtime.templateRepository.deleteTemplate(id) }
                )
            }
        }
    }
}

@Composable
private fun TemplateSlotCard(
    id: TemplateId,
    meta: CalibratedTemplateMetadata?,
    thumbnail: Bitmap?,
    onCalibrate: () -> Unit,
    onTestNow: () -> Unit,
    onDelete: () -> Unit
) {
    Card {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(id.labelZh, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                    Text(id.hintZh, fontSize = 11.sp, color = Color.LightGray)
                }
                Text(
                    text = if (meta != null) "已擷取 ✓" else "未設定",
                    color = if (meta != null) Color(0xFF66BB6A) else Color(0xFFFF8A65),
                    fontWeight = FontWeight.Bold,
                    fontSize = 12.sp
                )
            }

            if (meta != null) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    if (thumbnail != null) {
                        Image(
                            bitmap = thumbnail.asImageBitmap(),
                            contentDescription = id.labelZh,
                            contentScale = ContentScale.Fit,
                            modifier = Modifier
                                .size(width = 88.dp, height = 46.dp)
                                .clip(RoundedCornerShape(6.dp))
                                .border(1.dp, Color.Gray, RoundedCornerShape(6.dp))
                        )
                    }
                    Text(
                        text = "ROI: (${"%.2f".format(meta.roi.left)}, ${"%.2f".format(meta.roi.top)}) - " +
                            "(${"%.2f".format(meta.roi.right)}, ${"%.2f".format(meta.roi.bottom)})",
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        color = Color.LightGray
                    )
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onCalibrate, modifier = Modifier.weight(1f)) {
                    Text(if (meta != null) "重新擷取" else "擷取按鈕", fontSize = 12.sp)
                }
                if (meta != null) {
                    OutlinedButton(onClick = onTestNow) {
                        Text("立即測試", fontSize = 12.sp)
                    }
                    IconButton(onClick = onDelete) {
                        Icon(Icons.Default.Delete, contentDescription = "刪除", tint = Color(0xFFEF5350))
                    }
                }
            }
        }
    }
}

@Composable
private fun AnalyticsDebugScreen(
    snapshot: EngineSnapshot,
    logs: List<LogEntry>,
    onClearLogs: () -> Unit,
    onClearBlacklist: () -> Unit
) {
    val timeFmt = remember { SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }
    var filterMode by remember { mutableStateOf("ALL") }

    val filteredLogs = remember(logs, filterMode) {
        when (filterMode) {
            "WARN" -> logs.filter { it.level == "WARN" || it.level == "ERROR" }
            "FIGHT" -> logs.filter { it.state.shortCode == "FIGHT" }
            else -> logs
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        // Session Telemetry Card
        Card {
            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("本次工作階段效率統計", fontWeight = FontWeight.Bold, fontSize = 14.sp)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    MetricChip("已完成", "${snapshot.completedRuns} 場")
                    MetricChip("已略過", "${snapshot.skippedQuests} 關")
                    MetricChip("平均耗時", "${"%.1f".format(snapshot.avgClearSeconds)}s")
                    MetricChip("效率", "${snapshot.orbsPerHour.toInt()} 珠/時")
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "黑名單關卡：${snapshot.blacklistedCount} | 預估寶珠：${snapshot.estimatedOrbs} | FrameDiff=${"%.4f".format(snapshot.lastFrameDiff)}",
                        fontSize = 11.sp,
                        color = Color.LightGray
                    )
                    OutlinedButton(onClick = onClearBlacklist) {
                        Text("清除黑名單", fontSize = 11.sp)
                    }
                }
            }
        }

        // Filter Chips + Clear Logs
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                FilterChip(selected = filterMode == "ALL", onClick = { filterMode = "ALL" }, label = { Text("全部", fontSize = 11.sp) })
                FilterChip(selected = filterMode == "WARN", onClick = { filterMode = "WARN" }, label = { Text("警告/護欄", fontSize = 11.sp) })
                FilterChip(selected = filterMode == "FIGHT", onClick = { filterMode = "FIGHT" }, label = { Text("戰鬥", fontSize = 11.sp) })
            }
            Button(
                onClick = onClearLogs,
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF455A64))
            ) {
                Text("清除日誌", fontSize = 11.sp)
            }
        }

        HorizontalDivider()

        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0xFF0A0E17), RoundedCornerShape(8.dp))
                .padding(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            items(filteredLogs.asReversed()) { entry ->
                val color = when (entry.level) {
                    "ERROR" -> Color(0xFFEF5350)
                    "WARN" -> Color(0xFFFFCA28)
                    else -> Color(0xFFE0E0E0)
                }
                Text(
                    text = "[${timeFmt.format(Date(entry.timestampMs))}] [${entry.state.shortCode}] ${entry.message}",
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    color = color
                )
            }
        }
    }
}

@Composable
private fun MetricChip(label: String, value: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(value, fontWeight = FontWeight.Bold, fontSize = 15.sp, color = Color(0xFFFFD54F))
        Text(label, fontSize = 11.sp, color = Color.LightGray)
    }
}

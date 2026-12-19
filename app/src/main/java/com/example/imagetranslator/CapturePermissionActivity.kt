package com.example.imagetranslator

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

/**
 * 앱 진입점 액티비티.
 *
 * 1. 필수 영구 권한(알림[Android 13+], 다른 앱 위에 표시)이 미허용이면 권한 안내 화면을 먼저 표시하고,
 *    거부 시 '서비스 이용 알림' 팝업 후 앱을 종료합니다.
 * 2. 필수 권한이 허용되면 홈 화면을 표시하여 번역 모드(자동/모바일/PC 로컬 AI),
 *    Bluetooth PC 연결(일회용 암호화 코드), 실시간 번역 시작/종료를 제어할 수 있게 합니다.
 */
@AndroidEntryPoint
class CapturePermissionActivity : ComponentActivity() {

    @Inject lateinit var bridge: BluetoothTranslationBridge

    /** 필수 영구 권한 안내 화면 표시 여부. */
    private var showGuide by mutableStateOf(false)

    /** 필수 권한 거부 시 표시하는 '서비스 이용 알림' 다이얼로그 노출 여부. */
    private var showDeniedDialog by mutableStateOf(false)

    /** 페어링된 Bluetooth PC 선택 다이얼로그에 표시할 기기 목록 (`null`이면 닫힘). */
    private var pairedDevices by mutableStateOf<List<BluetoothDevice>?>(null)

    /** Android 13+(API 33+) 알림 권한 요청 런처. */
    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            requestNextPersistentPermission()
        } else {
            showDeniedDialog = true
        }
    }

    /** 다른 앱 위에 표시(SYSTEM_ALERT_WINDOW) 설정 화면 결과 런처. */
    private val overlayPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        if (Settings.canDrawOverlays(this)) {
            showGuide = false
        } else {
            showDeniedDialog = true
        }
    }

    /** Android 12+(API 31+) Bluetooth 근처 기기 권한 요청 런처. */
    private val bluetoothPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            openBluetoothPicker()
        } else {
            Toast.makeText(this, "PC 연결을 위해 근처 기기(Bluetooth) 권한이 필요합니다.", Toast.LENGTH_SHORT).show()
        }
    }

    /** Bluetooth 활성화 요청 런처. */
    private val enableBluetoothLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            openBluetoothPicker()
        } else {
            Toast.makeText(this, "Bluetooth를 켜야 PC와 연결할 수 있습니다.", Toast.LENGTH_SHORT).show()
        }
    }

    /** 화면 캡처(MediaProjection) 권한 팝업 결과 런처. */
    private val screenCaptureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        if (result.resultCode == RESULT_OK && data != null) {
            ContextCompat.startForegroundService(
                this,
                CaptureOverlayService.startIntent(this, result.resultCode, data)
            )
            moveTaskToBack(true)
        } else {
            showDeniedDialog = true
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        showGuide = !hasNotificationPermission() || !Settings.canDrawOverlays(this)

        setContentView(ComposeView(this).apply {
            setContent {
                val typography = remember { AppFontTypography() }
                MaterialTheme(typography = typography) {
                    val mode by bridge.mode.collectAsState()
                    val bgStyle by bridge.backgroundStyle.collectAsState()
                    val contentStyle by bridge.contentStyle.collectAsState()
                    val bubbleRangeMode by bridge.bubbleRangeMode.collectAsState()
                    val bridgeStatus by bridge.status.collectAsState()
                    val serviceRunning by CaptureOverlayService.runningState.collectAsState()

                    MainAppContent(
                        showGuide = showGuide,
                        showDeniedDialog = showDeniedDialog,
                        requiresNotification = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU,
                        mode = mode,
                        backgroundStyle = bgStyle,
                        contentStyle = contentStyle,
                        bubbleRangeMode = bubbleRangeMode,
                        bridgeStatus = bridgeStatus,
                        serviceRunning = serviceRunning,
                        pairedDevices = pairedDevices,
                        onConfirmGuide = ::requestNextPersistentPermission,
                        onConfirmDenied = ::finishAffinity,
                        onSelectMode = bridge::setMode,
                        onSelectBackgroundStyle = bridge::setBackgroundStyle,
                        onSelectContentStyle = bridge::setContentStyle,
                        onSelectBubbleRangeMode = bridge::setBubbleRangeMode,
                        onConnectPcClick = ::prepareBluetoothConnection,
                        onQuickReconnectClick = ::quickReconnectSavedPc,
                        onDisconnectPcClick = bridge::disconnect,
                        onClearSavedPcClick = bridge::clearSavedPeer,
                        onPickDevice = ::startListeningForPeer,
                        onDismissPicker = { pairedDevices = null },
                        onStartTranslation = ::requestScreenCapture,
                        onStopTranslation = {
                            startService(CaptureOverlayService.stopIntent(this@CapturePermissionActivity))
                        }
                    )
                }
            }
        })
    }

    override fun onResume() {
        super.onResume()
        if (!showDeniedDialog) {
            showGuide = !hasNotificationPermission() || !Settings.canDrawOverlays(this)
        }
    }

    private fun hasNotificationPermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED

    private fun hasBluetoothConnectPermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.BLUETOOTH_CONNECT
            ) == PackageManager.PERMISSION_GRANTED

    /** 필수 영구 권한(알림 → 다른 앱 위에 표시)을 순차적으로 요청합니다. */
    private fun requestNextPersistentPermission() {
        when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !hasNotificationPermission() -> {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
            !Settings.canDrawOverlays(this) -> {
                overlayPermissionLauncher.launch(
                    Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, "package:$packageName".toUri())
                )
            }
            else -> showGuide = false
        }
    }

    /** Bluetooth 권한과 전원 상태를 확인한 뒤 페어링된 PC 선택 창을 엽니다. */
    private fun prepareBluetoothConnection() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !hasBluetoothConnectPermission()) {
            bluetoothPermissionLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
            return
        }
        openBluetoothPicker()
    }

    @SuppressLint("MissingPermission")
    private fun openBluetoothPicker() {
        val adapter = getSystemService(BluetoothManager::class.java)?.adapter
        if (adapter == null) {
            Toast.makeText(this, "이 기기에서는 Bluetooth를 사용할 수 없습니다.", Toast.LENGTH_SHORT).show()
            return
        }
        if (!adapter.isEnabled) {
            enableBluetoothLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
            return
        }
        val bonded = adapter.bondedDevices
            ?.sortedBy { (it.name ?: it.address).lowercase() }
            .orEmpty()
        if (bonded.isEmpty()) {
            Toast.makeText(this, "먼저 휴대폰 Bluetooth 설정에서 PC와 페어링해 주세요.", Toast.LENGTH_LONG).show()
            return
        }
        pairedDevices = bonded
    }

    private fun startListeningForPeer(device: BluetoothDevice) {
        pairedDevices = null
        val adapter = getSystemService(BluetoothManager::class.java)?.adapter ?: return
        // 기기 목록에서 직접 고를 때는 새 코드로 페어링(또는 재등록)
        bridge.startListening(adapter, device, useSavedKeyIfAvailable = false)
    }

    /** 저장된 PC 연결 기록이 있으면 일회용 코드 없이 바로 재연결 대기를 시작합니다. */
    @SuppressLint("MissingPermission")
    private fun quickReconnectSavedPc() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !hasBluetoothConnectPermission()) {
            bluetoothPermissionLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
            return
        }
        val savedAddr = bridge.status.value.savedPeerAddress ?: return
        val adapter = getSystemService(BluetoothManager::class.java)?.adapter ?: return
        if (!adapter.isEnabled) {
            enableBluetoothLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
            return
        }
        val peer = adapter.bondedDevices?.firstOrNull { it.address == savedAddr }
        if (peer == null) {
            Toast.makeText(this, "페어링 목록에서 저장된 PC를 찾지 못했습니다. [새 코드로 연결]을 이용해 주세요.", Toast.LENGTH_LONG).show()
            return
        }
        bridge.startListening(adapter, peer, useSavedKeyIfAvailable = true)
    }

    /**
     * 시스템 `MediaProjectionManager`를 통해 화면 캡처 권한 팝업을 띄웁니다.
     * Android 14(API 34) 이상에서는 기본 디스플레이 전체 캡처 설정을 명시합니다.
     */
    private fun requestScreenCapture() {
        if (!Settings.canDrawOverlays(this)) {
            showGuide = true
            return
        }
        if ((bridge.mode.value == TranslationMode.PC || bridge.mode.value == TranslationMode.PC_IMAGE) &&
            !bridge.isConnected
        ) {
            Toast.makeText(this, "PC 연동 모드입니다. 먼저 PC와 Bluetooth 연결을 완료해 주세요.", Toast.LENGTH_LONG).show()
            return
        }
        val manager = getSystemService(MediaProjectionManager::class.java)
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            manager.createScreenCaptureIntent()
        }
        screenCaptureLauncher.launch(intent)
    }
}

@SuppressLint("MissingPermission")
@Composable
private fun MainAppContent(
    showGuide: Boolean,
    showDeniedDialog: Boolean,
    requiresNotification: Boolean,
    mode: TranslationMode,
    backgroundStyle: OverlayBackgroundStyle,
    contentStyle: TranslationContentStyle,
    bubbleRangeMode: BubbleRangeMode,
    bridgeStatus: BridgeStatus,
    serviceRunning: Boolean,
    pairedDevices: List<BluetoothDevice>?,
    onConfirmGuide: () -> Unit,
    onConfirmDenied: () -> Unit,
    onSelectMode: (TranslationMode) -> Unit,
    onSelectBackgroundStyle: (OverlayBackgroundStyle) -> Unit,
    onSelectContentStyle: (TranslationContentStyle) -> Unit,
    onSelectBubbleRangeMode: (BubbleRangeMode) -> Unit,
    onConnectPcClick: () -> Unit,
    onQuickReconnectClick: () -> Unit,
    onDisconnectPcClick: () -> Unit,
    onClearSavedPcClick: () -> Unit,
    onPickDevice: (BluetoothDevice) -> Unit,
    onDismissPicker: () -> Unit,
    onStartTranslation: () -> Unit,
    onStopTranslation: () -> Unit
) {
    val accentBlue = Color(0xFF29A9E6)

    Box(Modifier.fillMaxSize()) {
        if (showGuide) {
            PermissionGuideScreen(
                accentBlue = accentBlue,
                requiresNotification = requiresNotification,
                onConfirmGuide = onConfirmGuide
            )
        } else {
            HomeScreen(
                accentBlue = accentBlue,
                mode = mode,
                backgroundStyle = backgroundStyle,
                contentStyle = contentStyle,
                bubbleRangeMode = bubbleRangeMode,
                bridgeStatus = bridgeStatus,
                serviceRunning = serviceRunning,
                onSelectMode = onSelectMode,
                onSelectBackgroundStyle = onSelectBackgroundStyle,
                onSelectContentStyle = onSelectContentStyle,
                onSelectBubbleRangeMode = onSelectBubbleRangeMode,
                onConnectPcClick = onConnectPcClick,
                onQuickReconnectClick = onQuickReconnectClick,
                onDisconnectPcClick = onDisconnectPcClick,
                onClearSavedPcClick = onClearSavedPcClick,
                onStartTranslation = onStartTranslation,
                onStopTranslation = onStopTranslation
            )
        }

        if (pairedDevices != null) {
            AlertDialog(
                onDismissRequest = onDismissPicker,
                title = { Text("연결할 PC 선택", fontWeight = FontWeight.Bold) },
                text = {
                    Column(
                        modifier = Modifier.verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            "페어링된 기기 중 로컬 AI 브리지(PC)를 선택하세요.",
                            fontSize = 13.sp,
                            color = Color(0xFF4B5563)
                        )
                        pairedDevices.forEach { device ->
                            val name = device.name?.takeIf { it.isNotBlank() } ?: "이름 없는 기기"
                            OutlinedButton(
                                onClick = { onPickDevice(device) },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(Modifier.fillMaxWidth()) {
                                    Text(name, fontWeight = FontWeight.SemiBold)
                                    Text(device.address, fontSize = 12.sp, color = Color(0xFF6B7280))
                                }
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = onDismissPicker) { Text("취소") }
                }
            )
        }

        if (showDeniedDialog) {
            AlertDialog(
                onDismissRequest = {},
                containerColor = Color.White,
                title = {
                    Text(
                        text = stringResource(R.string.permission_denied_title),
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color(0xFF1F2937)
                    )
                },
                text = {
                    Text(
                        text = stringResource(R.string.permission_denied_message),
                        fontSize = 14.sp,
                        lineHeight = 21.sp,
                        color = Color(0xFF4B5563)
                    )
                },
                confirmButton = {
                    TextButton(onClick = onConfirmDenied) {
                        Text(
                            text = stringResource(R.string.permission_confirm),
                            fontWeight = FontWeight.Bold,
                            color = accentBlue
                        )
                    }
                }
            )
        }
    }
}

@Composable
private fun HomeScreen(
    accentBlue: Color,
    mode: TranslationMode,
    backgroundStyle: OverlayBackgroundStyle,
    contentStyle: TranslationContentStyle,
    bubbleRangeMode: BubbleRangeMode,
    bridgeStatus: BridgeStatus,
    serviceRunning: Boolean,
    onSelectMode: (TranslationMode) -> Unit,
    onSelectBackgroundStyle: (OverlayBackgroundStyle) -> Unit,
    onSelectContentStyle: (TranslationContentStyle) -> Unit,
    onSelectBubbleRangeMode: (BubbleRangeMode) -> Unit,
    onConnectPcClick: () -> Unit,
    onQuickReconnectClick: () -> Unit,
    onDisconnectPcClick: () -> Unit,
    onClearSavedPcClick: () -> Unit,
    onStartTranslation: () -> Unit,
    onStopTranslation: () -> Unit
) {
    Surface(modifier = Modifier.fillMaxSize(), color = Color(0xFFF8FAFC)) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 24.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                Text(
                    text = stringResource(R.string.app_name),
                    fontSize = 26.sp,
                    fontWeight = FontWeight.Bold,
                    color = Color(0xFF0F172A)
                )
                Text(
                    text = "모바일 오프라인 번역과 PC 로컬 AI(Bluetooth) 번역을 선택해 실시간 화면 번역을 실행합니다.",
                    fontSize = 13.5.sp,
                    lineHeight = 20.sp,
                    color = Color(0xFF475569)
                )

                // 1. 번역 엔진 모드 선택 카드
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = Color.White),
                    border = BorderStroke(1.dp, Color(0xFFE2E8F0))
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text("번역 엔진 선택", fontSize = 16.sp, fontWeight = FontWeight.Bold, color = Color(0xFF0F172A))
                        ModeOptionCard(
                            title = "자동 (추천)",
                            description = "PC가 연결되어 있으면 PC 로컬 AI로 번역하고, 미연결 시 모바일 오프라인 번역으로 자동 전환합니다.",
                            selected = mode == TranslationMode.AUTO,
                            accentBlue = accentBlue,
                            onClick = { onSelectMode(TranslationMode.AUTO) }
                        )
                        ModeOptionCard(
                            title = "모바일 번역 (오프라인)",
                            description = "PC 없이 스마트폰 자체에서 한·영·일·중 텍스트를 빠르게 번역합니다.",
                            selected = mode == TranslationMode.MOBILE,
                            accentBlue = accentBlue,
                            onClick = { onSelectMode(TranslationMode.MOBILE) }
                        )
                        ModeOptionCard(
                            title = "PC 로컬 AI (Bluetooth)",
                            description = "암호화된 Bluetooth로 연결된 PC의 로컬 AI(Ollama·LM Studio 등)로 고품질 번역합니다.",
                            selected = mode == TranslationMode.PC,
                            accentBlue = accentBlue,
                            onClick = { onSelectMode(TranslationMode.PC) }
                        )
                        ModeOptionCard(
                            title = "PC 이미지 식자 (LaMa + 번역)",
                            description = "캡처한 이미지를 PC로 보내 LaMa로 글자를 지우고 로컬 AI + Pillow로 식자된 이미지를 받아 표시합니다.",
                            selected = mode == TranslationMode.PC_IMAGE,
                            accentBlue = accentBlue,
                            onClick = { onSelectMode(TranslationMode.PC_IMAGE) }
                        )
                    }
                }

                // 2. 번역 배경 스타일 선택 카드
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = Color.White),
                    border = BorderStroke(1.dp, Color(0xFFE2E8F0))
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text("번역 배경 스타일", fontSize = 16.sp, fontWeight = FontWeight.Bold, color = Color(0xFF0F172A))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            StyleChip(
                                title = "블러 (원본 맞춤)",
                                selected = backgroundStyle == OverlayBackgroundStyle.BLUR,
                                accentBlue = accentBlue,
                                modifier = Modifier.weight(1f),
                                onClick = { onSelectBackgroundStyle(OverlayBackgroundStyle.BLUR) }
                            )
                            StyleChip(
                                title = "흰색 배경",
                                selected = backgroundStyle == OverlayBackgroundStyle.WHITE,
                                accentBlue = accentBlue,
                                modifier = Modifier.weight(1f),
                                onClick = { onSelectBackgroundStyle(OverlayBackgroundStyle.WHITE) }
                            )
                            StyleChip(
                                title = "검은색 배경",
                                selected = backgroundStyle == OverlayBackgroundStyle.BLACK,
                                accentBlue = accentBlue,
                                modifier = Modifier.weight(1f),
                                onClick = { onSelectBackgroundStyle(OverlayBackgroundStyle.BLACK) }
                            )
                        }
                    }
                }

                // 2-1. 번역 스타일(웹툰 / 일반) 선택 카드
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = Color.White),
                    border = BorderStroke(1.dp, Color(0xFFE2E8F0))
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text("번역 스타일", fontSize = 16.sp, fontWeight = FontWeight.Bold, color = Color(0xFF0F172A))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            StyleChip(
                                title = "웹툰(만화) · 최대 10",
                                selected = contentStyle == TranslationContentStyle.WEBTOON,
                                accentBlue = accentBlue,
                                modifier = Modifier.weight(1f),
                                onClick = { onSelectContentStyle(TranslationContentStyle.WEBTOON) }
                            )
                            StyleChip(
                                title = "일반 · 원문 크기",
                                selected = contentStyle == TranslationContentStyle.GENERAL,
                                accentBlue = accentBlue,
                                modifier = Modifier.weight(1f),
                                onClick = { onSelectContentStyle(TranslationContentStyle.GENERAL) }
                            )
                        }
                    }
                }

                // 2-2. 말풍선 인식 범위 선택 카드
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = Color.White),
                    border = BorderStroke(1.dp, Color(0xFFE2E8F0))
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text("말풍선 인식 범위", fontSize = 16.sp, fontWeight = FontWeight.Bold, color = Color(0xFF0F172A))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            StyleChip(
                                title = "좁게 (글자)",
                                selected = bubbleRangeMode == BubbleRangeMode.COMPACT,
                                accentBlue = accentBlue,
                                modifier = Modifier.weight(1f),
                                onClick = { onSelectBubbleRangeMode(BubbleRangeMode.COMPACT) }
                            )
                            StyleChip(
                                title = "보통 (추천)",
                                selected = bubbleRangeMode == BubbleRangeMode.NORMAL,
                                accentBlue = accentBlue,
                                modifier = Modifier.weight(1f),
                                onClick = { onSelectBubbleRangeMode(BubbleRangeMode.NORMAL) }
                            )
                            StyleChip(
                                title = "넓게 (전체)",
                                selected = bubbleRangeMode == BubbleRangeMode.WIDE,
                                accentBlue = accentBlue,
                                modifier = Modifier.weight(1f),
                                onClick = { onSelectBubbleRangeMode(BubbleRangeMode.WIDE) }
                            )
                        }
                    }
                }

                // 3. PC Bluetooth 연결 카드
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = Color.White),
                    border = BorderStroke(1.dp, Color(0xFFE2E8F0))
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("PC 로컬 AI 연결 (Bluetooth)", fontSize = 16.sp, fontWeight = FontWeight.Bold, color = Color(0xFF0F172A))
                            val badgeText = when (bridgeStatus.stage) {
                                BridgeStage.CONNECTED -> "연결됨"
                                BridgeStage.LISTENING -> "대기 중"
                                BridgeStage.IDLE -> "미연결"
                            }
                            val badgeColor = when (bridgeStatus.stage) {
                                BridgeStage.CONNECTED -> Color(0xFF16A34A)
                                BridgeStage.LISTENING -> accentBlue
                                BridgeStage.IDLE -> Color(0xFF64748B)
                            }
                            Text(badgeText, fontSize = 12.sp, fontWeight = FontWeight.Bold, color = badgeColor)
                        }

                        Text(bridgeStatus.message, fontSize = 13.sp, color = Color(0xFF475569))

                        bridgeStatus.encryptionCode?.let { code ->
                            Surface(
                                modifier = Modifier.fillMaxWidth(),
                                color = Color(0xFFF1F5F9),
                                shape = MaterialTheme.shapes.small
                            ) {
                                Column(
                                    modifier = Modifier.padding(12.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    Text("PC 프로그램에 입력할 일회용 암호화 코드", fontSize = 12.sp, color = Color(0xFF475569))
                                    Text(
                                        text = code,
                                        fontSize = 16.sp,
                                        fontWeight = FontWeight.Bold,
                                        fontFamily = FontFamily.Monospace,
                                        color = Color(0xFF0F172A)
                                    )
                                }
                            }
                        }

                        when (bridgeStatus.stage) {
                            BridgeStage.IDLE -> {
                                val savedName = bridgeStatus.savedPeerName
                                if (savedName != null) {
                                    Button(
                                        onClick = onQuickReconnectClick,
                                        modifier = Modifier.fillMaxWidth(),
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = accentBlue,
                                            contentColor = Color.White
                                        )
                                    ) {
                                        Text("$savedName 바로 재연결 (코드 생략)")
                                    }
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        OutlinedButton(
                                            onClick = onConnectPcClick,
                                            modifier = Modifier.weight(1f)
                                        ) {
                                            Text("새 코드 · PC 변경")
                                        }
                                        TextButton(onClick = onClearSavedPcClick) {
                                            Text("기록 삭제")
                                        }
                                    }
                                } else {
                                    OutlinedButton(
                                        onClick = onConnectPcClick,
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Text("연결할 PC 선택")
                                    }
                                }
                            }
                            BridgeStage.LISTENING -> {
                                OutlinedButton(
                                    onClick = onDisconnectPcClick,
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text("연결 대기 취소")
                                }
                            }
                            BridgeStage.CONNECTED -> {
                                OutlinedButton(
                                    onClick = onDisconnectPcClick,
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text("PC 연결 해제")
                                }
                            }
                        }
                    }
                }
            }

            // 하단 메인 실행 버튼
            if (serviceRunning) {
                Button(
                    onClick = onStopTranslation,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(56.dp),
                    shape = RectangleShape,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color(0xFFDC2626),
                        contentColor = Color.White
                    )
                ) {
                    Text("실시간 화면 번역 종료", fontSize = 16.sp, fontWeight = FontWeight.Bold)
                }
            } else {
                Button(
                    onClick = onStartTranslation,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(56.dp),
                    shape = RectangleShape,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = accentBlue,
                        contentColor = Color.White
                    )
                ) {
                    Text("실시간 화면 번역 시작", fontSize = 16.sp, fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}

@Composable
private fun ModeOptionCard(
    title: String,
    description: String,
    selected: Boolean,
    accentBlue: Color,
    onClick: () -> Unit
) {
    Surface(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = if (selected) accentBlue.copy(alpha = 0.08f) else Color(0xFFF8FAFC),
        border = BorderStroke(if (selected) 1.5.dp else 1.dp, if (selected) accentBlue else Color(0xFFE2E8F0))
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                text = if (selected) "●  $title" else "○  $title",
                fontSize = 14.sp,
                fontWeight = FontWeight.Bold,
                color = if (selected) accentBlue else Color(0xFF1E293B)
            )
            Text(text = description, fontSize = 12.5.sp, lineHeight = 18.sp, color = Color(0xFF475569))
        }
    }
}

@Composable
private fun StyleChip(
    title: String,
    selected: Boolean,
    accentBlue: Color,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Surface(
        onClick = onClick,
        modifier = modifier,
        shape = MaterialTheme.shapes.medium,
        color = if (selected) accentBlue.copy(alpha = 0.12f) else Color(0xFFF8FAFC),
        border = BorderStroke(if (selected) 1.5.dp else 1.dp, if (selected) accentBlue else Color(0xFFE2E8F0))
    ) {
        Box(
            modifier = Modifier.padding(vertical = 10.dp, horizontal = 6.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = title,
                fontSize = 12.5.sp,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                color = if (selected) accentBlue else Color(0xFF334155)
            )
        }
    }
}

@Composable
private fun PermissionGuideScreen(
    accentBlue: Color,
    requiresNotification: Boolean,
    onConfirmGuide: () -> Unit
) {
    Surface(modifier = Modifier.fillMaxSize(), color = Color.White) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 24.dp, vertical = 32.dp)
            ) {
                Text(
                    text = stringResource(R.string.permission_guide_title),
                    fontSize = 24.sp,
                    fontWeight = FontWeight.Bold,
                    color = Color(0xFF1F2937)
                )
                Spacer(Modifier.height(10.dp))
                Text(
                    text = stringResource(R.string.permission_guide_subtitle),
                    fontSize = 14.sp,
                    lineHeight = 20.sp,
                    color = Color(0xFF4B5563)
                )
                Spacer(Modifier.height(28.dp))
                Text(
                    text = stringResource(R.string.permission_required_section),
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                    color = accentBlue
                )
                Spacer(Modifier.height(16.dp))
                PermissionItemRow(
                    name = stringResource(R.string.permission_overlay_name),
                    description = stringResource(R.string.permission_overlay_desc)
                )
                Spacer(Modifier.height(16.dp))
                PermissionItemRow(
                    name = stringResource(R.string.permission_capture_name),
                    description = stringResource(R.string.permission_capture_desc)
                )
                if (requiresNotification) {
                    Spacer(Modifier.height(16.dp))
                    PermissionItemRow(
                        name = stringResource(R.string.permission_notification_name),
                        description = stringResource(R.string.permission_notification_desc)
                    )
                }
            }

            Button(
                onClick = onConfirmGuide,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(56.dp),
                shape = RectangleShape,
                colors = ButtonDefaults.buttonColors(
                    containerColor = accentBlue,
                    contentColor = Color.White
                )
            ) {
                Text(
                    text = stringResource(R.string.permission_confirm),
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold
                )
            }
        }
    }
}

@Composable
private fun PermissionItemRow(name: String, description: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.Start
    ) {
        Text(
            text = "·  $name",
            modifier = Modifier.width(124.dp),
            fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold,
            color = Color(0xFF1F2937)
        )
        Text(
            text = description,
            modifier = Modifier.weight(1f),
            fontSize = 13.5.sp,
            lineHeight = 20.sp,
            color = Color(0xFF4B5563)
        )
    }
}

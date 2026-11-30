package com.example.imagetranslator

import android.Manifest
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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.core.net.toUri

/**
 * 앱 실행 시 최초 진입하여 필수 접근 권한을 안내하고 순차적으로 요청하는 액티비티.
 *
 * 1. 이미 `CaptureOverlayService`가 실행 중이면 중복 실행을 막고 종료합니다.
 * 2. 알림(Android 13+) 또는 오버레이 권한 중 미허용 항목이 있으면 권한 안내 화면을 표시합니다.
 * 3. 사용자가 확인을 누르면 알림 → 다른 앱 위에 표시 → 화면 캡처(MediaProjection) 순서로 요청합니다.
 * 4. 필수 권한 중 하나라도 거부되면 '서비스 이용 알림' 팝업을 띄운 뒤 확인 클릭 시 앱을 종료합니다.
 */
class CapturePermissionActivity : ComponentActivity() {

    /** 권한 안내 화면 표시 여부 (필수 영구 권한이 모두 허용된 상태면 투명 상태로 바로 캡처 권한 요청). */
    private var showGuide by mutableStateOf(false)

    /** 필수 권한 거부 시 표시하는 '서비스 이용 알림' 다이얼로그 노출 여부. */
    private var showDeniedDialog by mutableStateOf(false)

    /** Android 13+(API 33+) 알림 권한 요청 런처. */
    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            requestNextPermission()
        } else {
            showDeniedDialog = true
        }
    }

    /** 다른 앱 위에 표시(SYSTEM_ALERT_WINDOW) 설정 화면 결과 런처. */
    private val overlayPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        if (Settings.canDrawOverlays(this)) {
            requestNextPermission()
        } else {
            showDeniedDialog = true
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
            finish()
        } else {
            showDeniedDialog = true
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (CaptureOverlayService.isRunning) {
            Toast.makeText(this, R.string.capture_already_running, Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        val missingPersistentPermission = !hasNotificationPermission() || !Settings.canDrawOverlays(this)
        showGuide = missingPersistentPermission

        setContentView(ComposeView(this).apply {
            setContent {
                MaterialTheme {
                    PermissionFlowContent(
                        showGuide = showGuide,
                        showDeniedDialog = showDeniedDialog,
                        requiresNotification = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU,
                        onConfirmGuide = ::requestNextPermission,
                        onConfirmDenied = ::finishAffinity
                    )
                }
            }
        })

        if (!missingPersistentPermission && savedInstanceState == null) {
            requestNextPermission()
        }
    }

    /** Android 13 이상에서 알림 권한(`POST_NOTIFICATIONS`)이 허용되었는지 확인합니다. */
    private fun hasNotificationPermission(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
        return ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
    }

    /**
     * 아직 허용되지 않은 필수 권한을 우선순위(알림 → 오버레이 → 화면 캡처)대로 하나씩 요청합니다.
     */
    private fun requestNextPermission() {
        when {
            !hasNotificationPermission() -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                }
            }
            !Settings.canDrawOverlays(this) -> {
                overlayPermissionLauncher.launch(
                    Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, "package:$packageName".toUri())
                )
            }
            else -> requestScreenCapture()
        }
    }

    /**
     * 시스템 `MediaProjectionManager`를 통해 화면 캡처 권한 팝업을 띄웁니다.
     * Android 14(API 34) 이상에서는 기본 디스플레이 전체 캡처 설정을 명시합니다.
     */
    private fun requestScreenCapture() {
        val manager = getSystemService(MediaProjectionManager::class.java)
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            manager.createScreenCaptureIntent()
        }
        screenCaptureLauncher.launch(intent)
    }
}

/**
 * 권한 안내 전체 화면 및 필수 권한 거부 시 표시하는 '서비스 이용 알림' 다이얼로그 UI.
 */
@Composable
private fun PermissionFlowContent(
    showGuide: Boolean,
    showDeniedDialog: Boolean,
    requiresNotification: Boolean,
    onConfirmGuide: () -> Unit,
    onConfirmDenied: () -> Unit
) {
    val accentBlue = Color(0xFF29A9E6)

    Box(Modifier.fillMaxSize()) {
        if (showGuide) {
            Surface(
                modifier = Modifier.fillMaxSize(),
                color = Color.White
            ) {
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

/** 권한 안내 화면의 개별 권한 항목 행(`· 권한명` + 설명). */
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

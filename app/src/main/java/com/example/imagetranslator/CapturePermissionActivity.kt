package com.example.imagetranslator

import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.net.toUri

/**
 * 앱 실행 시 최초 진입하는 투명 권한 요청 액티비티.
 *
 * 1. 이미 `CaptureOverlayService`가 실행 중이면 중복 실행을 막고 종료합니다.
 * 2. 다른 앱 위에 표시(`SYSTEM_ALERT_WINDOW`) 권한을 확인·요청합니다.
 * 3. 화면 캡처(`MediaProjection`) 권한을 승인받으면 포그라운드 서비스를 시작하고 즉시 종료됩니다.
 */
@Suppress("DEPRECATION")
class CapturePermissionActivity : Activity() {

    /**
     * 액티비티 생성 시 서비스 중복 여부를 확인하고, 오버레이 권한 상태에 따라
     * 시스템 설정 이동 또는 화면 캡처 권한 요청을 시작합니다.
     */
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (CaptureOverlayService.isRunning) {
            Toast.makeText(this, R.string.capture_already_running, Toast.LENGTH_SHORT).show()
            finish()
        } else if (savedInstanceState == null) {
            if (Settings.canDrawOverlays(this)) {
                requestScreenCapture()
            } else {
                startActivityForResult(
                    Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, "package:$packageName".toUri()),
                    OVERLAY_PERMISSION
                )
            }
        }
    }

    /**
     * 오버레이 권한 설정 화면 또는 화면 캡처 승인 다이얼로그의 결과를 처리합니다.
     */
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        when (requestCode) {
            OVERLAY_PERMISSION -> {
                if (Settings.canDrawOverlays(this)) {
                    requestScreenCapture()
                } else {
                    Toast.makeText(this, R.string.overlay_permission_needed, Toast.LENGTH_LONG).show()
                    finish()
                }
            }
            SCREEN_CAPTURE_PERMISSION -> {
                if (resultCode == RESULT_OK && data != null) {
                    // 승인된 MediaProjection 토큰을 담아 포그라운드 오버레이 서비스를 시작합니다.
                    ContextCompat.startForegroundService(
                        this,
                        CaptureOverlayService.startIntent(this, resultCode, data)
                    )
                }
                finish()
            }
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
        startActivityForResult(intent, SCREEN_CAPTURE_PERMISSION)
    }

    private companion object {
        /** 오버레이 권한 설정 화면 요청 코드. */
        const val OVERLAY_PERMISSION = 1

        /** 화면 캡처(MediaProjection) 권한 요청 코드. */
        const val SCREEN_CAPTURE_PERMISSION = 2
    }
}

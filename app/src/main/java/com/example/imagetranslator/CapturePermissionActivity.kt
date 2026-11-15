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

@Suppress("DEPRECATION")
class CapturePermissionActivity : Activity() {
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
                    ContextCompat.startForegroundService(
                        this,
                        CaptureOverlayService.startIntent(this, resultCode, data)
                    )
                }
                finish()
            }
        }
    }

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
        const val OVERLAY_PERMISSION = 1
        const val SCREEN_CAPTURE_PERMISSION = 2
    }
}

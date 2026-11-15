package com.example.imagetranslator

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Rect
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.view.WindowManager
import android.widget.Toast
import androidx.core.app.ServiceCompat
import androidx.core.content.IntentCompat
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

@AndroidEntryPoint
class CaptureOverlayService : Service() {
    @Inject internal lateinit var recognizer: RegionRecognizer
    @Inject internal lateinit var translator: RegionTranslator
    @Inject internal lateinit var languagePacks: LanguagePackManager

    private val handler = Handler(Looper.getMainLooper())
    private var overlay: CaptureOverlay? = null
    private var projection: MediaProjection? = null
    private var capture: SelectedRegionCapture? = null
    private var liveSession: LiveTranslationSession? = null
    private var state: CaptureState = CaptureState.Ready
    private var packStatuses = LanguagePack.entries.associateWith { PackStatus.AVAILABLE }

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            stopSelf()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (isRunning) return START_NOT_STICKY

        val data = intent?.let { IntentCompat.getParcelableExtra(it, EXTRA_DATA, Intent::class.java) }
        if (intent == null || data == null || !Settings.canDrawOverlays(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            val foregroundType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            } else {
                0
            }
            ServiceCompat.startForeground(
                this, NOTIFICATION_ID, buildNotification(), foregroundType
            )
            val manager = getSystemService(MediaProjectionManager::class.java)
            val session = checkNotNull(
                manager.getMediaProjection(intent.getIntExtra(EXTRA_CODE, Activity.RESULT_CANCELED), data)
            )
            projection = session
            session.registerCallback(projectionCallback, handler)
            val windows = CaptureOverlay(this).also { overlay = it }
            capture = SelectedRegionCapture(session, windows.screenGeometry(), handler)
            windows.render(state, ::dispatch)
            isRunning = true
            languagePacks.restore { pack ->
                if (packStatuses[pack] == PackStatus.AVAILABLE) updatePack(pack, PackStatus.INSTALLED)
            }
        } catch (_: RuntimeException) {
            Toast.makeText(this, R.string.capture_start_failed, Toast.LENGTH_LONG).show()
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        when (state) {
            is CaptureState.Selecting -> transitionTo(CaptureState.Ready)
            is CaptureState.LanguagePacks -> transitionTo(state)
            else -> Unit
        }
    }

    override fun onDestroy() {
        isRunning = false
        stopLiveTranslation()
        handler.removeCallbacksAndMessages(null)
        overlay?.close()
        capture?.close()
        projection?.unregisterCallback(projectionCallback)
        projection?.stop()
        languagePacks.close()
        recognizer.close()
        translator.close()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    private fun dispatch(intent: CaptureIntent) {
        val current = state
        when (intent) {
            CaptureIntent.OpenLanguagePacks -> if (current == CaptureState.Ready) {
                transitionTo(CaptureState.LanguagePacks(packStatuses))
            }
            CaptureIntent.CloseLanguagePacks -> if (current is CaptureState.LanguagePacks) {
                transitionTo(CaptureState.Ready)
            }
            is CaptureIntent.DownloadLanguagePack -> if (current is CaptureState.LanguagePacks) {
                val status = packStatuses[intent.pack]
                if (status == PackStatus.AVAILABLE || status == PackStatus.FAILED) {
                    updatePack(intent.pack, PackStatus.DOWNLOADING)
                    languagePacks.download(intent.pack) { installed ->
                        updatePack(intent.pack, if (installed) PackStatus.INSTALLED else PackStatus.FAILED)
                    }
                }
            }
            CaptureIntent.SelectRegion -> if (current == CaptureState.Ready || current is CaptureState.Live) {
                stopLiveTranslation()
                overlay?.let { transitionTo(CaptureState.Selecting(it.screenGeometry())) }
            }
            CaptureIntent.CancelSelection -> if (current is CaptureState.Selecting) {
                transitionTo(CaptureState.Ready)
            }
            is CaptureIntent.SubmitRegion -> if (current is CaptureState.Selecting) {
                startLiveTranslation(current.screen, intent.region)
            }
            CaptureIntent.StopLiveTranslation -> if (current is CaptureState.Live) {
                stopLiveTranslation()
                transitionTo(CaptureState.Ready)
            }
            CaptureIntent.Stop -> stopSelf()
        }
    }

    private fun startLiveTranslation(screen: ScreenGeometry, selection: Rect) {
        val windows = overlay ?: return
        val source = capture ?: return
        if (windows.screenGeometry() != screen) {
            screenChanged()
            return
        }
        val region = Rect(selection)
        if (!region.intersect(0, 0, screen.width, screen.height)) {
            transitionTo(CaptureState.Ready)
            return
        }
        transitionTo(CaptureState.Live(region))
        liveSession = LiveTranslationSession(
            screen, region, source, windows, recognizer, translator, handler,
            enabledPacks = { packStatuses.filterValues { it == PackStatus.INSTALLED }.keys },
            onUpdate = { labels, status ->
                val current = state as? CaptureState.Live
                if (current != null) transitionTo(current.copy(labels = labels, status = status))
            },
            onScreenChanged = ::screenChanged
        ).also { it.start() }
    }

    private fun stopLiveTranslation() {
        liveSession?.close()
        liveSession = null
    }

    private fun updatePack(pack: LanguagePack, status: PackStatus) {
        packStatuses = packStatuses + (pack to status)
        if (state is CaptureState.LanguagePacks) {
            transitionTo(CaptureState.LanguagePacks(packStatuses))
        }
    }

    private fun screenChanged() {
        stopLiveTranslation()
        Toast.makeText(this, R.string.screen_changed, Toast.LENGTH_SHORT).show()
        transitionTo(CaptureState.Ready)
    }

    private fun transitionTo(next: CaptureState) {
        state = next
        try {
            overlay?.render(next, ::dispatch)
        } catch (_: WindowManager.BadTokenException) {
            stopSelf()
        } catch (_: SecurityException) {
            stopSelf()
        }
    }

    private fun buildNotification(): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, getString(R.string.capture_channel), NotificationManager.IMPORTANCE_LOW)
            )
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        val stop = PendingIntent.getService(
            this, 0, Intent(this, CaptureOverlayService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        return builder.setSmallIcon(android.R.drawable.ic_menu_crop)
            .setContentTitle(getString(R.string.capture_running))
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, getString(R.string.stop_capture), stop).build())
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "screen_capture"
        private const val NOTIFICATION_ID = 1
        private const val ACTION_STOP = "com.example.imagetranslator.STOP_CAPTURE"
        private const val EXTRA_CODE = "resultCode"
        private const val EXTRA_DATA = "resultData"

        internal var isRunning = false
            private set

        internal fun startIntent(context: Context, resultCode: Int, data: Intent): Intent =
            Intent(context, CaptureOverlayService::class.java)
                .putExtra(EXTRA_CODE, resultCode)
                .putExtra(EXTRA_DATA, data)
    }
}

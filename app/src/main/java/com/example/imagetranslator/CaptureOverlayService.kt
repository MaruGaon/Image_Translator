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

/**
 * 화면 캡처(`MediaProjection`)와 오버레이 UI(`CaptureOverlay`)를 유지하는 핵심 포그라운드 서비스.
 *
 * 사용자 조작(`CaptureIntent`)을 받아 상태(`CaptureState`)를 전환하고,
 * 선택 영역에 대한 실시간 번역 세션(`LiveTranslationSession`) 및 추가 언어 팩을 관리합니다.
 */
@AndroidEntryPoint
class CaptureOverlayService : Service() {
    /** ML Kit OCR 텍스트 인식기 (Hilt 주입). */
    @Inject internal lateinit var recognizer: RegionRecognizer

    /** ML Kit 언어 감지 및 한국어 번역기 (Hilt 주입). */
    @Inject internal lateinit var translator: RegionTranslator

    /** 중국어·힌디어 선택적 OCR/번역 모델 설치 관리자 (Hilt 주입). */
    @Inject internal lateinit var languagePacks: LanguagePackManager

    /** UI 업데이트 및 주기적 캡처 스케줄링에 사용하는 메인 스레드 핸들러. */
    private val handler = Handler(Looper.getMainLooper())

    /** WindowManager에 Compose 오버레이 창을 추가·제거하는 컨트롤러. */
    private var overlay: CaptureOverlay? = null

    /** 시스템으로부터 발급받은 화면 캡처 세션 객체. */
    private var projection: MediaProjection? = null

    /** 지정된 사각형 영역만 비트맵으로 잘라 캡처하는 헬퍼. */
    private var capture: SelectedRegionCapture? = null

    /** 실시간 번역 루프를 실행하는 현재 활성 세션. */
    private var liveSession: LiveTranslationSession? = null

    /** 서비스의 현재 UI 상태. */
    private var state: CaptureState = CaptureState.Ready

    /** 각 선택적 언어 팩의 설치 상태 맵. */
    private var packStatuses = LanguagePack.entries.associateWith { PackStatus.AVAILABLE }

    /** 시스템 또는 사용자가 화면 공유를 중단했을 때 서비스를 안전 종료하는 콜백. */
    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            stopSelf()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    /**
     * 서비스 시작 진입점.
     * - `ACTION_STOP` 수신 시 서비스를 종료합니다.
     * - 포그라운드 알림을 띄우고 `MediaProjection`, `CaptureOverlay`, `SelectedRegionCapture`를 초기화한 뒤
     *   기존에 설치된 추가 언어 팩 상태를 복원합니다.
     */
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

    /**
     * 화면 회전·해상도 변경 시 영역 선택 중이면 대기 상태로 되돌리고,
     * 언어 팩 패널이 열려 있으면 새 화면 크기에 맞춰 다시 렌더링합니다.
     */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        when (state) {
            is CaptureState.Selecting -> transitionTo(CaptureState.Ready)
            is CaptureState.LanguagePacks -> transitionTo(state)
            else -> Unit
        }
    }

    /**
     * 서비스 종료 시 실시간 세션, 예약 콜백, 오버레이 창, 가상 디스플레이,
     * MediaProjection 및 ML Kit 클라이언트를 모두 해제합니다.
     */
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

    /**
     * 오버레이 UI에서 전달된 사용자 의도(`CaptureIntent`)를 현재 상태에 따라 처리합니다.
     */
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

    /**
     * 사용자가 드래그한 영역(`selection`)을 화면 경계로 보정한 뒤
     * `LiveTranslationSession`을 생성해 실시간 번역 루프를 시작합니다.
     */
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

    /** 현재 실행 중인 실시간 번역 세션을 정리하고 참조를 비웁니다. */
    private fun stopLiveTranslation() {
        liveSession?.close()
        liveSession = null
    }

    /** 특정 언어 팩의 상태를 갱신하고, 언어 팩 패널이 열려 있으면 즉시 UI에 반영합니다. */
    private fun updatePack(pack: LanguagePack, status: PackStatus) {
        packStatuses = packStatuses + (pack to status)
        if (state is CaptureState.LanguagePacks) {
            transitionTo(CaptureState.LanguagePacks(packStatuses))
        }
    }

    /** 실시간 번역 도중 화면 크기나 방향이 바뀌었을 때 세션을 중지하고 안내 토스트를 띄웁니다. */
    private fun screenChanged() {
        stopLiveTranslation()
        Toast.makeText(this, R.string.screen_changed, Toast.LENGTH_SHORT).show()
        transitionTo(CaptureState.Ready)
    }

    /** 서비스 상태를 변경하고 오버레이에 렌더링합니다. 오버레이 권한이 해제된 경우 서비스를 종료합니다. */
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

    /** 포그라운드 서비스 유지를 위한 상단 알림(종료 버튼 포함)을 생성합니다. */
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
        /** 포그라운드 서비스 알림 채널 ID. */
        private const val CHANNEL_ID = "screen_capture"

        /** 포그라운드 서비스 알림 고유 ID. */
        private const val NOTIFICATION_ID = 1

        /** 알림창 '종료' 버튼 클릭 시 서비스로 전달되는 인텐트 액션. */
        private const val ACTION_STOP = "com.example.imagetranslator.STOP_CAPTURE"

        /** MediaProjection 결과 코드 인텐트 키. */
        private const val EXTRA_CODE = "resultCode"

        /** MediaProjection 권한 데이터 인텐트 키. */
        private const val EXTRA_DATA = "resultData"

        /** 현재 서비스가 활성 실행 중인지 여부 (`CapturePermissionActivity`에서 중복 실행 방지에 사용). */
        internal var isRunning = false
            private set

        /** `MediaProjection` 승인 결과를 담아 서비스를 시작하기 위한 인텐트를 생성합니다. */
        internal fun startIntent(context: Context, resultCode: Int, data: Intent): Intent =
            Intent(context, CaptureOverlayService::class.java)
                .putExtra(EXTRA_CODE, resultCode)
                .putExtra(EXTRA_DATA, data)
    }
}

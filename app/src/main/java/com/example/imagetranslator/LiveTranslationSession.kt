package com.example.imagetranslator

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.os.Handler
import kotlin.math.abs

/**
 * 사용자가 지정한 화면 영역(`region`)을 주기적으로 감시하고,
 * 화면 내용이 바뀔 때만 OCR(`RegionRecognizer`) → 번역(`RegionTranslator`) → 오버레이 갱신을 조율하는 세션.
 *
 * 번역 라벨이 화면에 떠 있는 동안에는 오버레이를 숨기지 않고 패시브 관찰(`observe`)을 수행하며,
 * 변화가 감지됐을 때만 잠깐 오버레이를 숨기고(`readingSource = true`) 깨끗한 원본 프레임을 캡처합니다.
 */
internal class LiveTranslationSession(
    /** 세션 시작 시점의 화면 지오메트리 (중간에 바뀌면 세션을 중단). */
    private val screen: ScreenGeometry,
    /** 감시 및 번역 대상 화면 절대 좌표 영역. */
    private val region: Rect,
    /** 선택 영역 픽셀 캡처 헬퍼. */
    private val capture: SelectedRegionCapture,
    /** 번역 오버레이 창 제어기. */
    private val overlay: CaptureOverlay,
    /** ML Kit OCR 인식기. */
    private val recognizer: RegionRecognizer,
    /** ML Kit 언어 감지 및 한국어 번역기. */
    private val translator: RegionTranslator,
    /** 주기적 샘플링 및 타임아웃 예약에 사용하는 메인 스레드 핸들러. */
    private val handler: Handler,
    /** 최신 번역 라벨 목록과 진행 상태, PC 엔진 사용 여부를 서비스로 전달하는 콜백. */
    private val onUpdate: (List<LiveLabel>, LiveStatus, Boolean) -> Unit,
    /** 화면 회전·크기 변경이 감지되었을 때 호출되는 콜백. */
    private val onScreenChanged: () -> Unit,
    /** 현재 설정된 번역 배경 스타일을 조회하는 공급자. */
    private val backgroundStyleProvider: () -> OverlayBackgroundStyle = { OverlayBackgroundStyle.BLUR },
    /** 현재 설정된 콘텐츠 번역 스타일(웹툰/일반)을 조회하는 공급자. */
    private val contentStyleProvider: () -> TranslationContentStyle = { TranslationContentStyle.WEBTOON },
    /** 현재 설정된 말풍선 인식 범위 모드를 조회하는 공급자. */
    private val bubbleRangeModeProvider: () -> BubbleRangeMode = { BubbleRangeMode.NORMAL }
) {
    /** 세션이 활성 실행 중인지 여부. */
    private var running = false

    /** 사용자가 수동 재번역을 눌러 캐시를 무시하고 강제 재번역해야 하는지 여부. */
    private var forceRefresh = false

    /** 화면 변화 감지로 인해 기존 번역 라벨을 임시로 숨긴 상태인지 여부. */
    private var overlayCleared = false

    /** 직전에 OCR을 수행한 원본 화면 비트맵 (동일 프레임 중복 OCR 방지 및 배경색 샘플링에 사용). */
    private var previousFrame: Bitmap? = null

    /** 오버레이가 표시된 상태에서 직전에 패시브 관찰한 비트맵 (화면 변화 감지용). */
    private var observedFrame: Bitmap? = null

    /** 다음 샘플링에서 오버레이를 숨기고 원본 화면을 읽어야 하는지 여부. */
    private var sourceNeeded = true

    /** 현재 진행 중인 캡처가 원본 읽기(`true`)인지 패시브 관찰(`false`)인지 구분. */
    private var readingSource = false

    /** 오버레이가 다시 그려질 때마다 증가하는 리비전 (렌더링 직후의 자기 자신 변화를 무시하기 위함). */
    private var overlayRevision = 0

    /** 현재 캡처 요청이 시작된 시점의 `overlayRevision`. */
    private var sampleRevision = 0

    /** 가장 최근 OCR로 인식된 텍스트 줄 목록. */
    private var lines = emptyList<RecognizedLine>()

    /** 현재 `lines`에 대응하는 번역 결과 목록 (`null`이면 번역 대기/진행 중). */
    private var translated: List<TranslatedLine>? = null

    /** `RegionTranslator` 번역 요청이 현재 진행 중인지 여부. */
    private var translating = false

    /** 다음 주기 샘플링을 시작하는 예약 작업. */
    private val nextSample = Runnable { sample() }

    /** 캡처 응답이 일정 시간(`CAPTURE_TIMEOUT_MS`) 내에 오지 않을 때 강제 취소하는 타임아웃 작업. */
    private val captureTimeout = Runnable {
        capture.cancel()
        onFrame(null)
    }

    /** 오버레이 숨김이 화면에 반영된 뒤 실제 프레임 캡처를 요청하는 작업. */
    private val readSample = Runnable {
        handler.postDelayed(captureTimeout, CAPTURE_TIMEOUT_MS)
        capture.read(screen, region, ::onFrame)
    }

    /** 실시간 번역 감시 루프를 시작합니다. */
    fun start() {
        running = true
        handler.postDelayed(nextSample, FIRST_SAMPLE_DELAY_MS)
    }

    /** 사용자가 수동 재번역 버튼을 눌렀을 때 캐시를 무시하고 즉시 현재 영역을 다시 캡처·번역합니다. */
    fun refreshNow() {
        if (!running) return
        handler.removeCallbacks(nextSample)
        handler.removeCallbacks(readSample)
        handler.removeCallbacks(captureTimeout)
        capture.cancel()
        previousFrame?.recycle()
        previousFrame = null
        observedFrame?.recycle()
        observedFrame = null
        translated = null
        sourceNeeded = true
        forceRefresh = true
        sample()
    }

    /** 감시 루프를 즉시 중지하고 예약된 핸들러 작업, 캡처, 비트맵 메모리를 모두 해제합니다. */
    fun close() {
        running = false
        handler.removeCallbacks(nextSample)
        handler.removeCallbacks(readSample)
        handler.removeCallbacks(captureTimeout)
        capture.cancel()
        overlay.setSamplingHidden(false)
        previousFrame?.recycle()
        previousFrame = null
        observedFrame?.recycle()
        observedFrame = null
    }

    /**
     * 1회 캡처 사이클을 시작합니다.
     * 원본 프레임이 필요한 경우(`sourceNeeded`)에만 오버레이를 잠시 숨기고 `OVERLAY_SETTLE_MS` 대기 후 캡처합니다.
     */
    private fun sample() {
        if (!running || !checkGeometry()) return
        readingSource = sourceNeeded
        sampleRevision = overlayRevision
        // Keep the translation visible while watching for changes. Hide it only for a source frame.
        val delay = if (readingSource && overlay.setSamplingHidden(true)) OVERLAY_SETTLE_MS else 0L
        handler.postDelayed(readSample, delay)
    }

    /**
     * 캡처된 비트맵 결과를 처리합니다.
     * - 패시브 관찰 모드이면 `observe()`로 화면 변화만 확인합니다.
     * - 원본 읽기 모드이면 직전 프레임과 비교해 변화가 있을 때만 OCR 및 번역을 요청합니다.
     */
    @SuppressLint("ThreadConstraint")
    private fun onFrame(bitmap: Bitmap?) {
        handler.removeCallbacks(captureTimeout)
        if (readingSource) overlay.setSamplingHidden(false)
        if (!running || !checkGeometry()) {
            bitmap?.recycle()
            return
        }
        if (bitmap == null) {
            handler.postDelayed(nextSample, SAMPLE_INTERVAL_MS)
            return
        }

        if (!readingSource) {
            observe(bitmap)
            return
        }
        sourceNeeded = false
        if (previousFrame?.sameAs(bitmap) == true) {
            bitmap.recycle()
            // 관찰 단계에서 라벨을 임시로 지웠는데 실제 원본은 동일하다면 즉시 라벨을 복원합니다.
            if (overlayCleared) {
                overlayCleared = false
                publish()
            }
            handler.postDelayed(nextSample, SAMPLE_INTERVAL_MS)
            return
        }

        if (translator.isPcImageMode) {
            recognizer.recognize(bitmap, bubbleRangeModeProvider()) { recognized ->
                if (!running || !checkGeometry()) {
                    bitmap.recycle()
                    return@recognize
                }
                val hints = recognized.orEmpty()
                translator.translateImage(bitmap, hints) { result ->
                    if (!running || !checkGeometry()) {
                        bitmap.recycle()
                        return@translateImage
                    }
                    previousFrame?.recycle()
                    previousFrame = bitmap
                    if (result == null) {
                        lines = emptyList()
                        translated = null
                        updateOverlay(emptyList(), LiveStatus.INCOMPLETE)
                    } else if (result.typesetBitmap != null) {
                        lines = result.lines.map { it.source }
                        translated = result.lines
                        val fullLabel = LiveLabel(
                            bounds = Rect(0, 0, bitmap.width, bitmap.height),
                            text = "",
                            vertical = false,
                            fontHeightPx = 1,
                            ink = Color.TRANSPARENT,
                            backdrop = result.typesetBitmap
                        )
                        updateOverlay(listOf(fullLabel), LiveStatus.ACTIVE)
                    } else {
                        lines = result.lines.map { it.source }
                        translated = result.lines
                        publish()
                    }
                    handler.postDelayed(nextSample, SAMPLE_INTERVAL_MS)
                }
            }
            return
        }

        recognizer.recognize(bitmap, bubbleRangeModeProvider()) { recognized ->
            if (!running || !checkGeometry()) {
                bitmap.recycle()
                return@recognize
            }
            previousFrame?.recycle()
            previousFrame = bitmap
            if (lines != recognized || translated?.any { it.failed } == true) {
                lines = recognized.orEmpty()
                translated = null
            }
            if (recognized == null) updateOverlay(emptyList(), LiveStatus.INCOMPLETE) else publish()
            requestTranslation()
            handler.postDelayed(nextSample, SAMPLE_INTERVAL_MS)
        }
    }

    /**
     * 번역 오버레이를 유지한 채로 캡처한 프레임을 직전 관찰 프레임과 비교합니다.
     * - 첫 기준 관찰(`observedFrame == null`)이면 기준 프레임만 저장합니다.
     * - 실제 화면 변화가 감지되면 기존 번역 라벨을 즉시 지워 잔상을 없애고 `CHANGE_SETTLE_MS` 후 원본을 다시 캡처합니다.
     */
    private fun observe(bitmap: Bitmap) {
        val previous = observedFrame
        if (sampleRevision != overlayRevision) {
            bitmap.recycle()
            handler.postDelayed(nextSample, SAMPLE_INTERVAL_MS)
            return
        }
        if (previous == null) {
            observedFrame = bitmap
            handler.postDelayed(nextSample, SAMPLE_INTERVAL_MS)
            return
        }
        if (framesSimilar(previous, bitmap)) {
            bitmap.recycle()
            handler.postDelayed(nextSample, SAMPLE_INTERVAL_MS)
            return
        }
        bitmap.recycle()
        sourceNeeded = true
        overlayCleared = true
        updateOverlay(emptyList(), LiveStatus.TRANSLATING)
        handler.postDelayed(nextSample, CHANGE_SETTLE_MS)
    }

    /**
     * 스크롤바 페이드아웃 등 미세한 노이즈로 인해 번역이 지워지지 않도록
     * 격자 샘플링(24×24)으로 유의미한 화면 변화가 없는지 빠르게 검사합니다.
     */
    private fun framesSimilar(a: Bitmap, b: Bitmap): Boolean {
        if (a.sameAs(b)) return true
        if (a.width != b.width || a.height != b.height || a.width == 0 || a.height == 0) return false
        val grid = 24
        var changed = 0
        val total = grid * grid
        for (gy in 0 until grid) {
            val y = ((gy + 0.5f) * a.height / grid).toInt().coerceIn(0, a.height - 1)
            for (gx in 0 until grid) {
                val x = ((gx + 0.5f) * a.width / grid).toInt().coerceIn(0, a.width - 1)
                val p1 = a.getPixel(x, y)
                val p2 = b.getPixel(x, y)
                val diff = abs(Color.red(p1) - Color.red(p2)) +
                    abs(Color.green(p1) - Color.green(p2)) +
                    abs(Color.blue(p1) - Color.blue(p2))
                if (diff > 45) changed++
            }
        }
        // 전체 샘플의 2% 미만 변화는 스크롤바/렌더링 노이즈로 간주
        return changed * 50 < total
    }

    /**
     * 아직 번역되지 않은 `lines`가 있으면 `RegionTranslator`에 번역을 요청합니다.
     * 번역 완료 시점에도 동일한 `lines`가 유지되고 있으면 오버레이에 반영합니다.
     */
    private fun requestTranslation() {
        if (translating || lines.isEmpty() || translated != null) return
        val request = lines
        val refresh = forceRefresh
        forceRefresh = false
        translating = true
        translator.translate(request, forceRefresh = refresh) { result ->
            if (!running) return@translate
            translating = false
            if (lines == request) {
                translated = result
                publish()
            }
            requestTranslation()
        }
    }

    /** 현재 `lines`와 `translated` 상태를 바탕으로 오버레이 라벨(`buildLiveLabels`)과 상태를 계산해 반영합니다. */
    private fun publish() {
        val result = translated
        val status = when {
            lines.isEmpty() -> LiveStatus.ACTIVE
            result == null -> LiveStatus.TRANSLATING
            result.any { it.failed } -> LiveStatus.INCOMPLETE
            else -> LiveStatus.ACTIVE
        }
        val frame = previousFrame
        val labels = if (frame != null && result != null) {
            buildLiveLabels(
                frame = frame,
                translated = result,
                densityDpi = screen.densityDpi,
                allowOverflowLeft = region.left,
                allowOverflowTop = region.top,
                allowOverflowRight = (screen.width - region.right).coerceAtLeast(0),
                allowOverflowBottom = (screen.height - region.bottom).coerceAtLeast(0),
                backgroundStyle = backgroundStyleProvider(),
                contentStyle = contentStyleProvider(),
                bubbleRangeMode = bubbleRangeModeProvider()
            )
        } else {
            emptyList()
        }
        updateOverlay(labels, status)
    }

    /** 오버레이를 갱신하고 `overlayRevision`을 증가시켜 직전 관찰 프레임을 무효화합니다. */
    private fun updateOverlay(labels: List<LiveLabel>, status: LiveStatus) {
        if (labels.isNotEmpty()) overlayCleared = false
        overlayRevision++
        observedFrame?.recycle()
        observedFrame = null
        onUpdate(labels, status, translator.isUsingPc)
    }

    /** 현재 화면 해상도·회전이 세션 시작 시점과 일치하는지 확인하고, 다르면 세션을 종료합니다. */
    private fun checkGeometry(): Boolean {
        if (overlay.screenGeometry() == screen) return true
        onScreenChanged()
        return false
    }

    private companion object {
        /** 영역 확정 직후 첫 캡처까지의 초기 대기 시간 (ms). */
        const val FIRST_SAMPLE_DELAY_MS = 50L

        /** 오버레이 숨김(`alpha = 0f`)이 컴포지터에 반영될 때까지 기다리는 시간 (ms). */
        const val OVERLAY_SETTLE_MS = 45L

        /** 단일 프레임 캡처 최대 대기 타임아웃 (ms). */
        const val CAPTURE_TIMEOUT_MS = 280L

        /** 화면 변화가 없을 때 다음 관찰까지의 주기 (ms). */
        const val SAMPLE_INTERVAL_MS = 600L

        /** 화면 변화 감지 후 스크롤·애니메이션이 안정화되길 기다리는 시간 (ms). */
        const val CHANGE_SETTLE_MS = 80L
    }
}

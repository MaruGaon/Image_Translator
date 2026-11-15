package com.example.imagetranslator

import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Handler

internal class LiveTranslationSession(
    private val screen: ScreenGeometry,
    private val region: Rect,
    private val capture: SelectedRegionCapture,
    private val overlay: CaptureOverlay,
    private val recognizer: RegionRecognizer,
    private val translator: RegionTranslator,
    private val handler: Handler,
    private val enabledPacks: () -> Set<LanguagePack>,
    private val onUpdate: (List<LiveLabel>, LiveStatus) -> Unit,
    private val onScreenChanged: () -> Unit
) {
    private var running = false
    private var previousFrame: Bitmap? = null
    private var observedFrame: Bitmap? = null
    private var sourceNeeded = true
    private var readingSource = false
    private var overlayRevision = 0
    private var sampleRevision = 0
    private var previousPacks = emptySet<LanguagePack>()
    private var lines = emptyList<RecognizedLine>()
    private var translated: List<TranslatedLine>? = null
    private var translating = false

    private val nextSample = Runnable { sample() }
    private val captureTimeout = Runnable {
        capture.cancel()
        onFrame(null)
    }
    private val readSample = Runnable {
        handler.postDelayed(captureTimeout, CAPTURE_TIMEOUT_MS)
        capture.read(screen, region, ::onFrame)
    }

    fun start() {
        running = true
        handler.postDelayed(nextSample, FIRST_SAMPLE_DELAY_MS)
    }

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

    private fun sample() {
        if (!running || !checkGeometry()) return
        readingSource = sourceNeeded
        sampleRevision = overlayRevision
        // Keep the translation visible while watching for changes. Hide it only for a source frame.
        val delay = if (readingSource && overlay.setSamplingHidden(true)) OVERLAY_SETTLE_MS else 0L
        handler.postDelayed(readSample, delay)
    }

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
        val packs = enabledPacks()
        if (packs == previousPacks && previousFrame?.sameAs(bitmap) == true) {
            bitmap.recycle()
            handler.postDelayed(nextSample, SAMPLE_INTERVAL_MS)
            return
        }

        recognizer.recognize(bitmap, packs) { recognized ->
            if (!running || !checkGeometry()) {
                bitmap.recycle()
                return@recognize
            }
            previousFrame?.recycle()
            previousFrame = bitmap
            previousPacks = packs
            if (lines != recognized || translated?.any { it.failed } == true) {
                lines = recognized.orEmpty()
                translated = null
            }
            if (recognized == null) updateOverlay(emptyList(), LiveStatus.INCOMPLETE) else publish()
            requestTranslation()
            handler.postDelayed(nextSample, SAMPLE_INTERVAL_MS)
        }
    }

    private fun observe(bitmap: Bitmap) {
        if (sampleRevision != overlayRevision || observedFrame?.sameAs(bitmap) == true) {
            bitmap.recycle()
            handler.postDelayed(nextSample, SAMPLE_INTERVAL_MS)
            return
        }
        // Verify the first observation after repainting too, in case the source moved while we drew it.
        observedFrame?.recycle()
        observedFrame = bitmap
        sourceNeeded = true
        handler.postDelayed(nextSample, CHANGE_SETTLE_MS)
    }

    private fun requestTranslation() {
        if (translating || lines.isEmpty() || translated != null) return
        val request = lines
        translating = true
        translator.translate(request) { result ->
            if (!running) return@translate
            translating = false
            if (lines == request) {
                translated = result
                publish()
            }
            requestTranslation()
        }
    }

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
            buildLiveLabels(frame, result, screen.densityDpi)
        } else {
            emptyList()
        }
        updateOverlay(labels, status)
    }

    private fun updateOverlay(labels: List<LiveLabel>, status: LiveStatus) {
        overlayRevision++
        observedFrame?.recycle()
        observedFrame = null
        onUpdate(labels, status)
    }

    private fun checkGeometry(): Boolean {
        if (overlay.screenGeometry() == screen) return true
        onScreenChanged()
        return false
    }

    private companion object {
        const val FIRST_SAMPLE_DELAY_MS = 150L
        const val OVERLAY_SETTLE_MS = 65L
        const val CAPTURE_TIMEOUT_MS = 650L
        const val SAMPLE_INTERVAL_MS = 1100L
        const val CHANGE_SETTLE_MS = 200L
    }
}

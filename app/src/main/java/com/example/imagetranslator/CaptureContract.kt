package com.example.imagetranslator

import android.graphics.Rect

internal sealed interface CaptureState {
    data object Ready : CaptureState
    data class LanguagePacks(val statuses: Map<LanguagePack, PackStatus>) : CaptureState
    data class Selecting(val screen: ScreenGeometry) : CaptureState
    data class Live(
        val region: Rect,
        val labels: List<LiveLabel> = emptyList(),
        val status: LiveStatus = LiveStatus.ACTIVE
    ) : CaptureState
}

internal enum class LiveStatus { ACTIVE, TRANSLATING, INCOMPLETE }

internal sealed interface CaptureIntent {
    data object SelectRegion : CaptureIntent
    data object OpenLanguagePacks : CaptureIntent
    data object CloseLanguagePacks : CaptureIntent
    data class DownloadLanguagePack(val pack: LanguagePack) : CaptureIntent
    data object CancelSelection : CaptureIntent
    data class SubmitRegion(val region: Rect) : CaptureIntent
    data object StopLiveTranslation : CaptureIntent
    data object Stop : CaptureIntent
}

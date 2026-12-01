package com.example.imagetranslator

import android.graphics.Rect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 상태·모델 데이터 클래스([CaptureState], [ScreenGeometry], [RecognizedLine], [TranslatedLine])의
 * 기본값 및 동등성(변경 감지에 사용되는 `equals`/`copy`) 계약을 검증하는 단위 테스트.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CaptureContractTest {

    @Test
    fun captureStateLive_defaultsToEmptyLabelsAndActiveStatus() {
        val region = Rect(10, 20, 200, 120)
        val live = CaptureState.Live(region)

        assertEquals(region, live.region)
        assertTrue(live.labels.isEmpty())
        assertEquals(LiveStatus.ACTIVE, live.status)
    }

    @Test
    fun screenGeometry_detectsRotationOrDimensionChangeByEquality() {
        val portrait = ScreenGeometry(1080, 2316, 450, 0)
        val samePortrait = ScreenGeometry(1080, 2316, 450, 0)
        val rotated = portrait.copy(width = 2316, height = 1080, rotation = 1)
        val densityChanged = portrait.copy(densityDpi = 480)

        assertEquals(portrait, samePortrait)
        assertNotEquals(portrait, rotated)
        assertNotEquals(portrait, densityChanged)
    }

    @Test
    fun recognizedAndTranslatedLine_defaultsAreConsistent() {
        val recognized = RecognizedLine("Hello", Rect(0, 0, 50, 20), "en")
        assertFalse(recognized.vertical)

        val untranslated = TranslatedLine(recognized)
        assertNull(untranslated.korean)
        assertFalse(untranslated.failed)

        val failed = TranslatedLine(recognized, failed = true)
        assertNull(failed.korean)
        assertTrue(failed.failed)
    }
}

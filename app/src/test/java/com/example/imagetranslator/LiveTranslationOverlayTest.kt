package com.example.imagetranslator

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * [buildLiveLabels]의 라벨 겹침 방지, 최소 높이 보정, 원문 동일 텍스트 스킵,
 * 세로쓰기 판별 및 배경 대비 글자색 추출 로직을 검증하는 단위 테스트.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LiveTranslationOverlayTest {

    private fun solidFrame(width: Int = 400, height: Int = 300, color: Int = Color.BLACK): Bitmap =
        Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }

    @Test
    fun buildLiveLabels_skipsNullAndIdenticalTranslations() {
        val frame = solidFrame()
        val lines = listOf(
            TranslatedLine(RecognizedLine("한국어", Rect(10, 10, 100, 40), "ko"), korean = null),
            TranslatedLine(RecognizedLine("OK", Rect(10, 50, 100, 80), "en"), korean = "OK"),
            TranslatedLine(RecognizedLine("Hello", Rect(10, 100, 120, 130), "en"), korean = "안녕하세요")
        )

        val labels = buildLiveLabels(frame, lines, densityDpi = 160)

        assertEquals(1, labels.size)
        assertEquals("안녕하세요", labels[0].text)
        frame.recycle()
    }

    @Test
    fun buildLiveLabels_preventsOverlapBetweenCloselyStackedLines() {
        val frame = solidFrame()
        val lines = listOf(
            TranslatedLine(RecognizedLine("Line 1", Rect(20, 40, 260, 62), "en"), korean = "첫 번째 줄"),
            TranslatedLine(RecognizedLine("Line 2", Rect(20, 64, 260, 86), "en"), korean = "두 번째 줄"),
            TranslatedLine(RecognizedLine("Line 3", Rect(20, 88, 260, 110), "en"), korean = "세 번째 줄")
        )

        val labels = buildLiveLabels(frame, lines, densityDpi = 320)

        assertEquals(3, labels.size)
        for (i in labels.indices) {
            for (j in i + 1 until labels.size) {
                assertFalse(
                    "Labels $i (${labels[i].bounds}) and $j (${labels[j].bounds}) should not overlap",
                    Rect.intersects(labels[i].bounds, labels[j].bounds)
                )
            }
        }
        frame.recycle()
    }

    @Test
    fun buildLiveLabels_expandsTinyHorizontalLineToAtLeastMinHeight() {
        val frame = solidFrame()
        val densityDpi = 160 // 16dp == 16px
        val tinyLine = TranslatedLine(
            RecognizedLine("Hi", Rect(40, 100, 120, 108), "en"),
            korean = "안녕"
        )

        val labels = buildLiveLabels(frame, listOf(tinyLine), densityDpi = densityDpi)

        assertEquals(1, labels.size)
        assertTrue(labels[0].bounds.height() >= 16)
        assertTrue(labels[0].fontHeightPx >= 16)
        frame.recycle()
    }

    @Test
    fun buildLiveLabels_detectsVerticalLineFromAspectRatio() {
        val frame = solidFrame()
        val tallLine = TranslatedLine(
            RecognizedLine("縦書き", Rect(50, 20, 80, 200), "ja", vertical = false),
            korean = "세로쓰기"
        )

        val labels = buildLiveLabels(frame, listOf(tallLine), densityDpi = 160)

        assertEquals(1, labels.size)
        assertTrue(labels[0].vertical)
        frame.recycle()
    }

    @Test
    fun buildLiveLabels_choosesContrastingInkOnDarkAndLightBackgrounds() {
        val darkFrame = solidFrame(color = Color.BLACK)
        val lightFrame = solidFrame(color = Color.WHITE)
        val line = TranslatedLine(RecognizedLine("Test", Rect(30, 30, 180, 70), "en"), korean = "테스트")

        val darkLabels = buildLiveLabels(darkFrame, listOf(line), densityDpi = 160)
        val lightLabels = buildLiveLabels(lightFrame, listOf(line), densityDpi = 160)

        assertEquals(Color.WHITE, darkLabels[0].ink)
        assertEquals(Color.BLACK, lightLabels[0].ink)
        darkFrame.recycle()
        lightFrame.recycle()
    }
}

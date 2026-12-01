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
 * [buildLiveLabels]의 경계값, 클리핑, 겹침 방지, 밀도별 최소 높이, 세로쓰기 판별,
 * 배경 패치 크기 및 대비 글자색 추출을 세부적으로 검증하는 단위 테스트.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LiveTranslationOverlayTest {

    private fun solidFrame(width: Int = 400, height: Int = 300, color: Int = Color.BLACK): Bitmap =
        Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }

    @Test
    fun buildLiveLabels_returnsEmptyForEmptyInput() {
        val frame = solidFrame()
        assertTrue(buildLiveLabels(frame, emptyList(), densityDpi = 160).isEmpty())
        frame.recycle()
    }

    @Test
    fun buildLiveLabels_skipsNullIdenticalNullBoundsAndOutOfFrameLines() {
        val frame = solidFrame(width = 400, height = 300)
        val lines = listOf(
            TranslatedLine(RecognizedLine("한국어", Rect(10, 10, 100, 40), "ko"), korean = null),
            TranslatedLine(RecognizedLine("OK", Rect(10, 50, 100, 80), "en"), korean = "OK"),
            TranslatedLine(RecognizedLine("NoBounds", null, "en"), korean = "좌표없음"),
            TranslatedLine(RecognizedLine("Outside", Rect(450, 350, 550, 390), "en"), korean = "화면밖"),
            TranslatedLine(RecognizedLine("Hello", Rect(10, 100, 120, 130), "en"), korean = "안녕하세요")
        )

        val labels = buildLiveLabels(frame, lines, densityDpi = 160)

        assertEquals(1, labels.size)
        assertEquals("안녕하세요", labels[0].text)
        frame.recycle()
    }

    @Test
    fun buildLiveLabels_clipsPartiallyOutOfBoundsRegionInsideFrame() {
        val frame = solidFrame(width = 200, height = 100)
        val edgeLine = TranslatedLine(
            RecognizedLine("Edge", Rect(-30, -15, 80, 25), "en"),
            korean = "경계선"
        )

        val labels = buildLiveLabels(frame, listOf(edgeLine), densityDpi = 160)

        assertEquals(1, labels.size)
        val bounds = labels[0].bounds
        assertTrue(bounds.left >= 0)
        assertTrue(bounds.top >= 0)
        assertTrue(bounds.right <= frame.width)
        assertTrue(bounds.bottom <= frame.height)
        frame.recycle()
    }

    @Test
    fun buildLiveLabels_preventsOverlapAcrossFiveCloselyStackedLines() {
        val frame = solidFrame(width = 400, height = 400)
        val lines = (0 until 5).map { i ->
            val top = 20 + i * 24
            TranslatedLine(
                RecognizedLine("Line $i", Rect(20, top, 280, top + 20), "en"),
                korean = "번역된 줄 $i"
            )
        }

        val labels = buildLiveLabels(frame, lines, densityDpi = 320)

        assertEquals(5, labels.size)
        for (i in labels.indices) {
            for (j in i + 1 until labels.size) {
                assertFalse(
                    "Labels $i (${labels[i].bounds}) and $j (${labels[j].bounds}) must not intersect",
                    Rect.intersects(labels[i].bounds, labels[j].bounds)
                )
            }
        }
        frame.recycle()
    }

    @Test
    fun buildLiveLabels_dropsFullyCoveredDuplicateRegionWithoutOverlapping() {
        val frame = solidFrame(width = 400, height = 300)
        val outer = TranslatedLine(RecognizedLine("Outer text", Rect(20, 20, 300, 120), "en"), korean = "바깥 문장")
        val inner = TranslatedLine(RecognizedLine("Inner", Rect(60, 40, 200, 80), "en"), korean = "안쪽 문장")

        val labels = buildLiveLabels(frame, listOf(inner, outer), densityDpi = 160)

        assertEquals(1, labels.size)
        assertEquals("바깥 문장", labels[0].text)
        frame.recycle()
    }

    @Test
    fun buildLiveLabels_scalesMinHeightWithDisplayDensity() {
        val frame = solidFrame(width = 400, height = 300)
        val tinyLine = TranslatedLine(RecognizedLine("Hi", Rect(40, 100, 140, 106), "en"), korean = "안녕")

        val mdpiLabels = buildLiveLabels(frame, listOf(tinyLine), densityDpi = 160) // 16dp = 16px
        val xxhdpiLabels = buildLiveLabels(frame, listOf(tinyLine), densityDpi = 480) // 16dp = 48px

        assertTrue(mdpiLabels[0].bounds.height() >= 16)
        assertTrue(mdpiLabels[0].fontHeightPx >= 16)
        assertTrue(xxhdpiLabels[0].bounds.height() >= 48)
        assertTrue(xxhdpiLabels[0].fontHeightPx >= 48)
        frame.recycle()
    }

    @Test
    fun buildLiveLabels_detectsVerticalOnlyWhenMultiCharAndTallAspectRatio() {
        val frame = solidFrame()
        val multiCharTall = TranslatedLine(
            RecognizedLine("縦書き", Rect(50, 20, 80, 200), "ja", vertical = false),
            korean = "세로쓰기"
        )
        val singleCharTall = TranslatedLine(
            RecognizedLine("一", Rect(150, 20, 170, 100), "ja", vertical = false),
            korean = "하나"
        )

        val labels = buildLiveLabels(frame, listOf(multiCharTall, singleCharTall), densityDpi = 160)

        assertEquals(2, labels.size)
        assertTrue(labels.first { it.text == "세로쓰기" }.vertical)
        assertFalse(labels.first { it.text == "하나" }.vertical)
        frame.recycle()
    }

    @Test
    fun buildLiveLabels_choosesContrastingInkAndCapsBackdropResolution() {
        val darkFrame = solidFrame(width = 400, height = 300, color = Color.BLACK)
        val lightFrame = solidFrame(width = 400, height = 300, color = Color.WHITE)
        val line = TranslatedLine(RecognizedLine("Wide text", Rect(20, 40, 360, 120), "en"), korean = "넓은 문장")

        val darkLabel = buildLiveLabels(darkFrame, listOf(line), densityDpi = 160).single()
        val lightLabel = buildLiveLabels(lightFrame, listOf(line), densityDpi = 160).single()

        assertEquals(Color.WHITE, darkLabel.ink)
        assertEquals(Color.BLACK, lightLabel.ink)
        // 배경 패치 샘플링 최대 해상도(40x24) 제한 확인
        assertTrue(darkLabel.backdrop.width <= 40)
        assertTrue(darkLabel.backdrop.height <= 24)
        darkFrame.recycle()
        lightFrame.recycle()
    }

    @Test
    fun buildLiveLabels_extractsSourceInkColorWhenHighContrastPixelsExist() {
        val frame = solidFrame(width = 300, height = 200, color = Color.WHITE)
        // 원문 영역 내부에 뚜렷한 빨간색 글자 픽셀 배치
        for (x in 60 until 180) {
            for (y in 70 until 90) {
                frame.setPixel(x, y, Color.RED)
            }
        }
        val line = TranslatedLine(RecognizedLine("Red", Rect(50, 60, 190, 100), "en"), korean = "빨강")

        val label = buildLiveLabels(frame, listOf(line), densityDpi = 160).single()

        assertEquals(Color.RED, label.ink)
        frame.recycle()
    }
}

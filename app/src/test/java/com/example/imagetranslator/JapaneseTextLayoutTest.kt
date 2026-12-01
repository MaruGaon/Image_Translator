package com.example.imagetranslator

import android.graphics.Rect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * [mergeJapaneseColumns] 및 [orderJapaneseText]의 세부 경계 조건까지 검증하는 단위 테스트.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class JapaneseTextLayoutTest {

    @Test
    fun mergeJapaneseColumns_handlesEmptyInput() {
        assertTrue(mergeJapaneseColumns(emptyList()).isEmpty())
    }

    @Test
    fun mergeJapaneseColumns_combinesAlignedFragmentsAndTrimsWhitespace() {
        val candidates = listOf(
            OcrCandidate(RecognizedLine(" 君 ", Rect(100, 10, 130, 40), "ja"), 0.8f),
            OcrCandidate(RecognizedLine(" の ", Rect(101, 45, 129, 75), "ja"), 0.9f),
            OcrCandidate(RecognizedLine(" 名 ", Rect(100, 80, 130, 110), "ja"), 0.85f)
        )

        val merged = mergeJapaneseColumns(candidates)

        assertEquals(1, merged.size)
        assertEquals("君の名", merged[0].line.text)
        assertTrue(merged[0].line.vertical)
        assertEquals(Rect(100, 10, 130, 110), merged[0].line.bounds)
        assertEquals(0.9f, merged[0].score, 0.001f)
    }

    @Test
    fun mergeJapaneseColumns_allowsSlightVerticalOverlapBetweenGlyphs() {
        // gap = -5px >= -narrowWidth * 0.3f (-9px) -> 병합 허용
        val candidates = listOf(
            OcrCandidate(RecognizedLine("あ", Rect(50, 10, 80, 40), "ja"), 0.8f),
            OcrCandidate(RecognizedLine("い", Rect(50, 35, 80, 65), "ja"), 0.8f)
        )

        val merged = mergeJapaneseColumns(candidates)

        assertEquals(1, merged.size)
        assertEquals("あい", merged[0].line.text)
        assertTrue(merged[0].line.vertical)
    }

    @Test
    fun mergeJapaneseColumns_doesNotMergeWhenVerticalGapExceedsLimit() {
        // width = 30, 허용 최대 gap = 36, 실제 gap = 50 -> 병합 불가
        val candidates = listOf(
            OcrCandidate(RecognizedLine("あ", Rect(50, 10, 80, 40), "ja"), 0.8f),
            OcrCandidate(RecognizedLine("い", Rect(50, 90, 80, 120), "ja"), 0.8f)
        )

        val merged = mergeJapaneseColumns(candidates)

        assertEquals(2, merged.size)
        assertFalse(merged.any { it.line.vertical })
    }

    @Test
    fun mergeJapaneseColumns_doesNotMergeWhenWidthsDifferSignificantly() {
        // narrowWidth(15) < width(40) * 0.55f (22) -> 병합 불가
        val candidates = listOf(
            OcrCandidate(RecognizedLine("大", Rect(50, 10, 90, 50), "ja"), 0.8f),
            OcrCandidate(RecognizedLine("小", Rect(62, 54, 77, 70), "ja"), 0.8f)
        )

        val merged = mergeJapaneseColumns(candidates)

        assertEquals(2, merged.size)
    }

    @Test
    fun mergeJapaneseColumns_doesNotMergeWhenHorizontalCentersDriftTooFar() {
        // width = 30, 중심 허용 편차 = 12px, 실제 편차 = 15px -> 병합 불가
        val candidates = listOf(
            OcrCandidate(RecognizedLine("あ", Rect(50, 10, 80, 40), "ja"), 0.8f),
            OcrCandidate(RecognizedLine("い", Rect(65, 45, 95, 75), "ja"), 0.8f)
        )

        val merged = mergeJapaneseColumns(candidates)

        assertEquals(2, merged.size)
    }

    @Test
    fun mergeJapaneseColumns_splitsTwoParallelVerticalColumnsIndependently() {
        val candidates = listOf(
            OcrCandidate(RecognizedLine("右1", Rect(200, 10, 230, 40), "ja"), 0.8f),
            OcrCandidate(RecognizedLine("左1", Rect(100, 10, 130, 40), "ja"), 0.8f),
            OcrCandidate(RecognizedLine("右2", Rect(200, 45, 230, 75), "ja"), 0.8f),
            OcrCandidate(RecognizedLine("左2", Rect(100, 45, 130, 75), "ja"), 0.8f)
        )

        val merged = mergeJapaneseColumns(candidates)

        assertEquals(2, merged.size)
        assertEquals(setOf("右1右2", "左1左2"), merged.map { it.line.text }.toSet())
        assertTrue(merged.all { it.line.vertical })
    }

    @Test
    fun mergeJapaneseColumns_ignoresWideHorizontalJapaneseAndNonJapaneseAndNullBounds() {
        val wideJa = OcrCandidate(RecognizedLine("横書きテスト", Rect(10, 10, 200, 40), "ja", vertical = false), 0.9f)
        val english = OcrCandidate(RecognizedLine("Hello", Rect(10, 60, 30, 80), "en"), 0.95f)
        val noBounds = OcrCandidate(RecognizedLine("無座標", null, "ja"), 0.7f)

        val merged = mergeJapaneseColumns(listOf(wideJa, english, noBounds))

        assertEquals(3, merged.size)
        assertFalse(merged.any { it.line.vertical })
    }

    @Test
    fun orderJapaneseText_sortsOverlappingVerticalColumnsRightToLeft() {
        val left = RecognizedLine("左열", Rect(40, 20, 70, 200), "ja", vertical = true)
        val middle = RecognizedLine("中열", Rect(100, 20, 130, 200), "ja", vertical = true)
        val right = RecognizedLine("右열", Rect(160, 20, 190, 200), "ja", vertical = true)

        val ordered = orderJapaneseText(listOf(left, right, middle))

        assertEquals(listOf("右열", "中열", "左열"), ordered.map { it.text })
    }

    @Test
    fun orderJapaneseText_keepsNonOverlappingTopAndBottomVerticalGroupsOrderedTopToBottom() {
        val topRight = RecognizedLine("상단우", Rect(160, 10, 190, 100), "ja", vertical = true)
        val topLeft = RecognizedLine("상단좌", Rect(80, 10, 110, 100), "ja", vertical = true)
        val bottomRight = RecognizedLine("하단우", Rect(160, 150, 190, 240), "ja", vertical = true)
        val bottomLeft = RecognizedLine("하단좌", Rect(80, 150, 110, 240), "ja", vertical = true)

        val ordered = orderJapaneseText(listOf(bottomLeft, topLeft, bottomRight, topRight))

        assertEquals(listOf("상단우", "상단좌", "하단우", "하단좌"), ordered.map { it.text })
    }

    @Test
    fun orderJapaneseText_handlesMixedHorizontalVerticalAndNullBounds() {
        val header = RecognizedLine("제목", Rect(20, 10, 200, 35), "ja", vertical = false)
        val colLeft = RecognizedLine("좌열", Rect(40, 50, 70, 180), "ja", vertical = true)
        val colRight = RecognizedLine("우열", Rect(120, 50, 150, 180), "ja", vertical = true)
        val noBounds = RecognizedLine("좌표없음", null, "ja", vertical = false)

        val ordered = orderJapaneseText(listOf(noBounds, colLeft, colRight, header))

        assertEquals(listOf("제목", "우열", "좌열", "좌표없음"), ordered.map { it.text })
    }
}

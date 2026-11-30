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
 * [mergeJapaneseColumns] 및 [orderJapaneseText]의 일본어 세로쓰기 병합·정렬 로직 단위 테스트.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class JapaneseTextLayoutTest {

    @Test
    fun mergeJapaneseColumns_combinesVerticallyAlignedFragmentsIntoOneColumn() {
        val candidates = listOf(
            OcrCandidate(RecognizedLine("君", Rect(100, 10, 130, 40), "ja"), 0.8f),
            OcrCandidate(RecognizedLine("の", Rect(101, 45, 129, 75), "ja"), 0.9f),
            OcrCandidate(RecognizedLine("名", Rect(100, 80, 130, 110), "ja"), 0.85f)
        )

        val merged = mergeJapaneseColumns(candidates)

        assertEquals(1, merged.size)
        assertEquals("君の名", merged[0].line.text)
        assertTrue(merged[0].line.vertical)
        assertEquals(Rect(100, 10, 130, 110), merged[0].line.bounds)
        assertEquals(0.9f, merged[0].score, 0.001f)
    }

    @Test
    fun mergeJapaneseColumns_keepsSeparateColumnsWhenHorizontallyFarApart() {
        val candidates = listOf(
            OcrCandidate(RecognizedLine("あ", Rect(100, 10, 130, 40), "ja"), 0.9f),
            OcrCandidate(RecognizedLine("い", Rect(200, 45, 230, 75), "ja"), 0.9f)
        )

        val merged = mergeJapaneseColumns(candidates)

        assertEquals(2, merged.size)
        assertFalse(merged.any { it.line.vertical })
    }

    @Test
    fun mergeJapaneseColumns_doesNotTouchNonJapaneseLines() {
        val english = OcrCandidate(RecognizedLine("Hello", Rect(10, 10, 30, 30), "en"), 0.95f)
        val merged = mergeJapaneseColumns(listOf(english))

        assertEquals(1, merged.size)
        assertEquals("Hello", merged[0].line.text)
        assertFalse(merged[0].line.vertical)
    }

    @Test
    fun orderJapaneseText_sortsOverlappingVerticalColumnsRightToLeft() {
        val leftColumn = RecognizedLine("左열", Rect(40, 20, 70, 200), "ja", vertical = true)
        val middleColumn = RecognizedLine("中열", Rect(100, 20, 130, 200), "ja", vertical = true)
        val rightColumn = RecognizedLine("右열", Rect(160, 20, 190, 200), "ja", vertical = true)

        val ordered = orderJapaneseText(listOf(leftColumn, rightColumn, middleColumn))

        assertEquals(listOf("右열", "中열", "左열"), ordered.map { it.text })
    }

    @Test
    fun orderJapaneseText_sortsHorizontalLinesTopToBottomLeftToRight() {
        val bottom = RecognizedLine("두번째줄", Rect(10, 100, 200, 130), "en", vertical = false)
        val topRight = RecognizedLine("윗줄오른쪽", Rect(150, 10, 250, 40), "en", vertical = false)
        val topLeft = RecognizedLine("윗줄왼쪽", Rect(10, 10, 120, 40), "en", vertical = false)

        val ordered = orderJapaneseText(listOf(bottom, topRight, topLeft))

        assertEquals(listOf("윗줄왼쪽", "윗줄오른쪽", "두번째줄"), ordered.map { it.text })
    }
}

package com.example.imagetranslator

import android.graphics.Rect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * [mergeHorizontalParagraphs]의 다중 줄 문단 병합(일본어/영어 구분, 간격·크기·언어 분리)을 검증하는 테스트.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RegionParagraphMergeTest {

    @Test
    fun mergeHorizontalParagraphs_combinesJapaneseLinesWithoutSpace() {
        val candidates = listOf(
            OcrCandidate(RecognizedLine("そんなわけ", Rect(20, 10, 180, 40), "ja"), 0.85f),
            OcrCandidate(RecognizedLine("ないだろう！", Rect(20, 46, 190, 76), "ja"), 0.92f)
        )

        val merged = mergeHorizontalParagraphs(candidates)

        assertEquals(1, merged.size)
        assertEquals("そんなわけないだろう！", merged[0].line.text)
        assertEquals(Rect(20, 10, 190, 76), merged[0].line.bounds)
        assertEquals(0.92f, merged[0].score, 0.001f)
        assertFalse(merged[0].line.vertical)
    }

    @Test
    fun mergeHorizontalParagraphs_combinesEnglishLinesWithSpace() {
        val candidates = listOf(
            OcrCandidate(RecognizedLine("This is a", Rect(10, 10, 140, 35), "en"), 0.9f),
            OcrCandidate(RecognizedLine("complete sentence.", Rect(10, 40, 200, 65), "en"), 0.88f)
        )

        val merged = mergeHorizontalParagraphs(candidates)

        assertEquals(1, merged.size)
        assertEquals("This is a complete sentence.", merged[0].line.text)
        assertEquals(Rect(10, 10, 200, 65), merged[0].line.bounds)
    }

    @Test
    fun mergeHorizontalParagraphs_keepsDistantOrDifferentSizedLinesSeparate() {
        val title = OcrCandidate(RecognizedLine("CHAPTER", Rect(10, 10, 200, 60), "en"), 0.9f)
        val body = OcrCandidate(RecognizedLine("small body", Rect(10, 70, 150, 90), "en"), 0.9f)
        val farLine = OcrCandidate(RecognizedLine("far away", Rect(10, 200, 150, 220), "en"), 0.9f)

        val merged = mergeHorizontalParagraphs(listOf(title, body, farLine))

        assertEquals(3, merged.size)
    }

    @Test
    fun mergeHorizontalParagraphs_doesNotMergeKoreanWithForeignLines() {
        val ko = OcrCandidate(RecognizedLine("한국어 제목", Rect(10, 10, 160, 35), "ko"), 0.9f)
        val en = OcrCandidate(RecognizedLine("English subtitle", Rect(10, 40, 190, 65), "en"), 0.9f)

        val merged = mergeHorizontalParagraphs(listOf(ko, en))

        assertEquals(2, merged.size)
    }

    @Test
    fun mergeVerticalBalloons_combinesAdjacentJapaneseColumnsRightToLeftIntoSingleBalloon() {
        val rightCol = OcrCandidate(RecognizedLine("そんな", Rect(120, 20, 150, 140), "ja", vertical = true), 0.9f)
        val leftCol = OcrCandidate(RecognizedLine("わけない", Rect(80, 20, 110, 160), "ja", vertical = true), 0.85f)
        val farCol = OcrCandidate(RecognizedLine("別のセリフ", Rect(240, 20, 270, 150), "ja", vertical = true), 0.8f)

        val merged = mergeVerticalBalloons(listOf(leftCol, rightCol, farCol))

        assertEquals(2, merged.size)
        val balloon = merged.first { it.line.text == "そんなわけない" }
        assertEquals(Rect(80, 20, 150, 160), balloon.line.bounds)
        assertFalse(balloon.line.vertical)
    }

    @Test
    fun mergeHorizontalParagraphs_mergesTwoSideBySideBalloonsIndependently() {
        val left1 = OcrCandidate(RecognizedLine("左の", Rect(20, 20, 120, 45), "ja"), 0.9f)
        val right1 = OcrCandidate(RecognizedLine("右の", Rect(220, 22, 320, 47), "ja"), 0.9f)
        val left2 = OcrCandidate(RecognizedLine("セリフ", Rect(20, 52, 130, 77), "ja"), 0.9f)
        val right2 = OcrCandidate(RecognizedLine("言葉", Rect(220, 54, 310, 79), "zh"), 0.85f)

        val merged = mergeHorizontalParagraphs(listOf(left1, right1, left2, right2))

        assertEquals(2, merged.size)
        assertEquals(setOf("左のセリフ", "右の言葉"), merged.map { it.line.text }.toSet())
    }
}

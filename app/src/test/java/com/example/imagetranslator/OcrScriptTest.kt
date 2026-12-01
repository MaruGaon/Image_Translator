package com.example.imagetranslator

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [OcrScript]의 문자 체계별 경계값 및 예외 문자 판별(`matches`)과 언어 태그 매핑을 검증하는 단위 테스트.
 */
class OcrScriptTest {

    @Test
    fun languageTags_matchExpectedBcp47Codes() {
        assertEquals("ko", OcrScript.KOREAN.languageTag)
        assertEquals("ja", OcrScript.JAPANESE.languageTag)
        assertEquals("zh", OcrScript.CHINESE.languageTag)
    }

    @Test
    fun korean_matchesSyllableAndJamoBoundariesOnly() {
        // 한글 음절 시작/끝, 초성 자모 시작/끝, 호환 자모 시작/끝
        assertTrue(OcrScript.KOREAN.matches('\uAC00')) // '가'
        assertTrue(OcrScript.KOREAN.matches('\uD7A3')) // '힣'
        assertTrue(OcrScript.KOREAN.matches('\u1100')) // 'ᄀ'
        assertTrue(OcrScript.KOREAN.matches('\u11FF'))
        assertTrue(OcrScript.KOREAN.matches('\u3130'))
        assertTrue(OcrScript.KOREAN.matches('\u318F'))

        // 경계 바깥 및 타 언어·기호·공백
        assertFalse(OcrScript.KOREAN.matches('\uABFF'))
        assertFalse(OcrScript.KOREAN.matches('\uD7B0'))
        assertFalse(OcrScript.KOREAN.matches('A'))
        assertFalse(OcrScript.KOREAN.matches('z'))
        assertFalse(OcrScript.KOREAN.matches('あ'))
        assertFalse(OcrScript.KOREAN.matches('漢'))
        assertFalse(OcrScript.KOREAN.matches('0'))
        assertFalse(OcrScript.KOREAN.matches(' '))
        assertFalse(OcrScript.KOREAN.matches('!'))
    }

    @Test
    fun japanese_matchesKanaHalfwidthRepeatMarksAndHan() {
        // 히라가나, 가타카나, 반각 가타카나 경계
        assertTrue(OcrScript.JAPANESE.matches('\u3041')) // 'ぁ'
        assertTrue(OcrScript.JAPANESE.matches('\u3096')) // 'ゖ'
        assertTrue(OcrScript.JAPANESE.matches('\u30A1')) // 'ァ'
        assertTrue(OcrScript.JAPANESE.matches('\u30FA')) // 'ヺ'
        assertTrue(OcrScript.JAPANESE.matches('\uFF66')) // 'ｦ'
        assertTrue(OcrScript.JAPANESE.matches('\uFF9D')) // 'ﾝ'
        // 장음 및 반복 기호
        assertTrue(OcrScript.JAPANESE.matches('ー'))
        assertTrue(OcrScript.JAPANESE.matches('ゝ'))
        assertTrue(OcrScript.JAPANESE.matches('ゞ'))
        assertTrue(OcrScript.JAPANESE.matches('ヽ'))
        assertTrue(OcrScript.JAPANESE.matches('ヾ'))
        assertTrue(OcrScript.JAPANESE.matches('々'))
        // 한자
        assertTrue(OcrScript.JAPANESE.matches('新'))

        // 구두점·타 언어·숫자 제외
        assertFalse(OcrScript.JAPANESE.matches('。'))
        assertFalse(OcrScript.JAPANESE.matches('、'))
        assertFalse(OcrScript.JAPANESE.matches('한'))
        assertFalse(OcrScript.JAPANESE.matches('Z'))
        assertFalse(OcrScript.JAPANESE.matches('9'))
    }

    @Test
    fun chinese_matchesHanBlocksAndExcludesKanaAndHangul() {
        assertTrue(OcrScript.CHINESE.matches('\u3400')) // CJK Extension A
        assertTrue(OcrScript.CHINESE.matches('\u4E00')) // '一'
        assertTrue(OcrScript.CHINESE.matches('\u9FFF'))
        assertTrue(OcrScript.CHINESE.matches('\uF900')) // CJK Compatibility
        assertTrue(OcrScript.CHINESE.matches('中'))
        assertTrue(OcrScript.CHINESE.matches('々'))

        assertFalse(OcrScript.CHINESE.matches('あ'))
        assertFalse(OcrScript.CHINESE.matches('ア'))
        assertFalse(OcrScript.CHINESE.matches('ー'))
        assertFalse(OcrScript.CHINESE.matches('한'))
        assertFalse(OcrScript.CHINESE.matches('A'))
        assertFalse(OcrScript.CHINESE.matches(' '))
    }
}

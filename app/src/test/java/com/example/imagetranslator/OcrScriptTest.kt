package com.example.imagetranslator

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [OcrScript]의 문자 체계별 판별(`matches`) 로직을 검증하는 단위 테스트.
 */
class OcrScriptTest {

    @Test
    fun korean_matchesHangulSyllablesAndJamoOnly() {
        assertTrue(OcrScript.KOREAN.matches('가'))
        assertTrue(OcrScript.KOREAN.matches('힣'))
        assertTrue(OcrScript.KOREAN.matches('ㄱ'))
        assertTrue(OcrScript.KOREAN.matches('ㅏ'))

        assertFalse(OcrScript.KOREAN.matches('A'))
        assertFalse(OcrScript.KOREAN.matches('あ'))
        assertFalse(OcrScript.KOREAN.matches('漢'))
        assertFalse(OcrScript.KOREAN.matches('1'))
    }

    @Test
    fun japanese_matchesHiraganaKatakanaHanAndRepeatMarks() {
        assertTrue(OcrScript.JAPANESE.matches('あ'))
        assertTrue(OcrScript.JAPANESE.matches('ア'))
        assertTrue(OcrScript.JAPANESE.matches('ー'))
        assertTrue(OcrScript.JAPANESE.matches('々'))
        assertTrue(OcrScript.JAPANESE.matches('新'))

        assertFalse(OcrScript.JAPANESE.matches('한'))
        assertFalse(OcrScript.JAPANESE.matches('Z'))
    }

    @Test
    fun chinese_matchesHanCharactersOnly() {
        assertTrue(OcrScript.CHINESE.matches('中'))
        assertTrue(OcrScript.CHINESE.matches('文'))

        assertFalse(OcrScript.CHINESE.matches('あ'))
        assertFalse(OcrScript.CHINESE.matches('ア'))
        assertFalse(OcrScript.CHINESE.matches('한'))
    }
}

package com.example.imagetranslator

import android.graphics.Rect
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * [SecureChannel] 코드 포맷 및 [BluetoothTranslationBridge] JSON 프로토콜·모드 라우팅 검증 테스트.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BluetoothBridgeProtocolTest {

    @Test
    fun secureChannelFormatCode_formats16BytesInto8HexGroups() {
        val code = ByteArray(16) { it.toByte() }
        val formatted = SecureChannel.formatCode(code)

        assertEquals("0001 0203 0405 0607 0809 0a0b 0c0d 0e0f", formatted)
    }

    @Test
    fun encodeTranslateRequest_serializesBlocksAndBoundsForPcBridge() {
        val targets = listOf(
            IndexedValue(0, RecognizedLine("Hello", Rect(10, 20, 100, 50), "en")),
            IndexedValue(2, RecognizedLine("World", Rect(10, 60, 120, 90), "en"))
        )

        val raw = BluetoothTranslationBridge.encodeTranslateRequest("req-1", "en", "ko", targets)
        val json = JSONObject(raw.toString(Charsets.UTF_8))

        assertEquals("req-1", json.getString("requestId"))
        assertEquals("en", json.getString("sourceLang"))
        assertEquals("ko", json.getString("targetLang"))
        assertEquals("Hello\nWorld", json.getString("text"))

        val blocks = json.getJSONArray("blocks")
        assertEquals(2, blocks.length())
        assertEquals(0, blocks.getJSONObject(0).getInt("id"))
        assertEquals("Hello", blocks.getJSONObject(0).getString("text"))
        assertEquals(2, blocks.getJSONObject(1).getInt("id"))
        assertEquals("World", blocks.getJSONObject(1).getString("text"))
        val bounds = blocks.getJSONObject(0).getJSONArray("bounds")
        assertEquals(listOf(10, 20, 100, 50), (0 until 4).map { bounds.getInt(it) })
    }

    @Test
    fun decodeTranslateResponse_parsesPerBlockTranslationsAndError() {
        val okPayload = """
            {
              "requestId": "req-7",
              "ok": true,
              "translatedText": "안녕\n세상",
              "engine": "local-ai:qwen2.5:7b",
              "error": null,
              "blocks": [
                {"id": 0, "translatedText": "안녕"},
                {"id": 2, "translatedText": "세상"}
              ]
            }
        """.trimIndent().toByteArray(Charsets.UTF_8)

        val decoded = BluetoothTranslationBridge.decodeTranslateResponse(okPayload)

        assertEquals("req-7", decoded.requestId)
        assertTrue(decoded.ok)
        assertEquals("local-ai:qwen2.5:7b", decoded.engine)
        assertNull(decoded.error)
        assertEquals("안녕", decoded.blocks[0])
        assertEquals("세상", decoded.blocks[2])
    }

    @Test
    fun bridgeShouldUsePc_followsModeWhenDisconnected() {
        val bridge = BluetoothTranslationBridge()

        bridge.setMode(TranslationMode.AUTO)
        assertFalse(bridge.shouldUsePc())

        bridge.setMode(TranslationMode.MOBILE)
        assertFalse(bridge.shouldUsePc())

        bridge.setMode(TranslationMode.PC)
        assertTrue(bridge.shouldUsePc())
    }

    @Test
    fun hexToBytes_parsesValid32HexAndRejectsInvalidInput() {
        val parsed = BluetoothTranslationBridge.hexToBytes("000102030405060708090a0b0c0d0e0f")
        assertEquals((0..15).map { it.toByte() }, parsed?.toList())

        assertNull(BluetoothTranslationBridge.hexToBytes("1234"))
        assertNull(BluetoothTranslationBridge.hexToBytes("zzzz02030405060708090a0b0c0d0e0f"))
    }
}

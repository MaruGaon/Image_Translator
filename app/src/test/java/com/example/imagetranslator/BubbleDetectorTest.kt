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
 * [BubbleDetector.detectBalloons]가 배경·빈 여백을 제외하고
 * 글자가 들어 있는 말풍선 영역을 정확히 찾아내는지 검증하는 단위 테스트.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BubbleDetectorTest {

    @Test
    fun detectBalloons_findsTwoWhiteBalloonsWithTextOnDarkBackground() {
        val bitmap = Bitmap.createBitmap(400, 300, Bitmap.Config.ARGB_8888)
        fillRect(bitmap, 0, 0, 400, 300, Color.rgb(60, 80, 120))

        // 말풍선 1 (좌상단) + 내부 글자 획
        fillRect(bitmap, 20, 20, 160, 120, Color.WHITE)
        for (x in 45..135 step 15) {
            fillRect(bitmap, x, 40, x + 4, 95, Color.BLACK)
        }

        // 말풍선 2 (우하단) + 내부 글자 획
        fillRect(bitmap, 210, 150, 370, 270, Color.WHITE)
        for (y in 175..245 step 16) {
            fillRect(bitmap, 235, y, 345, y + 4, Color.BLACK)
        }

        // 글자가 없는 빈 흰색 상자 (무시되어야 함)
        fillRect(bitmap, 240, 20, 340, 80, Color.WHITE)

        val balloons = BubbleDetector.detectBalloons(bitmap)

        assertEquals(2, balloons.size)
        assertTrue(balloons.any { Rect.intersects(it, Rect(20, 20, 160, 120)) })
        assertTrue(balloons.any { Rect.intersects(it, Rect(210, 150, 370, 270)) })
        bitmap.recycle()
    }

    private fun fillRect(bitmap: Bitmap, left: Int, top: Int, right: Int, bottom: Int, color: Int) {
        val w = right - left
        val h = bottom - top
        val pixels = IntArray(w * h) { color }
        bitmap.setPixels(pixels, 0, w, left, top, w, h)
    }

    @Test
    fun detectBalloons_returnsEmptyForTinyOrPlainBitmap() {
        val plain = Bitmap.createBitmap(300, 200, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.WHITE)
        }
        assertTrue(BubbleDetector.detectBalloons(plain).isEmpty())
        plain.recycle()
    }

    @Test
    fun areInSameBalloon_returnsTrueWhenUnblockedAndFalseAcrossBorder() {
        val bitmap = Bitmap.createBitmap(300, 300, Bitmap.Config.ARGB_8888)
        fillRect(bitmap, 0, 0, 300, 300, Color.WHITE)
        // 위쪽 말풍선 두 줄 (사이에 경계선 없음)
        val line1 = Rect(40, 40, 180, 65)
        val line2 = Rect(55, 85, 165, 110)
        // 아래쪽 별개 말풍선 (중간 y=140..146 에 검은 컷/말풍선 테두리 존재)
        fillRect(bitmap, 0, 140, 300, 146, Color.BLACK)
        val line3 = Rect(40, 175, 180, 200)

        assertTrue(BubbleDetector.areInSameBalloon(bitmap, line1, line2))
        assertFalse(BubbleDetector.areInSameBalloon(bitmap, line2, line3))
        bitmap.recycle()
    }
}

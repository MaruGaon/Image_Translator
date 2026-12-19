package com.example.imagetranslator

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * 캡처된 이미지에서 웹툰·만화의 말풍선(밝거나 어두운 단색의 닫힌 내부 영역) 사각형들을
 * 외부 라이브러리 없이 빠르게 탐지하는 유틸리티.
 */
internal object BubbleDetector {

    private const val TARGET_GRID_MAX = 240
    private const val MIN_BUBBLE_WIDTH_DP_PX = 32
    private const val MIN_BUBBLE_HEIGHT_DP_PX = 22

    /**
     * `bitmap`에서 글자가 들어 있을 만한 말풍선 영역(`Rect`, 원본 비트맵 좌표) 목록을 반환합니다.
     * - 배경 전체(화면 테두리에 넓게 닿아 전체 면적의 72% 이상을 차지하는 영역)는 제외합니다.
     * - 내부에 고대비 잉크(글자 획) 변화가 일정 비율 이상 있는 영역만 말풍선으로 채택합니다.
     */
    fun detectBalloons(
        bitmap: Bitmap,
        rangeMode: BubbleRangeMode = BubbleRangeMode.NORMAL
    ): List<Rect> {
        val w = bitmap.width
        val h = bitmap.height
        if (w < MIN_BUBBLE_WIDTH_DP_PX || h < MIN_BUBBLE_HEIGHT_DP_PX) return emptyList()

        val maxDim = max(w, h)
        val step = max(1, (maxDim + TARGET_GRID_MAX - 1) / TARGET_GRID_MAX)
        val gw = (w + step - 1) / step
        val gh = (h + step - 1) / step
        if (gw < 6 || gh < 6) return emptyList()

        val total = gw * gh
        val luma = IntArray(total)
        val isLight = BooleanArray(total)
        val isDark = BooleanArray(total)

        for (gy in 0 until gh) {
            val py = min(h - 1, gy * step + step / 2)
            for (gx in 0 until gw) {
                val px = min(w - 1, gx * step + step / 2)
                val c = bitmap.getPixel(px, py)
                val r = Color.red(c)
                val g = Color.green(c)
                val b = Color.blue(c)
                val maxC = max(r, max(g, b))
                val minC = min(r, min(g, b))
                val sat = maxC - minC
                val yVal = (r * 299 + g * 587 + b * 114) / 1000
                val idx = gy * gw + gx
                luma[idx] = yVal
                // 흰색·밝은 회색·연파스텔 톤 말풍선 배경
                if (yVal >= 188 && sat <= 75) isLight[idx] = true
                // 검은색·어두운 강조 말풍선 배경
                if (yVal <= 58 && sat <= 75) isDark[idx] = true
            }
        }

        val maxAreaFraction = when (rangeMode) {
            BubbleRangeMode.COMPACT -> 0.35f
            BubbleRangeMode.NORMAL -> 0.50f
            BubbleRangeMode.WIDE -> 0.72f
        }
        val results = mutableListOf<Rect>()
        results.addAll(findComponents(isLight, luma, gw, gh, step, w, h, expectDarkInk = true, maxAreaFraction = maxAreaFraction))
        results.addAll(findComponents(isDark, luma, gw, gh, step, w, h, expectDarkInk = false, maxAreaFraction = maxAreaFraction))

        // 서로 크게 겹치는 중복 영역 정리 (넓은 순 우선)
        val deduped = mutableListOf<Rect>()
        for (rect in results.sortedByDescending { it.width() * it.height() }) {
            if (deduped.none { overlapsMostly(it, rect) }) {
                deduped.add(rect)
            }
        }
        return deduped
    }

    /**
     * 두 텍스트 사각형(`a`, `b`)이 원본 비트맵에서 검은 말풍선 테두리·컷 경계선으로 가로막히지 않고
     * 동일한 말풍선 내부 배경색으로 이어져 있는지 검사합니다.
     */
    fun areInSameBalloon(bitmap: Bitmap, a: Rect, b: Rect): Boolean {
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0) return false

        val ax = a.centerX().coerceIn(0, w - 1)
        val ay = a.centerY().coerceIn(0, h - 1)
        val bx = b.centerX().coerceIn(0, w - 1)
        val by = b.centerY().coerceIn(0, h - 1)

        // 두 영역 사이의 거리가 이미지 전체 크기에 비해 너무 멀면 다른 말풍선으로 간주
        val distSq = (ax - bx).toLong() * (ax - bx) + (ay - by).toLong() * (ay - by)
        val maxSide = max(w, h).toLong()
        if (distSq > (maxSide * maxSide) / 4L) return false

        // 두 중심을 잇는 직선 및 좌우 약간 오프셋된 경로 중 하나라도 경계선 없이 같은 배경이면 같은 말풍선
        val samples = 18
        val bgA = sampleCornerLuma(bitmap, a)
        val bgB = sampleCornerLuma(bitmap, b)
        if (abs(bgA - bgB) > 45) return false

        val isLightBg = bgA >= 170
        val isDarkBg = bgA <= 75
        if (!isLightBg && !isDarkBg) return false

        // 두 텍스트 박스 사이의 간격 영역(a와 b 사이)에서 경계선(어두운/밝은 컷선)이 가로지르는지 체크
        val offsets = intArrayOf(0, -10, 10)
        for (off in offsets) {
            var blocked = false
            for (i in 1 until samples) {
                val t = i.toFloat() / samples
                val px = (ax + (bx - ax) * t + off).toInt().coerceIn(0, w - 1)
                val py = (ay + (by - ay) * t).toInt().coerceIn(0, h - 1)
                // 텍스트 박스 내부의 글자 자체는 무시하고 박스 바깥 사이 공간만 검사
                if (a.contains(px, py) || b.contains(px, py)) continue
                val yVal = pixelLuma(bitmap.getPixel(px, py))
                if (isLightBg && yVal < 150) {
                    blocked = true
                    break
                }
                if (isDarkBg && yVal > 95) {
                    blocked = true
                    break
                }
            }
            if (!blocked) return true
        }
        return false
    }

    private fun sampleCornerLuma(bitmap: Bitmap, rect: Rect): Int {
        val w = bitmap.width
        val h = bitmap.height
        val xs = intArrayOf(
            rect.left.coerceIn(0, w - 1),
            (rect.right - 1).coerceIn(0, w - 1)
        )
        val ys = intArrayOf(
            rect.top.coerceIn(0, h - 1),
            (rect.bottom - 1).coerceIn(0, h - 1)
        )
        var sum = 0
        var count = 0
        for (x in xs) {
            for (y in ys) {
                sum += pixelLuma(bitmap.getPixel(x, y))
                count++
            }
        }
        return if (count > 0) sum / count else 128
    }

    private fun pixelLuma(c: Int): Int =
        (Color.red(c) * 299 + Color.green(c) * 587 + Color.blue(c) * 114) / 1000

    private fun findComponents(
        mask: BooleanArray,
        luma: IntArray,
        gw: Int,
        gh: Int,
        step: Int,
        origW: Int,
        origH: Int,
        expectDarkInk: Boolean,
        maxAreaFraction: Float
    ): List<Rect> {
        val total = gw * gh
        val visited = BooleanArray(total)
        val queue = IntArray(total)
        val found = mutableListOf<Rect>()
        val minCells = max(12, total / 180)
        val maxCells = (total * maxAreaFraction).toInt()

        for (start in 0 until total) {
            if (!mask[start] || visited[start]) continue
            var head = 0
            var tail = 0
            queue[tail++] = start
            visited[start] = true

            var minX = gw
            var maxX = 0
            var minY = gh
            var maxY = 0
            var count = 0
            var touchesBorder = 0

            while (head < tail) {
                val cur = queue[head++]
                val cx = cur % gw
                val cy = cur / gw
                count++
                if (cx < minX) minX = cx
                if (cx > maxX) maxX = cx
                if (cy < minY) minY = cy
                if (cy > maxY) maxY = cy
                if (cx == 0 || cx == gw - 1 || cy == 0 || cy == gh - 1) touchesBorder++

                val neighbors = intArrayOf(
                    if (cx > 0) cur - 1 else -1,
                    if (cx + 1 < gw) cur + 1 else -1,
                    if (cy > 0) cur - gw else -1,
                    if (cy + 1 < gh) cur + gw else -1
                )
                for (n in neighbors) {
                    if (n >= 0 && mask[n] && !visited[n]) {
                        visited[n] = true
                        queue[tail++] = n
                    }
                }
            }

            if (count < minCells || count > maxCells) continue
            // 화면 가장자리 전체를 감싸는 바깥 배경(여백)은 말풍선에서 제외합니다.
            if (touchesBorder > (gw + gh) / 2 && count > total / 3) continue

            val boxW = (maxX - minX + 1) * step
            val boxH = (maxY - minY + 1) * step
            if (boxW < MIN_BUBBLE_WIDTH_DP_PX || boxH < MIN_BUBBLE_HEIGHT_DP_PX) continue

            // 말풍선 바운딩 박스 내부에 글자 획(반대 밝기 픽셀)이 실제로 존재하는지 확인합니다.
            var inkPixels = 0
            var boxCells = 0
            for (gy in minY..maxY) {
                val rowOff = gy * gw
                for (gx in minX..maxX) {
                    boxCells++
                    val v = luma[rowOff + gx]
                    if (expectDarkInk && v < 155) inkPixels++
                    else if (!expectDarkInk && v > 115) inkPixels++
                }
            }
            val inkRatio = inkPixels.toFloat() / boxCells.coerceAtLeast(1)
            // 글자 없는 빈 여백이나 단순 그림은 제외 (최소 0.8% ~ 최대 60% 잉크 밀도)
            if (inkRatio < 0.008f || inkRatio > 0.60f) continue

            val rect = Rect(
                (minX * step).coerceIn(0, origW),
                (minY * step).coerceIn(0, origH),
                ((maxX + 1) * step).coerceIn(0, origW),
                ((maxY + 1) * step).coerceIn(0, origH)
            )
            if (rect.width() >= MIN_BUBBLE_WIDTH_DP_PX && rect.height() >= MIN_BUBBLE_HEIGHT_DP_PX) {
                found.add(rect)
            }
        }
        return found
    }

    private fun overlapsMostly(a: Rect, b: Rect): Boolean {
        val inter = Rect(a)
        if (!inter.intersect(b)) return false
        val interArea = inter.width().toLong() * inter.height()
        val minArea = min(a.width().toLong() * a.height(), b.width().toLong() * b.height()).coerceAtLeast(1L)
        return interArea.toFloat() / minArea >= 0.6f
    }
}

package com.example.imagetranslator

import android.graphics.Bitmap
import android.graphics.Color as PixelColor
import android.graphics.Paint
import android.graphics.Rect
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.res.ResourcesCompat
import androidx.core.graphics.get
import java.text.BreakIterator
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 오버레이 화면에 그려질 단일 번역 라벨의 렌더링 데이터.
 *
 * @property bounds 선택 영역 비트맵 기준 라벨의 최종 배치 사각형.
 * @property text 출력할 한국어 번역 문자열.
 * @property vertical 세로쓰기 렌더링 여부.
 * @property fontHeightPx 기준 폰트 높이(px).
 * @property ink 원문 픽셀과 배경 대비를 분석해 추출한 글자색(ARGB).
 * @property backdrop 원문을 자연스럽게 가리기 위해 주변 배경색을 블렌딩해 만든 패치 비트맵.
 */
internal data class LiveLabel(
    val bounds: Rect,
    val text: String,
    val vertical: Boolean,
    val fontHeightPx: Int,
    val ink: Int,
    val backdrop: Bitmap,
    val blurPaddingPx: Int = 0,
    val maxFontSp: Float? = 10f
)

/** 겹침 방지 배치 계산 중 원본 위치(`source`)와 확장·조정된 영역(`bounds`)을 함께 보관하는 내부 모델. */
private data class LabelRegion(
    val source: Rect,
    val bounds: Rect,
    val text: String,
    val vertical: Boolean,
    val sourceFontHeightPx: Int
)

/**
 * 번역된 줄 목록(`translated`)과 원본 캡처 프레임(`frame`)으로부터
 * 서로 겹치지 않는 최종 오버레이 라벨(`LiveLabel`) 목록을 생성합니다.
 *
 * 1. 넓은 영역 순으로 원본 위치를 우선 확보(`fitLabel`)합니다.
 * 2. 각 라벨에 여백과 최소 높이(`16dp`)를 적용하되, 이미 배치된 라벨과 `1dp` 간격(`labelGapPx`)을 두고 겹침을 차단합니다.
 */
internal fun buildLiveLabels(
    frame: Bitmap,
    translated: List<TranslatedLine>,
    densityDpi: Int,
    allowOverflowLeft: Int = 0,
    allowOverflowTop: Int = 0,
    allowOverflowRight: Int = 0,
    allowOverflowBottom: Int = 0,
    backgroundStyle: OverlayBackgroundStyle = OverlayBackgroundStyle.BLUR,
    contentStyle: TranslationContentStyle = TranslationContentStyle.WEBTOON,
    bubbleRangeMode: BubbleRangeMode = BubbleRangeMode.NORMAL
): List<LiveLabel> {
    val scale = densityDpi / 160f
    val minHeightPx = (16f * scale).roundToInt().coerceAtLeast(1)
    val labelGapPx = (2f * scale).roundToInt().coerceAtLeast(1)
    // 말풍선 인식 범위 모드에 따라 여유 확장 한계를 조절합니다.
    val overflowDp = when (bubbleRangeMode) {
        BubbleRangeMode.COMPACT -> 6f
        BubbleRangeMode.NORMAL -> 12f
        BubbleRangeMode.WIDE -> 18f
    }
    val overflowLimitPx = (overflowDp * scale).roundToInt()
    val minX = -min(allowOverflowLeft.coerceAtLeast(0), overflowLimitPx)
    val minY = -min(allowOverflowTop.coerceAtLeast(0), overflowLimitPx)
    val maxX = frame.width + min(allowOverflowRight.coerceAtLeast(0), overflowLimitPx)
    val maxY = frame.height + min(allowOverflowBottom.coerceAtLeast(0), overflowLimitPx)

    val candidates = translated.mapNotNull { line ->
        val text = line.korean?.takeUnless { it == line.source.text } ?: return@mapNotNull null
        val bounds = Rect(line.source.bounds ?: return@mapNotNull null)
        if (!bounds.intersect(0, 0, frame.width, frame.height)) return@mapNotNull null

        // 한국어 출력은 일본어/중국어이면서 가로보다 세로가 월등히 긴(3배 이상) 좁은 열일 때만 세로쓰기 적용,
        // 그 외 말풍선·문장은 가독성을 위해 가로쓰기로 출력합니다.
        val isVerticalScript = line.source.languageTag == OcrScript.JAPANESE.languageTag ||
            line.source.languageTag == OcrScript.CHINESE.languageTag
        val vertical = isVerticalScript && line.source.text.length > 1 &&
            (bounds.height() > bounds.width() * 3.0f ||
                (line.source.vertical && bounds.height() >= bounds.width() * 2.5f))
        val sourceFontHeight = line.source.lineHeightPx.takeIf { it > 0 }
            ?: if (vertical) bounds.width() else bounds.height()
        LabelRegion(bounds, bounds, text, vertical, sourceFontHeight)
    }

    // Give each label its source area before allowing nearby labels to use padding.
    val regions = mutableListOf<LabelRegion>()
    for (candidate in candidates.sortedByDescending { it.bounds.area() }) {
        val free = fitLabel(candidate.bounds, candidate.source, regions.map { it.bounds }) ?: continue
        regions.add(candidate.copy(bounds = free))
    }

    val labels = mutableListOf<LiveLabel>()
    for ((index, region) in regions.withIndex()) {
        val bounds = region.bounds
        val fontHeight = region.sourceFontHeightPx.coerceAtLeast(1)
        // 말풍선 인식 범위 모드에 맞춰 원문 덮기 여백을 조절합니다.
        val (minPadDp, maxPadDp, divisor) = when (bubbleRangeMode) {
            BubbleRangeMode.COMPACT -> Triple(3f, 7f, 6)
            BubbleRangeMode.NORMAL -> Triple(6f, 11f, 4)
            BubbleRangeMode.WIDE -> Triple(8f, 16f, 3)
        }
        val minBlurPad = (minPadDp * scale).roundToInt().coerceAtLeast(3)
        val maxBlurPad = (maxPadDp * scale).roundToInt().coerceAtLeast(minBlurPad)
        val padding = (fontHeight / divisor).coerceIn(minBlurPad, maxBlurPad)
        val sidePadding = if (region.vertical) min(padding, (6f * scale).roundToInt().coerceAtLeast(4)) else padding
        val padded = Rect(bounds).apply {
            inset(-sidePadding, -padding)
            if (!region.vertical) {
                val estimatedCharPx = max(fontHeight * 0.65f, 7f * scale)
                val neededWidth = (region.text.length * estimatedCharPx).roundToInt() + sidePadding * 2
                if (neededWidth > width()) {
                    val extraX = min((neededWidth - width() + 1) / 2, overflowLimitPx)
                    inset(-extraX, 0)
                    val linesNeeded = (neededWidth.toFloat() / width().coerceAtLeast(1)).coerceIn(1f, 4f)
                    val targetHeight = max(minHeightPx, (fontHeight * linesNeeded * 1.05f).roundToInt())
                    if (height() < targetHeight) {
                        inset(0, -((targetHeight - height() + 1) / 2))
                    }
                }
                if (height() < minHeightPx) {
                    inset(0, -((minHeightPx - height() + 1) / 2))
                }
            }
            if (!intersect(minX, minY, maxX, maxY)) {
                set(bounds)
            }
        }
        val placedWithGap = labels.map { Rect(it.bounds).apply { inset(-labelGapPx, -labelGapPx) } }
        val occupied = placedWithGap + regions.subList(index + 1, regions.size).map { it.bounds }
        val patch = fitLabel(padded, bounds, occupied)
            ?: fitLabel(bounds, bounds, placedWithGap)
            ?: continue
        // 글자는 패치 안쪽(원문 영역 중심)에 머물도록 블러 여백을 기록합니다.
        val innerPad = min(sidePadding, (patch.width() - bounds.width()).coerceAtLeast(0) / 2)
        labels.add(
            buildLiveLabel(
                frame, region, patch, max(padding, sidePadding), max(fontHeight, minHeightPx), innerPad, backgroundStyle, contentStyle
            )
        )
    }
    return labels
}

/**
 * 희망 영역(`desired`)이 이미 점유된 영역들(`occupied`)과 겹칠 때,
 * 겹치지 않는 상·하·좌·우 분할 사각형 중 원본 영역(`source`)을 가장 많이 포함하는 영역을 선택합니다.
 */
private fun fitLabel(desired: Rect, source: Rect, occupied: List<Rect>): Rect? {
    var free = desired
    for (blocker in occupied) {
        val overlap = Rect(free)
        if (!overlap.intersect(blocker)) continue
        free = listOf(
            Rect(free.left, free.top, overlap.left, free.bottom),
            Rect(overlap.right, free.top, free.right, free.bottom),
            Rect(free.left, free.top, free.right, overlap.top),
            Rect(free.left, overlap.bottom, free.right, free.bottom)
        ).filterNot { it.isEmpty }
            .maxWithOrNull(compareBy<Rect> { part ->
                Rect(part).let { if (it.intersect(source)) it.area() else 0 }
            }.thenBy { it.area() })
            ?: return null
    }
    return free
}

/** 사각형의 넓이(픽셀 수)를 계산합니다. */
private fun Rect.area(): Int = width() * height()

/**
 * 원문 양쪽 바깥 픽셀을 선형 보간해 말풍선 배경색을 복원하고, 저해상도 소프트 블러 느낌의
 * 불투명 배경 패치(`backdrop`)를 생성합니다. 배경과 휘도 차이가 가장 큰 픽셀을 글자색(`ink`)으로 추정합니다.
 */
private fun buildLiveLabel(
    frame: Bitmap,
    region: LabelRegion,
    patch: Rect,
    padding: Int,
    fontHeight: Int,
    blurPaddingPx: Int,
    backgroundStyle: OverlayBackgroundStyle,
    contentStyle: TranslationContentStyle
): LiveLabel {
    val maxFontSp = if (contentStyle == TranslationContentStyle.WEBTOON) 10f else null
    val bounds = region.source
    val vertical = region.vertical
    val sampleWidth = min(patch.width(), 40)
    val sampleHeight = min(patch.height(), 24)
    val pixels = IntArray(sampleWidth * sampleHeight)

    if (backgroundStyle == OverlayBackgroundStyle.WHITE || backgroundStyle == OverlayBackgroundStyle.BLACK) {
        val bgColor = if (backgroundStyle == OverlayBackgroundStyle.WHITE) PixelColor.WHITE else PixelColor.BLACK
        val inkColor = if (backgroundStyle == OverlayBackgroundStyle.WHITE) PixelColor.BLACK else PixelColor.WHITE
        pixels.fill(bgColor)
        return LiveLabel(
            patch, region.text, vertical, fontHeight, inkColor,
            Bitmap.createBitmap(pixels, sampleWidth, sampleHeight, Bitmap.Config.ARGB_8888),
            blurPaddingPx,
            maxFontSp
        )
    }

    var ink = PixelColor.WHITE
    var contrast = 0f

    // 말풍선 영역 전체를 부드럽게 뭉개기 위해 주변 평균 색상을 보조 블러 톤으로 혼합합니다.
    val blurTint = sampleBlurTint(frame, patch)

    for (row in 0 until sampleHeight) {
        for (column in 0 until sampleWidth) {
            val rawX = patch.left + (column + 0.5f).times(patch.width() / sampleWidth.toFloat()).toInt()
            val rawY = patch.top + (row + 0.5f).times(patch.height() / sampleHeight.toFloat()).toInt()
            val x = rawX.coerceIn(0, frame.width - 1)
            val y = rawY.coerceIn(0, frame.height - 1)
            val edgeColor = nearbyColor(frame, bounds, x, y, vertical)
            val background = blendColors(edgeColor, blurTint, 0.35f)
            if (bounds.contains(x, y)) {
                val source = frame[x, y]
                val difference = abs(PixelColor.luminance(source) - PixelColor.luminance(edgeColor))
                if (difference > contrast) {
                    ink = source
                    contrast = difference
                }
            }
            val edgeDistance = min(
                min(rawX - patch.left, patch.right - 1 - rawX),
                min(rawY - patch.top, patch.bottom - 1 - rawY)
            )
            // 외곽 3px만 부드럽게 페이드아웃하고 원문 내부는 100% 불투명하게 완전히 덮습니다.
            val fadeWidth = min(max(padding, 2), 3).toFloat()
            val alpha = (255f * ((edgeDistance + 1f) / fadeWidth).coerceAtMost(1f)).roundToInt()
            pixels[row * sampleWidth + column] = (background and 0x00ffffff) or (alpha shl 24)
        }
    }
    if (contrast < 0.25f) {
        val center = pixels[(sampleHeight / 2) * sampleWidth + sampleWidth / 2]
        ink = if (PixelColor.luminance(center) > 0.45f) PixelColor.BLACK else PixelColor.WHITE
    }
    return LiveLabel(
        patch, region.text, vertical, fontHeight, ink,
        Bitmap.createBitmap(pixels, sampleWidth, sampleHeight, Bitmap.Config.ARGB_8888),
        blurPaddingPx,
        maxFontSp
    )
}

/** 영역 외곽 테두리 주변을 듬성듬성 샘플링해 말풍선 내부를 부드럽게 덮을 대표 배경 톤을 계산합니다. */
private fun sampleBlurTint(frame: Bitmap, patch: Rect): Int {
    val left = patch.left.coerceIn(0, frame.width - 1)
    val right = (patch.right - 1).coerceIn(0, frame.width - 1)
    val top = patch.top.coerceIn(0, frame.height - 1)
    val bottom = (patch.bottom - 1).coerceIn(0, frame.height - 1)
    val midX = ((left + right) / 2).coerceIn(0, frame.width - 1)
    val midY = ((top + bottom) / 2).coerceIn(0, frame.height - 1)
    val samples = intArrayOf(
        frame[left, top], frame[midX, top], frame[right, top],
        frame[left, midY], frame[right, midY],
        frame[left, bottom], frame[midX, bottom], frame[right, bottom]
    )
    var r = 0
    var g = 0
    var b = 0
    for (c in samples) {
        r += PixelColor.red(c)
        g += PixelColor.green(c)
        b += PixelColor.blue(c)
    }
    val n = samples.size
    return PixelColor.rgb(r / n, g / n, b / n)
}

private fun blendColors(a: Int, b: Int, ratioB: Float): Int {
    val t = ratioB.coerceIn(0f, 1f)
    return PixelColor.rgb(
        (PixelColor.red(a) * (1f - t) + PixelColor.red(b) * t).roundToInt(),
        (PixelColor.green(a) * (1f - t) + PixelColor.green(b) * t).roundToInt(),
        (PixelColor.blue(a) * (1f - t) + PixelColor.blue(b) * t).roundToInt()
    )
}

/**
 * 원문 영역(`bounds`)의 양 끝 바깥(가로쓰기는 상·하, 세로쓰기는 좌·우)에서 여러 지점을 샘플링해
 * 인접 글자나 선의 노이즈를 배제한 뒤 `(x, y)` 위치의 배경색을 선형 보간으로 계산합니다.
 */
private fun nearbyColor(frame: Bitmap, bounds: Rect, x: Int, y: Int, vertical: Boolean): Int {
    val before: Int
    val after: Int
    val fraction: Float
    if (vertical) {
        val left = (bounds.left - 4).coerceAtLeast(0)
        val right = (bounds.right + 3).coerceAtMost(frame.width - 1)
        val bx = if (bounds.left > 0) left else right
        val ax = if (bounds.right < frame.width) right else left
        before = medianChannelColor(
            frame[bx, (y - 3).coerceIn(0, frame.height - 1)],
            frame[bx, y],
            frame[bx, (y + 3).coerceIn(0, frame.height - 1)]
        )
        after = medianChannelColor(
            frame[ax, (y - 3).coerceIn(0, frame.height - 1)],
            frame[ax, y],
            frame[ax, (y + 3).coerceIn(0, frame.height - 1)]
        )
        fraction = (x - bounds.left).toFloat() / bounds.width()
    } else {
        val top = (bounds.top - 4).coerceAtLeast(0)
        val bottom = (bounds.bottom + 3).coerceAtMost(frame.height - 1)
        val by = if (bounds.top > 0) top else bottom
        val ay = if (bounds.bottom < frame.height) bottom else top
        before = medianChannelColor(
            frame[(x - 3).coerceIn(0, frame.width - 1), by],
            frame[x, by],
            frame[(x + 3).coerceIn(0, frame.width - 1), by]
        )
        after = medianChannelColor(
            frame[(x - 3).coerceIn(0, frame.width - 1), ay],
            frame[x, ay],
            frame[(x + 3).coerceIn(0, frame.width - 1), ay]
        )
        fraction = (y - bounds.top).toFloat() / bounds.height()
    }
    val weight = fraction.coerceIn(0f, 1f)
    fun blend(start: Int, end: Int) = (start + (end - start) * weight).roundToInt()
    return PixelColor.rgb(
        blend(PixelColor.red(before), PixelColor.red(after)),
        blend(PixelColor.green(before), PixelColor.green(after)),
        blend(PixelColor.blue(before), PixelColor.blue(after))
    )
}

private fun medianChannelColor(c1: Int, c2: Int, c3: Int): Int {
    fun med(a: Int, b: Int, c: Int): Int = when {
        (a in b..c) || (a in c..b) -> a
        (b in a..c) || (b in c..a) -> b
        else -> c
    }
    return PixelColor.rgb(
        med(PixelColor.red(c1), PixelColor.red(c2), PixelColor.red(c3)),
        med(PixelColor.green(c1), PixelColor.green(c2), PixelColor.green(c3)),
        med(PixelColor.blue(c1), PixelColor.blue(c2), PixelColor.blue(c3))
    )
}

/**
 * 계산된 `LiveLabel` 목록을 전체 화면 오버레이 위에 선택 영역 오프셋(`regionLeft`, `regionTop`)을 더해 배치합니다.
 * 가로쓰기는 자동 줄바꿈(`maxLines = 4`)과 최소 `6sp` 자동 크기 조절(`TextAutoSize.StepBased`)을 사용하여
 * 인접 라벨과 겹치지 않으면서도 글자가 잘리지 않게 표시하며, 세로쓰기는 `VerticalTranslation`에 위임합니다.
 */
@Composable
internal fun LiveTranslationOverlay(
    labels: List<LiveLabel>,
    regionLeft: Int = 0,
    regionTop: Int = 0
) {
    val density = LocalDensity.current
    val appFont = remember { FontFamily(Font(R.font.pretendard_medium)) }
    Box(Modifier.fillMaxSize(), contentAlignment = AbsoluteAlignment.TopLeft) {
        for (label in labels) {
            val bounds = label.bounds
            val backdrop = remember(label.backdrop) { label.backdrop.asImageBitmap() }
            Box(
                Modifier.absoluteOffset { IntOffset(regionLeft + bounds.left, regionTop + bounds.top) }
                    .size(with(density) { bounds.width().toDp() }, with(density) { bounds.height().toDp() })
                    .clipToBounds(),
                contentAlignment = Alignment.Center
            ) {
                Image(backdrop, null, Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds)
                if (label.text.isNotEmpty()) {
                    val innerPadDp = with(density) { (label.blurPaddingPx / 2).coerceAtLeast(2).toDp() }
                    if (label.vertical) {
                        VerticalTranslation(label)
                    } else {
                        val minFontSp = 5.5f
                        // 웹툰 번역은 최대 10sp로 제한하고, 일반 번역은 인식된 원문 글자 크기 그대로 사용합니다.
                        val fontLimit = with(density) {
                            val rawSp = (min(label.fontHeightPx, bounds.height()) * 0.85f).toSp().value
                            val cappedSp = label.maxFontSp?.let { cap -> min(rawSp, cap) } ?: rawSp
                            max(minFontSp, cappedSp).sp
                        }
                        BasicText(
                            text = label.text,
                            modifier = Modifier.padding(horizontal = innerPadDp, vertical = 1.dp),
                            style = TextStyle(
                                color = Color(label.ink),
                                fontFamily = appFont,
                                textAlign = TextAlign.Center,
                                platformStyle = PlatformTextStyle(includeFontPadding = false),
                                lineHeightStyle = LineHeightStyle(
                                    alignment = LineHeightStyle.Alignment.Center,
                                    trim = LineHeightStyle.Trim.Both
                                ),
                                shadow = Shadow(
                                    color = if (PixelColor.luminance(label.ink) > 0.5f) Color.Black.copy(alpha = 0.4f)
                                    else Color.White.copy(alpha = 0.35f),
                                    blurRadius = 2f
                                )
                            ),
                            autoSize = TextAutoSize.StepBased(minFontSp.sp, fontLimit, 0.25.sp),
                            maxLines = 8,
                            softWrap = true,
                            overflow = TextOverflow.Clip
                        )
                    }
                }
            }
        }
    }
}

/**
 * 한국어 번역문을 한글 문자 단위(`BreakIterator`)로 분리해 위에서 아래로 세로쓰기 렌더링하는 컴포저블.
 * 인접 줄과 겹치지 않으면서 가독성을 유지하도록 글자 크기를 최소 `6sp` 이상으로 자동 축소합니다.
 */
@Composable
private fun VerticalTranslation(label: LiveLabel) {
    val glyphs = remember(label.text) {
        val text = label.text.trim().replace(Regex("\\s+"), " ")
        val iterator = BreakIterator.getCharacterInstance(Locale.KOREAN).apply { setText(text) }
        buildList {
            var start = iterator.first()
            var end = iterator.next()
            while (end != BreakIterator.DONE) {
                add(text.substring(start, end))
                start = end
                end = iterator.next()
            }
        }
    }
    val context = LocalContext.current
    val appTypeface = remember(context) { ResourcesCompat.getFont(context, R.font.pretendard_medium) }
    val paint = remember(label.ink, appTypeface) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = label.ink
            if (appTypeface != null) typeface = appTypeface
        }
    }
    val inkBounds = remember { Rect() }
    Canvas(Modifier.fillMaxSize().semantics { contentDescription = label.text }) {
        if (glyphs.isEmpty()) return@Canvas

        val rows = glyphs.sumOf { if (it.isBlank()) 0.35 else 1.0 }.toFloat()
        val rowHeight = size.height / rows
        paint.textSize = min(size.width, rowHeight)
        var widest = 1f
        var tallest = 1f
        for (glyph in glyphs) {
            paint.getTextBounds(glyph, 0, glyph.length, inkBounds)
            widest = max(widest, inkBounds.width().toFloat())
            tallest = max(tallest, inkBounds.height().toFloat())
        }
        val fittedPx = (paint.textSize * minOf(0.85f, size.width * 0.85f / widest, rowHeight * 0.85f / tallest))
        val cappedPx = label.maxFontSp?.let { cap -> min(fittedPx, cap.sp.toPx()) } ?: fittedPx
        paint.textSize = cappedPx.coerceAtLeast(5.5f.sp.toPx())

        var top = 0f
        for (glyph in glyphs) {
            if (glyph.isBlank()) {
                top += rowHeight * 0.35f
                continue
            }
            paint.getTextBounds(glyph, 0, glyph.length, inkBounds)
            val x = size.width / 2f - inkBounds.exactCenterX()
            val baseline = top + rowHeight / 2f - inkBounds.exactCenterY()
            clipRect(top = top, bottom = top + rowHeight) {
                drawIntoCanvas { it.nativeCanvas.drawText(glyph, x, baseline, paint) }
            }
            top += rowHeight
        }
    }
}

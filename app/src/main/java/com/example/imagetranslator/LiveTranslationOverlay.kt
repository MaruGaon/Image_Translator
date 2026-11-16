package com.example.imagetranslator

import android.graphics.Bitmap
import android.graphics.Color as PixelColor
import android.graphics.Paint
import android.graphics.Rect
import android.icu.text.BreakIterator
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.fillMaxSize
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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.sp
import androidx.core.graphics.get
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import java.util.Locale

internal data class LiveLabel(
    val bounds: Rect,
    val text: String,
    val vertical: Boolean,
    val fontHeightPx: Int,
    val ink: Int,
    val backdrop: Bitmap
)

private data class LabelRegion(val source: Rect, val bounds: Rect, val text: String, val vertical: Boolean)

internal fun buildLiveLabels(
    frame: Bitmap,
    translated: List<TranslatedLine>,
    densityDpi: Int
): List<LiveLabel> {
    val minHeightPx = (16f * (densityDpi / 160f)).roundToInt().coerceAtLeast(1)
    val labelGapPx = (1f * (densityDpi / 160f)).roundToInt().coerceAtLeast(1)
    val candidates = translated.mapNotNull { line ->
        val text = line.korean?.takeUnless { it == line.source.text } ?: return@mapNotNull null
        val bounds = Rect(line.source.bounds ?: return@mapNotNull null)
        if (!bounds.intersect(0, 0, frame.width, frame.height)) return@mapNotNull null

        val vertical = line.source.vertical ||
            (bounds.height() > bounds.width() * 1.8f && line.source.text.length > 1)
        LabelRegion(bounds, bounds, text, vertical)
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
        val fontHeight = if (region.vertical) bounds.width() else bounds.height()
        val padding = (fontHeight / 4).coerceIn(4, 16)
        val sidePadding = if (region.vertical) min(padding, 2) else padding
        val padded = Rect(bounds).apply {
            inset(-sidePadding, -padding)
            if (!region.vertical && height() < minHeightPx) {
                inset(0, -((minHeightPx - height() + 1) / 2))
            }
            intersect(0, 0, frame.width, frame.height)
        }
        val placedWithGap = labels.map { Rect(it.bounds).apply { inset(-labelGapPx, -labelGapPx) } }
        val occupied = placedWithGap + regions.subList(index + 1, regions.size).map { it.bounds }
        val patch = fitLabel(padded, bounds, occupied)
            ?: fitLabel(bounds, bounds, placedWithGap)
            ?: continue
        labels.add(buildLiveLabel(frame, region, patch, sidePadding, max(fontHeight, minHeightPx)))
    }
    return labels
}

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

private fun Rect.area(): Int = width() * height()

private fun buildLiveLabel(frame: Bitmap, region: LabelRegion, patch: Rect, padding: Int, fontHeight: Int): LiveLabel {
    val bounds = region.source
    val vertical = region.vertical
    val sampleWidth = min(patch.width(), 40)
    val sampleHeight = min(patch.height(), 24)
    val pixels = IntArray(sampleWidth * sampleHeight)
    var ink = PixelColor.WHITE
    var contrast = 0f
    // Blend pixels on opposite sides of the text to cover it without a solid caption box.
    for (row in 0 until sampleHeight) {
        for (column in 0 until sampleWidth) {
            val x = patch.left + (column + 0.5f).times(patch.width() / sampleWidth.toFloat()).toInt()
            val y = patch.top + (row + 0.5f).times(patch.height() / sampleHeight.toFloat()).toInt()
            val background = nearbyColor(frame, bounds, x, y, vertical)
            if (bounds.contains(x, y)) {
                val source = frame[x, y]
                val difference = abs(PixelColor.luminance(source) - PixelColor.luminance(background))
                if (difference > contrast) {
                    ink = source
                    contrast = difference
                }
            }
            val edgeDistance = min(
                min(x - patch.left, patch.right - 1 - x),
                min(y - patch.top, patch.bottom - 1 - y)
            )
            val alpha = (255f * ((edgeDistance + 1f) / max(padding, 2)).coerceAtMost(1f)).roundToInt()
            pixels[row * sampleWidth + column] = (background and 0x00ffffff) or (alpha shl 24)
        }
    }
    if (contrast < 0.25f) {
        val center = pixels[(sampleHeight / 2) * sampleWidth + sampleWidth / 2]
        ink = if (PixelColor.luminance(center) > 0.45f) PixelColor.BLACK else PixelColor.WHITE
    }
    return LiveLabel(
        patch, region.text, vertical, fontHeight, ink,
        Bitmap.createBitmap(pixels, sampleWidth, sampleHeight, Bitmap.Config.ARGB_8888)
    )
}

private fun nearbyColor(frame: Bitmap, bounds: Rect, x: Int, y: Int, vertical: Boolean): Int {
    val before: Int
    val after: Int
    val fraction: Float
    if (vertical) {
        val left = (bounds.left - 4).coerceAtLeast(0)
        val right = (bounds.right + 3).coerceAtMost(frame.width - 1)
        before = frame[if (bounds.left > 0) left else right, y]
        after = frame[if (bounds.right < frame.width) right else left, y]
        fraction = (x - bounds.left).toFloat() / bounds.width()
    } else {
        val top = (bounds.top - 4).coerceAtLeast(0)
        val bottom = (bounds.bottom + 3).coerceAtMost(frame.height - 1)
        before = frame[x, if (bounds.top > 0) top else bottom]
        after = frame[x, if (bounds.bottom < frame.height) bottom else top]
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

@Composable
internal fun LiveTranslationOverlay(labels: List<LiveLabel>) {
    val density = LocalDensity.current
    Box(Modifier.fillMaxSize(), contentAlignment = AbsoluteAlignment.TopLeft) {
        for (label in labels) {
            val bounds = label.bounds
            val backdrop = remember(label.backdrop) { label.backdrop.asImageBitmap() }
            Box(
                Modifier.absoluteOffset { IntOffset(bounds.left, bounds.top) }
                    .size(with(density) { bounds.width().toDp() }, with(density) { bounds.height().toDp() })
                    .clipToBounds(),
                contentAlignment = Alignment.Center
            ) {
                Image(backdrop, null, Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds)
                if (label.vertical) {
                    VerticalTranslation(label)
                } else {
                    val minFontSp = 10f
                    val fontLimit = with(density) {
                        (min(label.fontHeightPx, bounds.height()) * 0.85f).toSp().value
                            .coerceAtLeast(minFontSp).sp
                    }
                    BasicText(
                        text = label.text,
                        style = TextStyle(
                            color = Color(label.ink),
                            textAlign = TextAlign.Center,
                            shadow = Shadow(
                                color = if (PixelColor.luminance(label.ink) > 0.5f) Color.Black.copy(alpha = 0.4f)
                                else Color.White.copy(alpha = 0.35f),
                                blurRadius = 2f
                            )
                        ),
                        autoSize = TextAutoSize.StepBased(minFontSp.sp, fontLimit, 0.25.sp),
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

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
    val paint = remember(label.ink) { Paint(Paint.ANTI_ALIAS_FLAG).apply { color = label.ink } }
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
        paint.textSize = (paint.textSize * minOf(0.85f, size.width * 0.85f / widest, rowHeight * 0.85f / tallest))
            .coerceAtLeast(10.sp.toPx())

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

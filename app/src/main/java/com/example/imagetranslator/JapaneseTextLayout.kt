package com.example.imagetranslator

import android.graphics.Rect
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 일본어 OCR 결과가 세로 한 열을 여러 짧은 조각(심지어 1글자 단위)으로 쪼개 반환하는 경우,
 * 같은 X 중심선 위에 세로로 이어지는 조각들을 하나의 세로쓰기 열(`vertical = true`)로 병합합니다.
 */
internal fun mergeJapaneseColumns(candidates: List<OcrCandidate>): List<OcrCandidate> {
    val (fragments, otherLines) = candidates.partition { (line) ->
        val bounds = line.bounds
        line.languageTag == OcrScript.JAPANESE.languageTag && bounds != null &&
            (line.vertical || bounds.width() <= bounds.height() * 1.3f)
    }
    val remaining = fragments.map { Fragment(it, checkNotNull(it.line.bounds)) }
        .sortedBy { it.bounds.top }
        .toMutableList()
    val combined = otherLines.toMutableList()

    // OCR can return a vertical column as several short lines, including individual glyphs.
    while (remaining.isNotEmpty()) {
        val first = remaining.removeAt(0)
        var last = first
        val bounds = Rect(first.bounds)
        val text = StringBuilder(first.candidate.line.text.trim())
        var score = first.candidate.score
        while (true) {
            val next = remaining.asSequence()
                .takeWhile { it.bounds.top <= last.bounds.bottom + last.bounds.width() * 2 }
                .filter { continuesColumn(first.bounds, last.bounds, it.bounds) }
                .minByOrNull {
                    abs(it.bounds.top - last.bounds.bottom) +
                        2 * abs(it.bounds.exactCenterX() - last.bounds.exactCenterX())
                }
                ?: break
            remaining.remove(next)
            text.append(next.candidate.line.text.trim())
            bounds.union(next.bounds)
            score = max(score, next.candidate.score)
            last = next
        }
        combined.add(
            if (last == first) first.candidate
            else OcrCandidate(
                first.candidate.line.copy(
                    text = text.toString(),
                    bounds = bounds,
                    vertical = true,
                    lineHeightPx = bounds.width()
                ),
                score
            )
        )
    }
    return combined
}

/**
 * 인식된 텍스트 줄들을 읽기 순서대로 정렬합니다.
 * - 가로쓰기 줄은 위→아래, 좌→우 순서로 배치합니다.
 * - 세로 높이가 겹치는 일본어 세로쓰기 열들은 일본어 읽기 방향인 우→좌(`centerX` 내림차순)로 묶어 정렬합니다.
 */
internal fun orderJapaneseText(lines: List<RecognizedLine>): List<RecognizedLine> {
    val readingOrder = lines
        .sortedWith(compareBy({ it.bounds?.top ?: Int.MAX_VALUE }, { it.bounds?.left ?: 0 }))
        .toMutableList()
    return buildList {
        while (readingOrder.isNotEmpty()) {
            val line = readingOrder.removeAt(0)
            val bounds = line.bounds
            if (!line.vertical || bounds == null) {
                add(line)
                continue
            }
            val columns = readingOrder.filter {
                it.vertical && it.bounds != null &&
                    min(bounds.bottom, it.bounds.bottom) > max(bounds.top, it.bounds.top)
            }
            readingOrder.removeAll(columns.toSet())
            addAll((columns + line).sortedByDescending { it.bounds?.centerX() })
        }
    }
}

/**
 * 두 번째 사각형(`next`)이 첫 번째/직전 조각(`first`, `previous`)과 같은 세로 열의 연속인지 판정합니다.
 * 폭 비율(55% 이상), X 중심 편차(40% 이내), 세로 간격(-0.3배 ~ 1.2배)을 검사합니다.
 */
private fun continuesColumn(first: Rect, previous: Rect, next: Rect): Boolean {
    val width = max(previous.width(), next.width())
    val narrowWidth = min(previous.width(), next.width())
    if (narrowWidth < width * 0.55f) return false

    val gap = next.top - previous.bottom
    return next.exactCenterY() > previous.exactCenterY() &&
        abs(next.exactCenterX() - first.exactCenterX()) <= narrowWidth * 0.4f &&
        abs(next.exactCenterX() - previous.exactCenterX()) <= narrowWidth * 0.4f &&
        gap >= -narrowWidth * 0.3f && gap <= width * 1.2f
}

/** 세로 열 병합 과정에서 후보와 영역 사각형을 함께 다루기 위한 내부 래퍼. */
private data class Fragment(val candidate: OcrCandidate, val bounds: Rect)

/**
 * 만화·웹툰 말풍선 안에 나란히 놓인 일본어 세로쓰기 열들을 오른쪽→왼쪽 읽기 순서대로
 * 하나의 문장 후보로 병합합니다.
 * - 세로 높이가 겹치고, 가로 간격이 글자 폭의 `1.5배` 이내이며, 폭 비율이 비슷한 열을 같은 말풍선으로 간주합니다.
 * - 2개 이상의 열이 합쳐진 말풍선은 한국어 다중 줄 가로 출력이 자연스럽도록 `vertical = false`로 전환합니다.
 */
internal fun mergeVerticalBalloons(candidates: List<OcrCandidate>): List<OcrCandidate> {
    val (verticalCols, others) = candidates.partition { (line) ->
        line.vertical && line.bounds != null && line.languageTag == OcrScript.JAPANESE.languageTag
    }
    if (verticalCols.size < 2) return candidates

    // 일본어 세로쓰기 읽기 방향(우 -> 좌) 순으로 정렬
    val remaining = verticalCols.sortedByDescending { it.line.bounds!!.centerX() }.toMutableList()
    val merged = mutableListOf<OcrCandidate>()

    while (remaining.isNotEmpty()) {
        val seed = remaining.removeAt(0)
        val group = mutableListOf(seed)
        val groupBounds = Rect(seed.line.bounds!!)
        val text = StringBuilder(seed.line.text.trim())
        var maxScore = seed.score
        var referenceColWidth = groupBounds.width()

        while (true) {
            val next = remaining.firstOrNull { cand ->
                val b = cand.line.bounds!!
                val lastBounds = group.last().line.bounds!!
                val gapX = lastBounds.left - b.right
                val minW = min(referenceColWidth, b.width()).coerceAtLeast(1)
                val maxW = max(referenceColWidth, b.width()).coerceAtLeast(1)
                val verticalOverlap = min(groupBounds.bottom, b.bottom) > max(groupBounds.top, b.top)
                verticalOverlap &&
                    minW >= maxW * 0.45f &&
                    gapX >= -minW * 0.4f &&
                    gapX <= maxW * 2.0f
            } ?: break

            remaining.remove(next)
            group.add(next)
            text.append(next.line.text.trim())
            val nextBounds = next.line.bounds!!
            groupBounds.union(nextBounds)
            maxScore = max(maxScore, next.score)
            referenceColWidth = (referenceColWidth + nextBounds.width()) / 2
        }

        if (group.size == 1) {
            merged.add(seed)
        } else {
            val avgGlyphHeight = group.map {
                val line = it.line
                if (line.lineHeightPx > 0) line.lineHeightPx else line.bounds!!.width()
            }.average().roundToInt().coerceAtLeast(1)
            merged.add(
                OcrCandidate(
                    RecognizedLine(
                        text = text.toString(),
                        bounds = groupBounds,
                        languageTag = OcrScript.JAPANESE.languageTag,
                        vertical = false,
                        lineHeightPx = avgGlyphHeight
                    ),
                    maxScore
                )
            )
        }
    }
    return merged + others
}

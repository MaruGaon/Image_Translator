package com.example.imagetranslator

import android.graphics.Bitmap
import android.graphics.Rect
import androidx.core.graphics.scale
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import dagger.hilt.android.scopes.ServiceScoped
import javax.inject.Inject
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * OCR로 추출된 텍스트 한 줄의 정보.
 *
 * @property text 인식된 원문 문자열.
 * @property bounds 캡처된 비트맵 기준 텍스트 영역 사각형.
 * @property languageTag 감지된 BCP-47 언어 태그 (예: `"ko"`, `"ja"`, `"en"`, 미확인 시 `""`).
 * @property vertical 일본어 세로쓰기 열인지 여부.
 */
internal data class RecognizedLine(
    val text: String,
    val bounds: Rect?,
    val languageTag: String,
    val vertical: Boolean = false,
    val lineHeightPx: Int = 0
)

/**
 * Google ML Kit Text Recognition을 사용해 캡처 비트맵에서 다국어 텍스트를 인식하는 클래스.
 *
 * 한국어(영문 포함)·일본어·중국어 인식기를 기본으로 병렬 실행한 뒤
 * 중복 영역을 신뢰도 기준으로 병합합니다.
 */
@ServiceScoped
internal class RegionRecognizer @Inject constructor() {
    /** 문자 체계(`OcrScript`)별 ML Kit `TextRecognizer` 인스턴스 캐시. */
    private val clients = mutableMapOf<OcrScript, TextRecognizer>()

    /**
     * 전달된 `bitmap`에서 먼저 말풍선 영역을 탐지하고, 말풍선이 발견되면 각 말풍선별로 잘라(Crop)
     * 고배율 OCR을 실행한 뒤 말풍선 당 1개의 문장으로 통합해 `onResult`로 전달합니다.
     * 말풍선이 없거나 말풍선 내부에서 텍스트가 나오지 않으면 전체 영역 OCR로 안전하게 폴백합니다.
     */
    fun recognize(
        bitmap: Bitmap,
        rangeMode: BubbleRangeMode = BubbleRangeMode.NORMAL,
        onResult: (List<RecognizedLine>?) -> Unit
    ) {
        val balloons = BubbleDetector.detectBalloons(bitmap, rangeMode).take(8)
        if (balloons.isEmpty()) {
            recognizeRegion(bitmap) { lines ->
                onResult(lines?.let { mergeSameBalloonLines(bitmap, it) })
            }
            return
        }

        val perBalloonResults = arrayOfNulls<List<RecognizedLine>>(balloons.size)
        var fullImageLines: List<RecognizedLine>? = null
        var fullImageDone = false
        var remaining = balloons.size + 1
        var anySucceeded = false

        fun tryFinish() {
            if (remaining > 0 || !fullImageDone) return
            finishBalloonRecognition(bitmap, balloons, rangeMode, perBalloonResults, fullImageLines, anySucceeded, onResult)
        }

        // 탐지되지 않은 말풍선(열린 테두리/배경 연결 등)이나 말풍선 밖 대사를 놓치지 않도록 전체 화면 OCR도 병렬 실행합니다.
        recognizeRegion(bitmap) { lines ->
            fullImageLines = lines
            if (lines != null) anySucceeded = true
            fullImageDone = true
            remaining--
            tryFinish()
        }

        balloons.forEachIndexed { index, bubble ->
            val crop = try {
                Bitmap.createBitmap(bitmap, bubble.left, bubble.top, bubble.width(), bubble.height())
            } catch (_: RuntimeException) {
                null
            }
            if (crop == null) {
                remaining--
                tryFinish()
                return@forEachIndexed
            }
            recognizeRegion(crop) { lines ->
                crop.recycle()
                if (lines != null) {
                    anySucceeded = true
                    perBalloonResults[index] = lines
                }
                remaining--
                tryFinish()
            }
        }
    }

    private fun finishBalloonRecognition(
        originalBitmap: Bitmap,
        balloons: List<Rect>,
        rangeMode: BubbleRangeMode,
        perBalloonResults: Array<List<RecognizedLine>?>,
        fullImageLines: List<RecognizedLine>?,
        anySucceeded: Boolean,
        onResult: (List<RecognizedLine>?) -> Unit
    ) {
        if (!anySucceeded) {
            onResult(null)
            return
        }
        val combinedBalloons = mutableListOf<RecognizedLine>()
        val coveredBalloons = mutableListOf<Rect>()
        balloons.indices.forEach { i ->
            val combined = combineBalloonLines(balloons[i], perBalloonResults[i].orEmpty(), rangeMode)
            if (combined != null) {
                combinedBalloons.add(combined)
                coveredBalloons.add(balloons[i])
            }
        }

        // 이미 말풍선 단위로 번역된 영역과 겹치지 않는 전체 화면 텍스트(놓친 말풍선·나레이션)만 보완 병합합니다.
        val extraLines = fullImageLines.orEmpty().filter { line ->
            val b = line.bounds ?: return@filter false
            coveredBalloons.none { covered -> intersectsSignificantly(b, covered) }
        }
        val mergedExtras = mergeSameBalloonLines(originalBitmap, extraLines)
        onResult(orderJapaneseText(combinedBalloons + mergedExtras))
    }

    private fun intersectsSignificantly(textRect: Rect, balloonRect: Rect): Boolean {
        val inter = Rect(textRect)
        if (!inter.intersect(balloonRect)) return false
        val textArea = (textRect.width().toLong() * textRect.height()).coerceAtLeast(1L)
        val interArea = inter.width().toLong() * inter.height()
        return interArea.toFloat() / textArea >= 0.35f
    }

    /**
     * 원본 비트맵 픽셀을 참조해 경계선(컷선/말풍선 테두리) 없이 같은 말풍선 배경 안에 놓인
     * 인접 텍스트 줄들을 하나의 문장으로 합칩니다.
     */
    private fun mergeSameBalloonLines(bitmap: Bitmap, lines: List<RecognizedLine>): List<RecognizedLine> {
        if (lines.size < 2) return lines
        val (translatable, others) = lines.partition {
            it.bounds != null && it.text.any(Char::isLetter) && it.languageTag != OcrScript.KOREAN.languageTag
        }
        if (translatable.size < 2) return lines

        val used = BooleanArray(translatable.size)
        val result = mutableListOf<RecognizedLine>()

        for (i in translatable.indices) {
            if (used[i]) continue
            used[i] = true
            val group = mutableListOf(translatable[i])
            val groupBounds = Rect(translatable[i].bounds!!)

            var expanded = true
            while (expanded) {
                expanded = false
                for (j in translatable.indices) {
                    if (used[j]) continue
                    val cand = translatable[j]
                    val candBounds = cand.bounds!!
                    val sameBalloon = group.any { member ->
                        BubbleDetector.areInSameBalloon(bitmap, member.bounds!!, candBounds)
                    }
                    if (sameBalloon) {
                        used[j] = true
                        group.add(cand)
                        groupBounds.union(candBounds)
                        expanded = true
                    }
                }
            }

            if (group.size == 1) {
                result.add(group.first())
            } else {
                val ordered = orderJapaneseText(group)
                val lang = ordered.map { it.languageTag }
                    .firstOrNull { it.isNotBlank() && it != "und" }
                    .orEmpty()
                val separator = if (lang == OcrScript.JAPANESE.languageTag || lang == OcrScript.CHINESE.languageTag) "" else " "
                val joinedText = ordered.joinToString(separator) { it.text.trim() }.trim()
                val avgLineHeight = ordered.mapNotNull { line ->
                    line.lineHeightPx.takeIf { it > 0 }
                        ?: line.bounds?.let { if (line.vertical) it.width() else it.height() }
                }.takeIf { it.isNotEmpty() }?.average()?.toInt()?.coerceAtLeast(1) ?: 0
                result.add(
                    RecognizedLine(
                        text = joinedText,
                        bounds = groupBounds,
                        languageTag = lang,
                        vertical = false,
                        lineHeightPx = avgLineHeight
                    )
                )
            }
        }
        return orderJapaneseText(result + others)
    }

    /** 단일 말풍선(`bubble`) 내부에서 인식된 줄들을 읽기 순서대로 하나의 문장으로 통합합니다. */
    private fun combineBalloonLines(
        bubble: Rect,
        lines: List<RecognizedLine>,
        rangeMode: BubbleRangeMode
    ): RecognizedLine? {
        val translatable = lines.filter {
            it.text.any(Char::isLetter) && it.languageTag != OcrScript.KOREAN.languageTag
        }
        if (translatable.isEmpty()) return null

        val ordered = orderJapaneseText(translatable)
        val lang = ordered.map { it.languageTag }
            .firstOrNull { it.isNotBlank() && it != "und" }
            .orEmpty()
        val separator = if (lang == OcrScript.JAPANESE.languageTag || lang == OcrScript.CHINESE.languageTag) "" else " "
        val joinedText = ordered.joinToString(separator) { it.text.trim() }.trim()
        if (joinedText.isBlank()) return null

        val textUnion = Rect()
        ordered.forEach { line ->
            line.bounds?.let { b ->
                val shifted = Rect(b).apply { offset(bubble.left, bubble.top) }
                textUnion.union(shifted)
            }
        }
        val avgLineHeight = ordered.mapNotNull { line ->
            line.lineHeightPx.takeIf { it > 0 }
                ?: line.bounds?.let { if (line.vertical) it.width() else it.height() }
        }.takeIf { it.isNotEmpty() }?.average()?.toInt()?.coerceAtLeast(1) ?: 0

        // 말풍선 꼬리가 너무 길어 텍스트 중심이 쏠리지 않도록, 텍스트 영역과 말풍선 내부를 조화롭게 결합합니다.
        val finalBounds = if (textUnion.isEmpty) {
            Rect(bubble)
        } else {
            val textArea = textUnion.width().toLong() * textUnion.height()
            val bubbleArea = bubble.width().toLong() * bubble.height()
            val maxRatio = when (rangeMode) {
                BubbleRangeMode.COMPACT -> 1.5
                BubbleRangeMode.NORMAL -> 2.4
                BubbleRangeMode.WIDE -> 3.5
            }
            if (bubbleArea <= textArea * maxRatio) Rect(bubble) else Rect(textUnion)
        }
        return RecognizedLine(
            text = joinedText,
            bounds = finalBounds,
            languageTag = lang,
            vertical = false,
            lineHeightPx = avgLineHeight
        )
    }

    private fun recognizeRegion(bitmap: Bitmap, onResult: (List<RecognizedLine>?) -> Unit) {
        val scale = ocrScale(bitmap)
        // 작은 글자 인식률을 높이기 위해 일정 크기 이하 비트맵은 2배 업스케일합니다.
        val ocrBitmap = if (scale > 1) {
            bitmap.scale(bitmap.width * scale, bitmap.height * scale)
        } else {
            bitmap
        }
        val input = InputImage.fromBitmap(ocrBitmap, 0)
        val scripts = listOf(OcrScript.KOREAN, OcrScript.JAPANESE, OcrScript.CHINESE)
        val text = scripts.associateWith { client(it).process(input) }
        Tasks.whenAllComplete(text.values).addOnCompleteListener {
            if (ocrBitmap !== bitmap) ocrBitmap.recycle()
            if (text.values.none { it.isSuccessful }) {
                onResult(null)
                return@addOnCompleteListener
            }
            val lines = mergeLines(text.flatMap { (script, task) ->
                if (task.isSuccessful) {
                    val candidates = task.result.textBlocks.flatMap { block ->
                        val blockLines = block.lines.mapNotNull { candidate(it, script, scale) }
                        if (script == OcrScript.JAPANESE) {
                            mergeHorizontalParagraphs(mergeVerticalBalloons(mergeJapaneseColumns(blockLines)))
                        } else {
                            mergeHorizontalParagraphs(blockLines)
                        }
                    }
                    if (script == OcrScript.JAPANESE) {
                        mergeVerticalBalloons(mergeJapaneseColumns(candidates))
                    } else {
                        candidates
                    }
                } else {
                    emptyList()
                }
            })
            onResult(lines)
        }
    }

    /** 작은 캡처 영역의 OCR 정확도를 높이기 위한 업스케일 배율(`2` 또는 `1`)을 결정합니다. */
    private fun ocrScale(bitmap: Bitmap): Int {
        val pixels = bitmap.width.toLong() * bitmap.height.toLong()
        return if (pixels <= 400_000L && max(bitmap.width, bitmap.height) <= 1000) 2 else 1
    }

    /** 생성된 모든 ML Kit OCR 클라이언트를 닫고 캐시를 비웁니다. */
    fun close() {
        clients.values.forEach { it.close() }
        clients.clear()
    }

    /** 지정된 문자 체계(`script`)에 해당하는 ML Kit `TextRecognizer`를 지연 생성해 반환합니다. */
    private fun client(script: OcrScript): TextRecognizer = clients.getOrPut(script) {
        val options = when (script) {
            OcrScript.KOREAN -> KoreanTextRecognizerOptions.Builder().build()
            OcrScript.JAPANESE -> JapaneseTextRecognizerOptions.Builder().build()
            OcrScript.CHINESE -> ChineseTextRecognizerOptions.Builder().build()
        }
        TextRecognition.getClient(options)
    }

    /**
     * ML Kit `Text.Line` 하나를 내부 후보(`OcrCandidate`)로 변환합니다.
     * - 업스케일된 좌표를 원본 비트맵 좌표로 되돌립니다.
     * - 고유 문자 비율과 가나(히라가나/가타카나) 포함 여부로 언어 태그와 가중치(`scriptBonus`)를 산정합니다.
     * - 일본어 세로쓰기 조건을 만족하면 `vertical = true`로 표시하고 심볼 순서를 재정렬합니다.
     */
    private fun candidate(line: Text.Line, script: OcrScript, scale: Int): OcrCandidate? {
        if (line.text.isBlank()) return null
        val letters = line.text.filter(Char::isLetter)
        val matchedCount = letters.count { script.matches(it) }
        val hasNativeScript = matchedCount > 0
        if (script != OcrScript.KOREAN && !hasNativeScript) return null

        val isPredominantlyNative = when {
            letters.isEmpty() -> hasNativeScript
            script == OcrScript.KOREAN -> matchedCount.toFloat() / letters.length >= 0.5f
            script == OcrScript.JAPANESE -> line.text.any(::isKana) || (matchedCount.toFloat() / letters.length >= 0.5f)
            else -> matchedCount.toFloat() / letters.length >= 0.5f
        }

        val bounds = Rect()
        line.boundingBox?.let(bounds::union)
        line.elements.forEach { element -> element.boundingBox?.let(bounds::union) }
        if (scale > 1 && !bounds.isEmpty) {
            bounds.set(
                bounds.left / scale,
                bounds.top / scale,
                (bounds.right + scale - 1) / scale,
                (bounds.bottom + scale - 1) / scale
            )
        }
        val language = if (isPredominantlyNative) {
            script.languageTag
        } else {
            line.recognizedLanguage.takeUnless { it.isBlank() || it == "und" }.orEmpty()
        }
        val scriptBonus = when {
            !hasNativeScript -> 0f
            script == OcrScript.CHINESE || (script == OcrScript.JAPANESE && line.text.none(::isKana)) -> 0.15f
            isPredominantlyNative -> 0.3f
            else -> 0.1f
        }
        val vertical = script == OcrScript.JAPANESE && language == script.languageTag && !bounds.isEmpty &&
            line.text.count { !it.isWhitespace() } > 1 &&
            (bounds.height() > bounds.width() * 1.4f ||
                (bounds.height() > bounds.width() && abs(line.angle) in 60f..120f))
        val text = if (vertical) verticalText(line) else line.text
        val lineHeight = if (vertical) bounds.width() else bounds.height()
        return OcrCandidate(
            RecognizedLine(text, bounds.takeUnless { it.isEmpty }, language, vertical, lineHeight),
            line.confidence + scriptBonus
        )
    }

    /**
     * 세로쓰기 줄 내부의 개별 문자(symbol) 좌표를 위→아래(같은 행에 묶인 숫자는 좌→우) 순서로 재조립합니다.
     */
    private fun verticalText(line: Text.Line): String {
        val symbols = line.elements.flatMap { it.symbols }
        val positioned = symbols.mapNotNull { symbol -> symbol.boundingBox?.let { symbol.text to it } }
        if (positioned.size < 2 || positioned.size != symbols.size ||
            positioned.joinToString("") { it.first }.filterNot(Char::isWhitespace) !=
            line.text.filterNot(Char::isWhitespace)
        ) return line.text

        val byHeight = positioned.sortedBy { it.second.exactCenterY() }
        // Characters sharing one row can be an embedded horizontal number.
        val rows = mutableListOf<MutableList<Pair<String, Rect>>>()
        for (glyph in byHeight) {
            val row = rows.lastOrNull()
            val first = row?.first()?.second
            if (row != null && first != null && glyph.second.exactCenterY() - first.exactCenterY() <
                min(glyph.second.height(), first.height()) * 0.5f
            ) {
                row.add(glyph)
            } else {
                rows.add(mutableListOf(glyph))
            }
        }
        return rows.joinToString("") { row -> row.sortedBy { it.second.left }.joinToString("") { it.first } }
    }

    /**
     * 여러 OCR 엔진에서 나온 후보 목록 중 세로쓰기 열과 높은 점수 후보를 우선 채택하고,
     * 서로 65% 이상 겹치는 중복 인식을 제거한 뒤 읽기 순서로 정렬합니다.
     */
    private fun mergeLines(candidates: List<OcrCandidate>): List<RecognizedLine> {
        val kept = mutableListOf<OcrCandidate>()
        // Preserve reconstructed columns before other OCR scripts can discard their fragments.
        val ordered = candidates.sortedWith(compareByDescending<OcrCandidate> { it.line.vertical }
            .thenByDescending { it.score })
        for (candidate in ordered) {
            if (kept.none { overlaps(it.line, candidate.line) }) kept.add(candidate)
        }
        // 서로 다른 TextBlock으로 쪼개졌더라도 인접한 같은 말풍선 줄들을 한 번 더 통합합니다.
        val balloonMerged = mergeHorizontalParagraphs(kept).map { it.line }
        return orderJapaneseText(balloonMerged)
    }

    /** 두 인식 영역이 가로·세로 모두 65% 이상 겹쳐 같은 텍스트의 중복 인식인지 판정합니다. */
    private fun overlaps(first: RecognizedLine, second: RecognizedLine): Boolean {
        val a = first.bounds
        val b = second.bounds
        if (a == null || b == null) return first.text == second.text
        val intersection = Rect(a)
        if (!intersection.intersect(b)) return false
        if (first.vertical != second.vertical) {
            val covering = if (first.vertical) b else a
            return intersection.width() >= 0.65f * covering.width() &&
                intersection.height() >= 0.65f * covering.height()
        }
        return intersection.width() >= 0.65f * min(a.width(), b.width()) &&
            intersection.height() >= 0.65f * min(a.height(), b.height())
    }
}

/** OCR 후보 줄과 신뢰도 가산 점수를 함께 보관하는 내부 모델. */
internal data class OcrCandidate(val line: RecognizedLine, val score: Float)

/**
 * 같은 문단/말풍선(`TextBlock`) 내부에서 세로로 인접한 가로 줄들을 하나의 연속 문장으로 병합합니다.
 * 좌우로 여러 말풍선이 나란히 있어도 각 말풍선별로 위아래 줄을 정확히 찾아 끝까지 합칩니다.
 */
internal fun mergeHorizontalParagraphs(candidates: List<OcrCandidate>): List<OcrCandidate> {
    if (candidates.size < 2) return candidates
    val (horizontal, others) = candidates.partition { (line) ->
        !line.vertical && line.bounds != null && line.languageTag != OcrScript.KOREAN.languageTag &&
            line.text.any(Char::isLetter)
    }
    if (horizontal.size < 2) return candidates

    val remaining = horizontal.sortedWith(
        compareBy<OcrCandidate> { it.line.bounds!!.top }.thenBy { it.line.bounds!!.left }
    ).toMutableList()
    val merged = mutableListOf<OcrCandidate>()

    while (remaining.isNotEmpty()) {
        var current = remaining.removeAt(0)
        var lastLine = current.line
        var mergedLineCount = 1
        var totalLineHeight = current.line.effectiveLineHeight()

        while (true) {
            val next = remaining.firstOrNull { cand ->
                canMergeParagraphLines(lastLine, cand.line)
            } ?: break

            remaining.remove(next)
            val prevBounds = current.line.bounds!!
            val nextBounds = next.line.bounds!!
            val combinedBounds = Rect(prevBounds).apply { union(nextBounds) }
            val lang = resolveParagraphLanguage(current.line.languageTag, next.line.languageTag)
            val separator = if (lang == OcrScript.JAPANESE.languageTag || lang == OcrScript.CHINESE.languageTag) "" else " "
            val combinedText = current.line.text.trimEnd() + separator + next.line.text.trimStart()
            mergedLineCount++
            totalLineHeight += next.line.effectiveLineHeight()
            lastLine = next.line
            current = OcrCandidate(
                RecognizedLine(
                    text = combinedText,
                    bounds = combinedBounds,
                    languageTag = lang,
                    vertical = false,
                    lineHeightPx = (totalLineHeight / mergedLineCount).coerceAtLeast(1)
                ),
                max(current.score, next.score)
            )
        }
        merged.add(current)
    }
    return merged + others
}

private fun resolveParagraphLanguage(first: String, second: String): String {
    if (first.isBlank()) return second
    if (second.isBlank()) return first
    if ((first == OcrScript.JAPANESE.languageTag && second == OcrScript.CHINESE.languageTag) ||
        (first == OcrScript.CHINESE.languageTag && second == OcrScript.JAPANESE.languageTag)
    ) {
        return OcrScript.JAPANESE.languageTag
    }
    return first
}

private fun RecognizedLine.effectiveLineHeight(): Int {
    if (lineHeightPx > 0) return lineHeightPx
    val b = bounds ?: return 0
    return if (vertical) b.width() else b.height()
}

private fun canMergeParagraphLines(prev: RecognizedLine, next: RecognizedLine): Boolean {
    val a = prev.bounds ?: return false
    val b = next.bounds ?: return false
    if (prev.languageTag == OcrScript.KOREAN.languageTag || next.languageTag == OcrScript.KOREAN.languageTag) {
        if (prev.languageTag != next.languageTag) return false
    }
    val minH = min(a.height(), b.height()).coerceAtLeast(1)
    val maxH = max(a.height(), b.height()).coerceAtLeast(1)
    if (minH < maxH * 0.5f) return false

    val gap = b.top - a.bottom
    if (gap < -minH * 0.45f || gap > minH * 1.9f) return false

    // 두 줄의 가로 범위가 겹치거나 가운데 정렬 오차(글자 높이 0.8배) 이내여야 같은 말풍선/문단으로 간주합니다.
    val horizontalMargin = (maxH * 0.8f).toInt()
    return min(a.right, b.right) + horizontalMargin > max(a.left, b.left)
}

/**
 * 지원하는 OCR 문자 체계 및 해당 ML Kit 언어 태그 정의.
 */
internal enum class OcrScript(val languageTag: String) {
    KOREAN("ko"), JAPANESE("ja"), CHINESE("zh");

    /** 주어진 문자가 이 문자 체계의 고유 문자에 속하는지 판별합니다. */
    fun matches(character: Char): Boolean = when (this) {
        KOREAN -> character in '\u1100'..'\u11ff' || character in '\u3130'..'\u318f' ||
            character in '\uac00'..'\ud7af'
        JAPANESE -> isKana(character) || isHan(character)
        CHINESE -> isHan(character)
    }
}

/** 문자가 일본어 히라가나, 가타카나 또는 장음·반복 기호인지 판별합니다. */
private fun isKana(character: Char): Boolean =
    character in '\u3041'..'\u3096' || character in '\u30a1'..'\u30fa' ||
        character in '\uff66'..'\uff9d' || character in "ーゝゞヽヾ"

/** 문자가 CJK 한자(확장·호환 영역 및 반복 부호 `々` 포함)인지 판별합니다. */
private fun isHan(character: Char): Boolean =
    character in '\u3400'..'\u4dbf' || character in '\u4e00'..'\u9fff' ||
        character in '\uf900'..'\ufaff' || character == '々'

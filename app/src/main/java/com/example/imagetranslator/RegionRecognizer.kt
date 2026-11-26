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
import com.google.mlkit.vision.text.devanagari.DevanagariTextRecognizerOptions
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
    val vertical: Boolean = false
)

/**
 * Google ML Kit Text Recognition을 사용해 캡처 비트맵에서 다국어 텍스트를 인식하는 클래스.
 *
 * 기본으로 한국어(영문 포함)·일본어 인식기를 실행하고, 사용자가 설치한 추가 언어 팩(중국어·힌디어)을
 * 병렬로 실행한 뒤 중복 영역을 신뢰도 기준으로 병합합니다.
 */
@ServiceScoped
internal class RegionRecognizer @Inject constructor() {
    /** 문자 체계(`OcrScript`)별 ML Kit `TextRecognizer` 인스턴스 캐시. */
    private val clients = mutableMapOf<OcrScript, TextRecognizer>()

    /** 선택적 언어 팩의 모듈 설치 확인·요청에 필요한 ML Kit `TextRecognizer`를 반환합니다. */
    fun optionalClient(pack: LanguagePack): TextRecognizer = client(pack.script)

    /**
     * 전달된 `bitmap`에서 활성화된 모든 문자 체계로 OCR을 실행하고,
     * 중복 줄 제거·일본어 세로쓰기 병합·읽기 순서 정렬까지 마친 결과를 `onResult`로 전달합니다.
     * 모든 인식기가 실패하면 `null`을 전달합니다.
     */
    fun recognize(bitmap: Bitmap, enabledPacks: Set<LanguagePack>, onResult: (List<RecognizedLine>?) -> Unit) {
        val scale = ocrScale(bitmap)
        // 작은 글자 인식률을 높이기 위해 일정 크기 이하 비트맵은 2배 업스케일합니다.
        val ocrBitmap = if (scale > 1) {
            bitmap.scale(bitmap.width * scale, bitmap.height * scale)
        } else {
            bitmap
        }
        val input = InputImage.fromBitmap(ocrBitmap, 0)
        val scripts = listOf(OcrScript.KOREAN, OcrScript.JAPANESE) + enabledPacks.map { it.script }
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
                        block.lines.mapNotNull { candidate(it, script, scale) }
                    }
                    if (script == OcrScript.JAPANESE) mergeJapaneseColumns(candidates) else candidates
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
        return if (pixels <= 1_200_000L && max(bitmap.width, bitmap.height) <= 1600) 2 else 1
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
            OcrScript.DEVANAGARI -> DevanagariTextRecognizerOptions.Builder().build()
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
        return OcrCandidate(
            RecognizedLine(text, bounds.takeUnless { it.isEmpty }, language, vertical),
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
        val kept = mutableListOf<RecognizedLine>()
        // Preserve reconstructed columns before other OCR scripts can discard their fragments.
        val ordered = candidates.sortedWith(compareByDescending<OcrCandidate> { it.line.vertical }
            .thenByDescending { it.score })
        for ((line) in ordered) {
            if (kept.none { overlaps(it, line) }) kept.add(line)
        }
        return orderJapaneseText(kept)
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
 * 지원하는 OCR 문자 체계 및 해당 ML Kit 언어 태그 정의.
 */
internal enum class OcrScript(val languageTag: String) {
    KOREAN("ko"), JAPANESE("ja"), CHINESE("zh"), DEVANAGARI("hi");

    /** 주어진 문자가 이 문자 체계의 고유 문자에 속하는지 판별합니다. */
    fun matches(character: Char): Boolean = when (this) {
        KOREAN -> character in '\u1100'..'\u11ff' || character in '\u3130'..'\u318f' ||
            character in '\uac00'..'\ud7af'
        JAPANESE -> isKana(character) || isHan(character)
        CHINESE -> isHan(character)
        DEVANAGARI -> character in '\u0900'..'\u097f' && character.isLetter()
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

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

internal data class RecognizedLine(
    val text: String,
    val bounds: Rect?,
    val languageTag: String,
    val vertical: Boolean = false
)

@ServiceScoped
internal class RegionRecognizer @Inject constructor() {
    private val clients = mutableMapOf<OcrScript, TextRecognizer>()

    fun optionalClient(pack: LanguagePack): TextRecognizer = client(pack.script)

    fun recognize(bitmap: Bitmap, enabledPacks: Set<LanguagePack>, onResult: (List<RecognizedLine>?) -> Unit) {
        val scale = ocrScale(bitmap)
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

    private fun ocrScale(bitmap: Bitmap): Int {
        val pixels = bitmap.width.toLong() * bitmap.height.toLong()
        return if (pixels <= 1_200_000L && max(bitmap.width, bitmap.height) <= 1600) 2 else 1
    }

    fun close() {
        clients.values.forEach { it.close() }
        clients.clear()
    }

    private fun client(script: OcrScript): TextRecognizer = clients.getOrPut(script) {
        val options = when (script) {
            OcrScript.KOREAN -> KoreanTextRecognizerOptions.Builder().build()
            OcrScript.JAPANESE -> JapaneseTextRecognizerOptions.Builder().build()
            OcrScript.CHINESE -> ChineseTextRecognizerOptions.Builder().build()
            OcrScript.DEVANAGARI -> DevanagariTextRecognizerOptions.Builder().build()
        }
        TextRecognition.getClient(options)
    }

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

    private fun mergeLines(candidates: List<OcrCandidate>): List<RecognizedLine> {
        val kept = mutableListOf<RecognizedLine>()
        // Preserve reconstructed columns before other OCR scripts can discard their fragments.
        val ordered = candidates.sortedWith(compareByDescending<OcrCandidate> { it.line.vertical }
            .thenByDescending { it.score })
        for (candidate in ordered) {
            val line = candidate.line
            if (kept.none { overlaps(it, line) }) kept.add(line)
        }
        return orderJapaneseText(kept)
    }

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

internal data class OcrCandidate(val line: RecognizedLine, val score: Float)

internal enum class OcrScript(val languageTag: String) {
    KOREAN("ko"), JAPANESE("ja"), CHINESE("zh"), DEVANAGARI("hi");

    fun matches(character: Char): Boolean = when (this) {
        KOREAN -> character in '\u1100'..'\u11ff' || character in '\u3130'..'\u318f' ||
            character in '\uac00'..'\ud7af'
        JAPANESE -> isKana(character) || isHan(character)
        CHINESE -> isHan(character)
        DEVANAGARI -> character in '\u0900'..'\u097f' && character.isLetter()
    }
}

private fun isKana(character: Char): Boolean =
    character in '\u3041'..'\u3096' || character in '\u30a1'..'\u30fa' ||
        character in '\uff66'..'\uff9d' || character in "ーゝゞヽヾ"

private fun isHan(character: Char): Boolean =
    character in '\u3400'..'\u4dbf' || character in '\u4e00'..'\u9fff' ||
        character in '\uf900'..'\ufaff' || character == '々'

package com.example.imagetranslator

import android.util.LruCache
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.nl.languageid.LanguageIdentification
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import dagger.hilt.android.scopes.ServiceScoped
import javax.inject.Inject

/**
 * OCR 원문 한 줄(`source`)에 대한 한국어 번역 결과 모델.
 *
 * @property source 원본 인식 줄.
 * @property korean 번역된 한국어 텍스트 (이미 한국어이거나 기호만 있거나 실패 시 `null`).
 * @property failed 언어 감지 실패, 모델 다운로드 실패, 번역 예외 등으로 처리에 실패했는지 여부.
 */
internal data class TranslatedLine(
    val source: RecognizedLine,
    val korean: String? = null,
    val failed: Boolean = false
)

/**
 * Google ML Kit 온디바이스 언어 감지(`LanguageIdentification`) 및 번역(`Translation`)을 수행하는 클래스.
 *
 * - 원문 언어별 `Translator` 클라이언트와 모델 다운로드 태스크를 캐시해 중복 다운로드를 방지합니다.
 * - `(원본 언어 코드, 원문)` 키로 최대 256개의 번역 결과를 `LruCache`에 보관해 반복 번역을 생략합니다.
 */
@ServiceScoped
internal class RegionTranslator @Inject constructor() {
    /** OCR 언어 태그가 비어 있거나 `"und"`일 때 문장 언어를 판별하는 ML Kit 언어 감지기. */
    private val identifier = lazy { LanguageIdentification.getClient() }

    /** 원본 언어 코드(`TranslateLanguage`)별 ML Kit 한국어 번역 클라이언트 맵. */
    private val translators = mutableMapOf<String, Translator>()

    /** 언어별 온디바이스 번역 모델 다운로드 진행/완료 태스크 캐시. */
    private val modelDownloads = mutableMapOf<String, Task<Void>>()

    /** `(원본 언어, 원문 텍스트) -> 한국어 번역문` LRU 메모리 캐시 (최대 256건). */
    private val translations = LruCache<Pair<String, String>, String>(256)

    /** 서비스 종료 후 비동기 콜백이 결과를 반영하지 않도록 막는 종료 플래그. */
    private var closed = false

    /**
     * 인식된 모든 줄(`lines`)을 병렬로 한국어 번역하고, 전체 완료 시 `onResult`로 결과를 반환합니다.
     * - 글자가 없는 줄(숫자·기호)은 번역을 건너뜁니다.
     * - 개별 줄의 언어가 판별되지 않으면 선택 영역 전체 텍스트로 추정한 `regionLanguage`를 폴백으로 사용합니다.
     */
    fun translate(lines: List<RecognizedLine>, onResult: (List<TranslatedLine>) -> Unit) {
        val regionLanguage by lazy { identifyLanguage(lines.joinToString(" ") { it.text }) }
        val translations = lines.map { line ->
            when {
                line.text.none(Char::isLetter) -> Tasks.forResult(TranslatedLine(line))
                knownLanguage(line.languageTag) != null -> translateLine(line, line.languageTag)
                else -> identifyLanguage(line.text).continueWithTask { detected ->
                    val tag = detected.result
                    when {
                        tag != null || lines.size == 1 -> translateLine(line, tag)
                        else -> regionLanguage.continueWithTask { translateLine(line, it.result) }
                    }
                }
            }
        }
        Tasks.whenAllComplete(translations).addOnCompleteListener {
            if (!closed) {
                onResult(translations.mapIndexed { index, task ->
                    if (task.isSuccessful) task.result else TranslatedLine(lines[index], failed = true)
                })
            }
        }
    }

    /** 주어진 텍스트의 언어 태그를 ML Kit `LanguageIdentification`으로 비동기 판별합니다. */
    private fun identifyLanguage(text: String): Task<String?> {
        if (closed) return Tasks.forResult(null)
        return identifier.value.identifyLanguage(text).continueWith { task ->
            if (task.isSuccessful) knownLanguage(task.result) else null
        }
    }

    /**
     * 단일 줄(`line`)을 지정된 언어 태그(`tag`)에서 한국어로 번역합니다.
     * 이미 한국어이면 번역 없이 반환하고, 캐시에 있으면 캐시 값을 즉시 반환합니다.
     */
    private fun translateLine(line: RecognizedLine, tag: String?): Task<TranslatedLine> {
        val source = tag?.let(TranslateLanguage::fromLanguageTag)
        if (source == TranslateLanguage.KOREAN) return Tasks.forResult(TranslatedLine(line))
        if (source == null || closed) return Tasks.forResult(TranslatedLine(line, failed = true))

        val key = source to line.text
        translations.get(key)?.let { return Tasks.forResult(TranslatedLine(line, korean = it)) }
        return prepare(source).continueWithTask { ready ->
            if (ready.isSuccessful && !closed) {
                client(source).translate(line.text).continueWith { translated ->
                    val text = if (translated.isSuccessful) translated.result.takeIf { it.isNotBlank() } else null
                    if (text != null && !closed) translations.put(key, text)
                    TranslatedLine(line, korean = text, failed = text == null)
                }
            } else {
                Tasks.forResult(TranslatedLine(line, failed = true))
            }
        }
    }

    /**
     * 해당 원본 언어(`source`)의 ML Kit 온디바이스 번역 모델이 기기에 없으면 다운로드합니다.
     * 이미 진행 중이거나 성공한 태스크가 있으면 재사용하고, 실패한 경우에만 재시도합니다.
     */
    fun prepare(source: String): Task<Void> =
        modelDownloads[source]?.takeIf { !it.isComplete || it.isSuccessful }
            ?: client(source).downloadModelIfNeeded().also { modelDownloads[source] = it }

    /** `source -> KOREAN` 방향의 ML Kit `Translator`를 지연 생성해 반환합니다. */
    private fun client(source: String): Translator = translators.getOrPut(source) {
        Translation.getClient(
            TranslatorOptions.Builder()
                .setSourceLanguage(source)
                .setTargetLanguage(TranslateLanguage.KOREAN)
                .build()
        )
    }

    /** 언어 감지기, 모든 번역 클라이언트, 진행 태스크 및 번역 캐시를 해제합니다. */
    fun close() {
        closed = true
        if (identifier.isInitialized()) identifier.value.close()
        translators.values.forEach { it.close() }
        translators.clear()
        modelDownloads.clear()
        translations.evictAll()
    }

    /** 공백이거나 미확정(`"und"`)인 언어 태그를 `null`로 정규화합니다. */
    private fun knownLanguage(tag: String): String? = tag.takeUnless { it.isBlank() || it == "und" }
}

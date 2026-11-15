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

internal data class TranslatedLine(
    val source: RecognizedLine,
    val korean: String? = null,
    val failed: Boolean = false
)

@ServiceScoped
internal class RegionTranslator @Inject constructor() {
    private val identifier = lazy { LanguageIdentification.getClient() }
    private val translators = mutableMapOf<String, Translator>()
    private val modelDownloads = mutableMapOf<String, Task<Void>>()
    private val translations = LruCache<Pair<String, String>, String>(256)
    private var closed = false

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

    private fun identifyLanguage(text: String): Task<String?> {
        if (closed) return Tasks.forResult(null)
        return identifier.value.identifyLanguage(text).continueWith { task ->
            if (task.isSuccessful) knownLanguage(task.result) else null
        }
    }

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

    fun prepare(source: String): Task<Void> =
        modelDownloads[source]?.takeIf { !it.isComplete || it.isSuccessful }
            ?: client(source).downloadModelIfNeeded().also { modelDownloads[source] = it }

    private fun client(source: String): Translator = translators.getOrPut(source) {
        Translation.getClient(
            TranslatorOptions.Builder()
                .setSourceLanguage(source)
                .setTargetLanguage(TranslateLanguage.KOREAN)
                .build()
        )
    }

    fun close() {
        closed = true
        if (identifier.isInitialized()) identifier.value.close()
        translators.values.forEach { it.close() }
        translators.clear()
        modelDownloads.clear()
        translations.evictAll()
    }

    private fun knownLanguage(tag: String): String? = tag.takeUnless { it.isBlank() || it == "und" }
}

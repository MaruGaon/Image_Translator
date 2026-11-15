package com.example.imagetranslator

import android.content.Context
import androidx.annotation.StringRes
import androidx.core.content.edit
import com.google.android.gms.common.moduleinstall.InstallStatusListener
import com.google.android.gms.common.moduleinstall.ModuleInstall
import com.google.android.gms.common.moduleinstall.ModuleInstallRequest
import com.google.android.gms.common.moduleinstall.ModuleInstallStatusUpdate
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.TaskCompletionSource
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.TranslateRemoteModel
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject

internal enum class LanguagePack(val script: OcrScript, @field:StringRes val label: Int) {
    CHINESE(OcrScript.CHINESE, R.string.pack_chinese),
    HINDI(OcrScript.DEVANAGARI, R.string.pack_hindi)
}

internal enum class PackStatus { AVAILABLE, DOWNLOADING, INSTALLED, FAILED }

internal class LanguagePackManager @Inject constructor(
    @ApplicationContext context: Context,
    private val recognizer: RegionRecognizer,
    private val translator: RegionTranslator
) {
    private val preferences = context.getSharedPreferences("language_packs", Context.MODE_PRIVATE)
    private val installer by lazy { ModuleInstall.getClient(context) }
    private val installs = mutableMapOf<InstallStatusListener, TaskCompletionSource<Void>>()
    private var closed = false

    fun restore(onInstalled: (LanguagePack) -> Unit) {
        val saved = LanguagePack.entries.filter { preferences.getBoolean(it.name, false) }
        if (saved.isEmpty()) return

        RemoteModelManager.getInstance().getDownloadedModels(TranslateRemoteModel::class.java)
            .addOnSuccessListener { models ->
                if (closed || TranslateRemoteModel.Builder(TranslateLanguage.KOREAN).build() !in models) {
                    return@addOnSuccessListener
                }
                for (pack in saved) {
                    if (TranslateRemoteModel.Builder(pack.script.languageTag).build() in models) {
                        installer.areModulesAvailable(recognizer.optionalClient(pack))
                            .addOnSuccessListener { if (!closed && it.areModulesAvailable()) onInstalled(pack) }
                    }
                }
            }
    }

    fun download(pack: LanguagePack, onComplete: (Boolean) -> Unit) {
        installOcr(pack).onSuccessTask {
            if (closed) Tasks.forCanceled() else translator.prepare(pack.script.languageTag)
        }.addOnCompleteListener { task ->
            if (!closed) {
                if (task.isSuccessful) preferences.edit { putBoolean(pack.name, true) }
                onComplete(task.isSuccessful)
            }
        }
    }

    private fun installOcr(pack: LanguagePack): Task<Void> {
        val completion = TaskCompletionSource<Void>()
        val listener = InstallStatusListener { update ->
            when (update.installState) {
                ModuleInstallStatusUpdate.InstallState.STATE_COMPLETED -> completion.trySetResult(null)
                ModuleInstallStatusUpdate.InstallState.STATE_FAILED,
                ModuleInstallStatusUpdate.InstallState.STATE_CANCELED ->
                    completion.trySetException(IllegalStateException("OCR module install failed"))
            }
        }
        installs[listener] = completion
        completion.task.addOnCompleteListener {
            if (installs.remove(listener) != null) installer.unregisterListener(listener)
        }
        val request = ModuleInstallRequest.newBuilder()
            .addApi(recognizer.optionalClient(pack))
            .setListener(listener)
            .build()
        installer.installModules(request).addOnCompleteListener { requestResult ->
            if (requestResult.isSuccessful) {
                if (requestResult.result.areModulesAlreadyInstalled()) completion.trySetResult(null)
            } else {
                completion.trySetException(
                    requestResult.exception ?: IllegalStateException("OCR module request failed")
                )
            }
        }
        return completion.task
    }

    fun close() {
        closed = true
        for ((listener, completion) in installs) {
            installer.unregisterListener(listener)
            completion.trySetException(IllegalStateException("Language pack manager closed"))
        }
        installs.clear()
    }
}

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

/**
 * 사용자가 선택적으로 추가 다운로드할 수 있는 언어 팩 정의.
 *
 * @property script 대응되는 ML Kit OCR 문자 체계.
 * @property label UI에 표시할 언어 이름 문자열 리소스 ID.
 */
internal enum class LanguagePack(val script: OcrScript, @field:StringRes val label: Int) {
    CHINESE(OcrScript.CHINESE, R.string.pack_chinese),
    HINDI(OcrScript.DEVANAGARI, R.string.pack_hindi)
}

/** 추가 언어 팩의 설치 상태. */
internal enum class PackStatus {
    /** 미설치 상태 (다운로드 가능). */
    AVAILABLE,
    /** OCR 모듈 또는 번역 모델 다운로드 진행 중. */
    DOWNLOADING,
    /** OCR 모듈과 번역 모델 모두 설치 완료. */
    INSTALLED,
    /** 설치 실패 (재시도 가능). */
    FAILED
}

/**
 * 선택적 언어 팩(중국어·힌디어)의 Google Play 서비스 OCR 모듈(`ModuleInstall`)과
 * ML Kit 온디바이스 번역 모델(`TranslateRemoteModel`) 설치·복원을 관리하는 클래스.
 */
internal class LanguagePackManager @Inject constructor(
    @ApplicationContext context: Context,
    /** 선택적 OCR 클라이언트를 제공하는 인식기. */
    private val recognizer: RegionRecognizer,
    /** 해당 언어의 ML Kit 번역 모델 다운로드를 수행하는 번역기. */
    private val translator: RegionTranslator
) {
    /** 사용자가 설치 완료한 언어 팩 기록을 저장하는 SharedPreferences. */
    private val preferences = context.getSharedPreferences("language_packs", Context.MODE_PRIVATE)

    /** Google Play 서비스 동적 OCR 모듈 설치 클라이언트. */
    private val installer by lazy { ModuleInstall.getClient(context) }

    /** 진행 중인 모듈 설치 리스너와 완료 `TaskCompletionSource` 매핑 (종료 시 정리용). */
    private val installs = mutableMapOf<InstallStatusListener, TaskCompletionSource<Void>>()

    /** 서비스 종료 후 비동기 콜백 실행을 막는 플래그. */
    private var closed = false

    /**
     * 앱/서비스 시작 시 이전에 설치했던 언어 팩의 번역 모델과 OCR 모듈이
     * 여전히 기기에 존재하는지 확인해 설치 완료 상태(`onInstalled`)를 복원합니다.
     */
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

    /**
     * 지정된 언어 팩의 OCR 모듈을 먼저 설치한 뒤, 이어서 ML Kit 번역 모델을 다운로드합니다.
     * 모두 성공하면 SharedPreferences에 기록하고 `onComplete(true)`를 호출합니다.
     */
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

    /** Google Play 서비스 `ModuleInstall` API를 통해 해당 언어의 동적 OCR 모듈 설치를 요청합니다. */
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

    /** 진행 중인 모든 모듈 설치 리스너를 해제하고 대기 중인 태스크를 실패 처리합니다. */
    fun close() {
        closed = true
        for ((listener, completion) in installs) {
            installer.unregisterListener(listener)
            completion.trySetException(IllegalStateException("Language pack manager closed"))
        }
        installs.clear()
    }
}

package com.example.imagetranslator

import android.app.Application
import dagger.hilt.android.HiltAndroidApp

/**
 * 앱 전역 Application 진입점.
 *
 * `@HiltAndroidApp`을 통해 Hilt 의존성 주입(DI) 컨테이너를 초기화하여
 * `CaptureOverlayService` 등 컴포넌트에서 `RegionRecognizer`, `RegionTranslator`,
 * `LanguagePackManager`를 주입받을 수 있게 합니다.
 */
@HiltAndroidApp
class ImageTranslatorApp : Application()

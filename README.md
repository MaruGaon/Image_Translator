# 캡쳐 번역 (Image Translator)

화면의 원하는 영역을 지정하면 해당 영역의 텍스트를 실시간으로 인식(OCR)하고, 온디바이스로 한국어로 번역해 원문 위치 위에 자연스럽게 덮어 표시하는 Android 오버레이 번역 앱입니다.

---

## 주요 기능

- **화면 영역 지정 실시간 번역**
  - `MediaProjection`과 오버레이(`SYSTEM_ALERT_WINDOW`) 포그라운드 서비스를 이용해 다른 앱 화면 위에서 바로 영역을 드래그해 번역합니다.
  - 화면 변경을 주기적으로 감지하여 내용이 바뀔 때만 OCR·번역을 다시 수행합니다.
- **ML Kit 온디바이스 OCR & 번역**
  - **기본 인식 언어**: 한국어, 영어(Latin), 일본어 (`text-recognition-korean`, `text-recognition-japanese`)
  - **추가 언어 팩**: 중국어, 힌디어(Devanagari) 선택 시 `ModuleInstall`을 통해 OCR 모듈과 ML Kit 번역 모델을 기기에 내려받습니다.
  - `LanguageIdentification`으로 문장 언어를 감지한 뒤 `mlkit:translate`로 온디바이스 한국어 번역을 수행하며, `LruCache`로 반복 번역을 줄입니다.
- **오버레이 렌더링 최적화**
  - 원문 주변 배경색을 샘플링·블렌딩해 위화감 없이 원문을 가리고 번역문을 표시합니다.
  - 일본어 세로쓰기 문장을 감지해 세로 방향 한국어 렌더링(`VerticalTranslation`)을 지원합니다.
  - 최소 `10sp` 폰트 크기를 보장하고 라벨 간 겹침을 방지합니다.

---

## 기술 스택

- **Language / Build**: Kotlin 2.2.10, Android Gradle Plugin 9.3.3, KSP, Java 11
- **UI**: Jetpack Compose (Material 3)
- **DI**: Hilt (`dagger.hilt.android`)
- **On-Device ML**:
  - Google ML Kit Text Recognition (Korean, Japanese, Chinese, Devanagari)
  - Google ML Kit Language Identification (`17.0.6`)
  - Google ML Kit On-Device Translation (`17.0.3`)
- **Android SDK**: `minSdk 24` / `targetSdk 37` / `compileSdk 37`

---

## 앱 흐름도

![캡쳐 번역 앱 흐름도](docs/app_flow.png)

---

## 프로젝트 구조

```text
app/src/main/java/com/example/imagetranslator/
├── ImageTranslatorApp.kt         # @HiltAndroidApp 진입점
├── CapturePermissionActivity.kt  # 오버레이 및 화면 캡처(MediaProjection) 권한 요청
├── CaptureOverlayService.kt      # 포그라운드 서비스 및 전체 상태/세션 관리
├── CaptureContract.kt            # UI 상태(CaptureState) 및 사용자 의도(CaptureIntent)
├── CaptureOverlay.kt             # WindowManager 오버레이 뷰 관리
├── CaptureOverlayContent.kt      # Compose 기반 컨트롤 바, 영역 선택, 언어 팩 UI
├── SelectedRegionCapture.kt      # 선택 영역 화면 프레임 캡처
├── LiveTranslationSession.kt     # 프레임 변화 감지 및 OCR → 번역 루프 조율
├── RegionRecognizer.kt           # ML Kit OCR 실행 및 줄 병합
├── JapaneseTextLayout.kt         # 일본어 세로쓰기 레이아웃 처리
├── RegionTranslator.kt           # 언어 감지 및 ML Kit 온디바이스 번역
├── LiveTranslationOverlay.kt     # 배경 블렌딩, 겹침 방지, 가로/세로 번역문 렌더링
└── LanguagePackManager.kt        # 중국어/힌디어 선택적 OCR·번역 모델 설치 관리
```

---

## 권한 및 동작 요구사항

- `SYSTEM_ALERT_WINDOW`: 다른 앱 위에 번역 결과 및 컨트롤 오버레이 표시
- `FOREGROUND_SERVICE` / `FOREGROUND_SERVICE_MEDIA_PROJECTION`: 화면 영역 캡처 유지
- `INTERNET`: 최초 언어/번역 모델 다운로드 시 필요 (모델 다운로드 이후에는 온디바이스 오프라인 번역 동작)

---

## 빌드 및 실행

1. 저장소를 클론한 뒤 Android Studio에서 `e:\androidpoject4` 프로젝트를 엽니다.
2. Gradle Sync 완료 후 Android 실기기(API 24 이상)를 연결해 실행합니다.
3. 첫 실행 시 **다른 앱 위에 표시** 권한과 **화면 캡처** 권한을 허용한 뒤, **영역 선택** 버튼으로 번역할 영역을 드래그합니다.

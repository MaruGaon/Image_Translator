# 캡쳐 번역 (Image Translator)

화면의 원하는 영역을 지정하면 해당 영역의 텍스트를 실시간으로 인식(OCR)하고, **온디바이스 ML Kit** 또는 **암호화된 Bluetooth로 연결된 PC 로컬 AI(`Ollama` · `Gemma 4`) 및 `LaMa` 자동 식자 엔진**을 통해 한국어로 번역·식자해 원문 위에 자연스럽게 덮어 표시하는 Android 오버레이 번역 앱입니다.

---

## 주요 기능

- **화면 영역 지정 실시간 번역**
  - `MediaProjection`과 오버레이(`SYSTEM_ALERT_WINDOW`) 포그라운드 서비스를 이용해 다른 앱 화면 위에서 바로 영역을 드래그해 번역합니다.
  - 24×24 격자 샘플링(`framesSimilar`)으로 스크롤바 등 미세한 노이즈를 무시하고 실제 화면이 바뀔 때만 OCR·번역을 다시 수행합니다.
- **말풍선 단위 크롭 OCR 및 문단 통합**
  - `BubbleDetector`로 말풍선 영역을 먼저 탐지해 개별 크롭·2배 업스케일 OCR을 실행하고, 말풍선 내 여러 줄을 하나의 완성 문장으로 통합합니다.
  - 열린 말풍선이나 탐지에서 빠진 영역도 전체 화면 병렬 OCR 및 픽셀 경계선 검사(`areInSameBalloon`)로 보완합니다.
  - 일본어 세로쓰기 열 병합(`mergeVerticalBalloons`, `orderJapaneseText`)과 영어·다국어 가로 문단 병합(`mergeHorizontalParagraphs`)을 지원합니다.
- **4가지 번역 모드 (`TranslationMode`)**
  1. **자동 (추천, `AUTO`)**: PC와 Bluetooth 연결 시 PC 로컬 AI 우선, 미연결·실패 시 모바일 오프라인(ML Kit) 자동 전환
  2. **모바일 번역 (`MOBILE`)**: PC 없이 스마트폰 온디바이스 ML Kit으로만 번역
  3. **PC 로컬 AI (`PC`)**: 모바일 OCR 결과를 암호화된 Bluetooth로 PC 로컬 AI에 보내 고품질 번역
  4. **PC 이미지 식자 (`PC_IMAGE`)**: 캡처 이미지(+ ML Kit OCR 좌표·원문 힌트)를 Bluetooth로 PC에 보내 **`my-gemma4` 번역 + `LaMa(big-lama.pt)` 글자 지우기 + `Pillow` 한국어 식자 완료 이미지**를 받아 오버레이에 표시
- **번역 스타일 및 배경 옵션**
  - **콘텐츠 스타일 (`TranslationContentStyle`)**:
    - `웹툰(만화) · 최대 10` (`WEBTOON`): 번역 글자 크기를 최대 `10sp`로 제한해 말풍선 이탈 방지
    - `일반 · 원문 크기` (`GENERAL`): 크기 제한 없이 인식된 원문 줄 높이 비율에 맞춰 표시
  - **배경 스타일 (`OverlayBackgroundStyle`)**: `블러(원본 맞춤)` / `흰색 배경` / `검은색 배경`
  - **말풍선 인식 범위 (`BubbleRangeMode`)**: `좁게 (글자)` / `보통 (추천)` / `넓게 (전체)`로 말풍선 탐지 면적 비율·문단 결합 기준·오버레이 여백 조절
  - 앱 내장 폰트 `res/font/pretendard_medium.otf` 적용 및 영어·가로쓰기 언어 세로쓰기 오인 방지
- **PC Bluetooth 원클릭 재연결**
  - 최초 1회 32자리 일회용 코드(`SecureChannel`, HKDF-SHA256 + AES-128-GCM) 인증 후에는 저장된 페어링 키로 코드 재입력 없이 바로 재연결합니다.

---

## 기술 스택

- **Language / Build**: Kotlin, Android Gradle Plugin, KSP, Java 11
- **UI**: Jetpack Compose (Material 3)
- **DI**: Hilt (`dagger.hilt.android`)
- **On-Device ML**:
  - Google ML Kit Text Recognition (Korean, Japanese, Chinese)
  - Google ML Kit Language Identification (`17.0.6`)
  - Google ML Kit On-Device Translation (`17.0.3`)
- **PC 연동**: Android Bluetooth Classic RFCOMM + AES-128-GCM (`SecureChannel`)
- **Android SDK**: `minSdk 24` / `targetSdk 37` / `compileSdk 37`

---

## 앱 흐름도

![캡쳐 번역 앱 흐름도](docs/app_flow.png)

---

## 프로젝트 구조

```text
app/src/main/java/com/example/imagetranslator/
├── ImageTranslatorApp.kt         # @HiltAndroidApp 진입점
├── CapturePermissionActivity.kt  # 권한 요청, 번역/배경/콘텐츠 스타일 설정, PC Bluetooth 연결 UI
├── CaptureOverlayService.kt      # 포그라운드 서비스 및 전체 상태/세션 관리
├── CaptureContract.kt            # CaptureState, CaptureIntent, OverlayBackgroundStyle, TranslationContentStyle, BubbleRangeMode
├── CaptureOverlay.kt             # WindowManager 오버레이 뷰 관리
├── CaptureOverlayContent.kt      # Compose 기반 컨트롤 바, 영역 선택, 언어 팩 UI
├── SelectedRegionCapture.kt      # 선택 영역 화면 프레임 캡처
├── LiveTranslationSession.kt     # 프레임 변화 감지 및 OCR/PC 이미지 식자 루프 조율
├── BubbleDetector.kt             # 말풍선 영역 탐지 및 픽셀 기반 동일 말풍선 판별
├── RegionRecognizer.kt           # ML Kit 말풍선/전체 병렬 OCR 및 문단 병합
├── JapaneseTextLayout.kt         # 일본어 세로쓰기 열 병합 및 읽기 순서 정렬
├── RegionTranslator.kt           # TranslationMode 라우팅, ML Kit 온디바이스 번역 및 캐시
├── LiveTranslationOverlay.kt     # 배경 패치 생성, 겹침 방지 배치, 가로/세로 번역문 렌더링
├── BluetoothTranslationBridge.kt # PC Bluetooth 세션, 0x10~0x13 패킷 송수신, 설정 저장
└── SecureChannel.kt              # HKDF-SHA256 + AES-128-GCM 암호화 채널
```

---

## 권한 및 동작 요구사항

- `SYSTEM_ALERT_WINDOW`: 다른 앱 위에 번역 결과 및 컨트롤 오버레이 표시
- `FOREGROUND_SERVICE` / `FOREGROUND_SERVICE_MEDIA_PROJECTION`: 화면 영역 캡처 유지
- `BLUETOOTH_CONNECT` / `BLUETOOTH_SCAN`: PC 로컬 AI 브리지와 암호화 Bluetooth 연결
- `INTERNET`: 최초 온디바이스 언어/번역 모델 다운로드 시 필요 (이후 오프라인 동작)

---

## 빌드 및 테스트

1. Android Studio에서 `e:\androidpoject4\android` 프로젝트를 열거나 아래 명령어로 테스트 및 디버그 APK를 빌드합니다.
   ```powershell
   $env:JAVA_HOME = "C:\Program Files\Android\Android Studio\jbr"
   E:\androidpoject4\android\gradlew.bat -p E:\androidpoject4\android :app:lintDebug :app:testDebugUnitTest :app:assembleDebug --no-daemon
   ```
2. 생성된 `app/build/outputs/apk/debug/app-debug.apk`를 Android 기기(API 24 이상)에 설치합니다.
3. 첫 실행 시 **다른 앱 위에 표시**와 **화면 캡처** 권한을 허용하고, 필요 시 **PC Bluetooth 연결** 및 **번역 모드 / 배경 / 스타일**을 선택한 뒤 **영역 선택**으로 번역할 영역을 드래그합니다.

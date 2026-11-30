# 캡쳐 번역 (Image Translator) 테스트 케이스 명세서

---

## 1. 자동화 단위 테스트 (JVM / Robolectric)

| ID | 테스트 클래스 | 테스트 메서드 | 검증 내용 | 기대 결과 |
|---|---|---|---|---|
| UT-01 | `OcrScriptTest` | `korean_matchesHangulSyllablesAndJamoOnly` | 한글 음절/자모와 영문·일본어·한자·숫자 구분 | 한글만 `true`, 타 문자 `false` |
| UT-02 | `OcrScriptTest` | `japanese_matchesHiraganaKatakanaHanAndRepeatMarks` | 히라가나·가타카나·한자·장음(`ー`)·반복(`々`) 판별 | 일본어 문자 `true`, 한글·영문 `false` |
| UT-03 | `OcrScriptTest` | `chinese_matchesHanCharactersOnly` | CJK 한자만 중국어 스크립트로 판별 | 한자 `true`, 가나·한글 `false` |
| UT-04 | `JapaneseTextLayoutTest` | `mergeJapaneseColumns_combinesVerticallyAlignedFragmentsIntoOneColumn` | 같은 X 중심선에 세로로 나열된 일본어 조각 병합 | 1개 세로열(`vertical=true`), 최대 score 유지 |
| UT-06 | `JapaneseTextLayoutTest` | `mergeJapaneseColumns_keepsSeparateColumnsWhenHorizontallyFarApart` | 가로로 멀리 떨어진 일본어 조각 분리 유지 | 2개 유지, `vertical=false` |
| UT-07 | `JapaneseTextLayoutTest` | `mergeJapaneseColumns_doesNotTouchNonJapaneseLines` | 영문 등 비일본어 줄은 세로 병합 미적용 | 원형 그대로 1개 유지 |
| UT-08 | `JapaneseTextLayoutTest` | `orderJapaneseText_sortsOverlappingVerticalColumnsRightToLeft` | 높이가 겹치는 세로쓰기 열 우→좌 정렬 | `右열 → 中열 → 左열` 순 정렬 |
| UT-09 | `JapaneseTextLayoutTest` | `orderJapaneseText_sortsHorizontalLinesTopToBottomLeftToRight` | 가로쓰기 줄 위→아래, 좌→우 정렬 | `윗줄왼쪽 → 윗줄오른쪽 → 두번째줄` 순 |
| UT-10 | `LiveTranslationOverlayTest` | `buildLiveLabels_skipsNullAndIdenticalTranslations` | `korean=null` 또는 원문과 동일한 번역 결과 제외 | 실제 번역된 1건만 반환 |
| UT-11 | `LiveTranslationOverlayTest` | `buildLiveLabels_preventsOverlapBetweenCloselyStackedLines` | 촘촘하게 붙은 3줄의 라벨 겹침 방지 | 모든 라벨 쌍 `Rect.intersects == false` |
| UT-12 | `LiveTranslationOverlayTest` | `buildLiveLabels_expandsTinyHorizontalLineToAtLeastMinHeight` | 매우 작은 가로 줄의 최소 높이(`16dp`) 보정 | `bounds.height() >= 16`, `fontHeightPx >= 16` |
| UT-13 | `LiveTranslationOverlayTest` | `buildLiveLabels_detectsVerticalLineFromAspectRatio` | 세로로 긴 사각형 비율(`height > width * 1.8`) 자동 판별 | `vertical == true` |
| UT-14 | `LiveTranslationOverlayTest` | `buildLiveLabels_choosesContrastingInkOnDarkAndLightBackgrounds` | 어두운/밝은 단색 배경에서 대비 글자색 선택 | 검은 배경→흰 글자, 흰 배경→검은 글자 |

---

## 2. 실기기 수동 / 통합 테스트 케이스

### A. 권한 안내 및 거부 시 앱 종료 (`CapturePermissionActivity`)

| ID | 시나리오 | 사전 조건 | 수행 절차 | 기대 결과 |
|---|---|---|---|---|
| IT-01 | 최초 실행 권한 안내 화면 표시 | 앱 신규 설치(권한 미허용) | 앱 아이콘 실행 | `캡쳐 번역 권한 안내` 흰색 전체 화면과 `필수 접근 권한`(다른 앱 위에 표시, 화면 캡처, 알림) 및 하단 `확인` 버튼 표시 |
| IT-02 | 알림 권한 거부 시 종료 (Android 13+) | 권한 안내 화면 표시 중 | `확인` 클릭 → 알림 권한 팝업에서 **거부** | `서비스 이용 알림` 팝업 표시 → `확인` 클릭 시 앱 완전 종료 |
| IT-03 | 오버레이 권한 거부 시 종료 | 알림 허용, 오버레이 미허용 | 오버레이 설정 화면에서 허용하지 않고 뒤로가기 | `서비스 이용 알림` 팝업 표시 → `확인` 클릭 시 앱 완전 종료 |
| IT-04 | 화면 캡처(`MediaProjection`) 거부 시 종료 | 알림·오버레이 허용 | 화면 캡처 승인 팝업에서 **취소** | `서비스 이용 알림` 팝업 표시 → `확인` 클릭 시 앱 완전 종료 |
| IT-05 | 모든 권한 허용 후 재실행 | 알림·오버레이 이미 허용 | 앱 재실행 | 권한 안내 화면을 건너뛰고 바로 화면 캡처 권한 팝업 표시 → 승인 시 플로팅 컨트롤 바 표시 |
| IT-06 | 서비스 중복 실행 방지 | 오버레이 서비스 실행 중 | 홈 화면에서 앱 아이콘 재실행 | `"화면 인식이 이미 실행 중입니다."` 토스트 표시 후 액티비티 종료 |

### B. 영역 선택 및 실시간 번역 (`CaptureOverlayService` / `LiveTranslationSession`)

| ID | 시나리오 | 수행 절차 | 기대 결과 |
|---|---|---|---|
| IT-07 | 최소 크기 미만 드래그 무시 | `영역 선택` → 12dp 미만으로 짧게 탭/드래그 | 영역이 확정되지 않고 선택 모드 유지 |
| IT-08 | 영문/일본어 가로 번역 | 영문·일본어 문장 위 영역 드래그 | 원문 배경색으로 자연스럽게 가려지고 한국어 번역문이 겹침 없이(최소 10sp) 표시됨 |
| IT-09 | 한국어 원문 유지 | 한국어 텍스트 포함 영역 선택 | 한국어 줄은 번역 오버레이를 덮지 않고 원문 그대로 유지됨 |
| IT-10 | 일본어 세로쓰기 번역 | 만화/웹소설 등 세로 일본어 영역 선택 | 세로쓰기 열로 병합되어 한국어가 세로 방향으로 출력됨 |
| IT-11 | 화면 스크롤 시 자동 갱신 | 번역 중 아래 앱을 스크롤해 텍스트 변경 | 약 1~1.5초 이내 화면 변화를 감지해 새 텍스트로 번역 갱신 |
| IT-12 | 정적 화면 깜빡임 방지 | 번역 완료 후 화면 조작 없이 유지 | 오버레이가 불필요하게 깜빡이거나 재번역되지 않음 |

### C. 예외 상황 및 생명주기 (`CaptureOverlayService`)

| ID | 시나리오 | 수행 절차 | 기대 결과 |
|---|---|---|---|
| IT-13 | 중국어 기본 인식 및 번역 | 별도 설정 없이 중국어 문장 위 영역 드래그 | 중국어 OCR 인식 후 한국어 번역문이 정상 표시됨 |
| IT-14 | 실시간 번역 중 화면 회전 | 번역 중 기기를 가로/세로 회전 | `"화면 크기나 방향이 바뀌었습니다..."` 토스트 표시 후 안전하게 `Ready` 상태로 복귀 |
| IT-15 | 알림창 / 컨트롤 바 종료 | 상단 알림의 `종료` 또는 컨트롤 바 `종료` 클릭 | 오버레이 창·포그라운드 알림·가상 디스플레이 모두 깔끔하게 제거됨 |

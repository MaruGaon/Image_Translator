package com.example.imagetranslator

import android.graphics.Rect

/**
 * 오버레이 서비스의 화면 UI 상태를 정의하는 단방향 상태 모델.
 */
internal sealed interface CaptureState {
    /** 영역을 선택하기 전 기본 대기 상태 (컨트롤 바 표시). */
    data object Ready : CaptureState

    /** 추가 언어 팩(중국어, 힌디어) 다운로드 패널이 열려 있는 상태. */
    data class LanguagePacks(
        /** 각 언어 팩별 현재 설치/다운로드 상태 맵. */
        val statuses: Map<LanguagePack, PackStatus>
    ) : CaptureState

    /** 사용자가 드래그로 번역할 화면 영역을 지정 중인 상태. */
    data class Selecting(
        /** 영역 선택 시작 시점의 화면 해상도·밀도·회전 정보. */
        val screen: ScreenGeometry
    ) : CaptureState

    /** 지정된 영역에 대해 실시간 OCR 및 번역을 수행 중인 상태. */
    data class Live(
        /** 현재 번역 감시 대상이 되는 화면 절대 좌표 영역. */
        val region: Rect,
        /** 원문 위치 위에 그려질 번역 라벨 목록. */
        val labels: List<LiveLabel> = emptyList(),
        /** 현재 실시간 번역 진행 상태 (정상/번역 중/일부 실패). */
        val status: LiveStatus = LiveStatus.ACTIVE
    ) : CaptureState
}

/**
 * 실시간 번역 중 상단 컨트롤 바에 표시되는 진행 상태.
 */
internal enum class LiveStatus {
    /** 번역 완료 및 화면 변화 감시 중. */
    ACTIVE,
    /** 인식된 텍스트의 번역을 준비/진행 중인 상태. */
    TRANSLATING,
    /** OCR 또는 일부 줄의 번역에 실패한 상태. */
    INCOMPLETE
}

/**
 * 오버레이 UI에서 사용자 조작을 서비스(`CaptureOverlayService`)로 전달하는 이벤트(Intent) 모델.
 */
internal sealed interface CaptureIntent {
    /** 영역 선택 모드 진입 요청. */
    data object SelectRegion : CaptureIntent

    /** 추가 언어 팩 관리 패널 열기 요청. */
    data object OpenLanguagePacks : CaptureIntent

    /** 추가 언어 팩 관리 패널 닫기 요청. */
    data object CloseLanguagePacks : CaptureIntent

    /** 특정 언어 팩의 OCR·번역 모델 다운로드 요청. */
    data class DownloadLanguagePack(val pack: LanguagePack) : CaptureIntent

    /** 영역 드래그 선택 취소 요청. */
    data object CancelSelection : CaptureIntent

    /** 사용자가 드래그로 확정한 번역 영역 제출. */
    data class SubmitRegion(val region: Rect) : CaptureIntent

    /** 실시간 번역 중지 및 대기(`Ready`) 상태 복귀 요청. */
    data object StopLiveTranslation : CaptureIntent

    /** 포그라운드 서비스 완전 종료 요청. */
    data object Stop : CaptureIntent
}

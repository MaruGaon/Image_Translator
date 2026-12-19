package com.example.imagetranslator

import android.graphics.Rect

/**
 * 오버레이 서비스의 화면 UI 상태를 정의하는 단방향 상태 모델.
 */
internal sealed interface CaptureState {
    /** 영역을 선택하기 전 기본 대기 상태 (컨트롤 바 표시). */
    data object Ready : CaptureState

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
        val status: LiveStatus = LiveStatus.ACTIVE,
        /** 현재 PC 로컬 AI(Bluetooth) 엔진을 사용 중인지 여부. */
        val usingPc: Boolean = false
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

/** 번역 오버레이 라벨의 배경 채우기 방식. */
enum class OverlayBackgroundStyle {
    /** 원문 주변 색상을 추출해 소프트 블러로 자연스럽게 덮기. */
    BLUR,
    /** 불투명 흰색 배경에 검은색 글씨로 표시. */
    WHITE,
    /** 불투명 검은색 배경에 흰색 글씨로 표시. */
    BLACK
}

/** 번역 대상 콘텐츠에 따른 글자 크기 정책. */
enum class TranslationContentStyle {
    /** 웹툰·만화 번역: 말풍선 밖으로 넘치지 않도록 글자 크기를 최대 10sp로 제한. */
    WEBTOON,
    /** 일반 번역: 크기 제한 없이 인식된 원문 글자 크기 비율로 표시. */
    GENERAL
}

/** 말풍선 탐지 및 번역 영역 여백 크기 설정. */
enum class BubbleRangeMode {
    /** 좁게: 실제 글자 영역 중심으로 최소 여백만 덮기. */
    COMPACT,
    /** 보통: 말풍선 크기에 맞춰 적절한 여백으로 덮기. */
    NORMAL,
    /** 넓게: 큰 말풍선 전체와 넓은 여백까지 포함해 덮기. */
    WIDE
}

/**
 * 오버레이 UI에서 사용자 조작을 서비스(`CaptureOverlayService`)로 전달하는 이벤트(Intent) 모델.
 */
internal sealed interface CaptureIntent {
    /** 영역 선택 모드 진입 요청. */
    data object SelectRegion : CaptureIntent

    /** 영역 드래그 선택 취소 요청. */
    data object CancelSelection : CaptureIntent

    /** 사용자가 드래그로 확정한 번역 영역 제출. */
    data class SubmitRegion(val region: Rect) : CaptureIntent

    /** 실시간 번역 중지 및 대기(`Ready`) 상태 복귀 요청. */
    data object StopLiveTranslation : CaptureIntent

    /** 현재 선택 영역을 즉시 다시 캡처·번역하는 수동 재번역 요청. */
    data object RefreshTranslation : CaptureIntent

    /** 포그라운드 서비스 완전 종료 요청. */
    data object Stop : CaptureIntent
}

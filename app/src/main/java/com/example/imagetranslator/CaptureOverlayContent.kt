package com.example.imagetranslator

import android.graphics.Rect
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.Typography
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect as DrawRect
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 서비스 상태(`CaptureState`)에 따라 적절한 Compose 오버레이 UI를 분기해 렌더링하는 루트 컴포저블.
 */
internal fun AppFontTypography(): Typography {
    val family = FontFamily(Font(R.font.pretendard_medium))
    val base = Typography()
    return Typography(
        displayLarge = base.displayLarge.copy(fontFamily = family),
        displayMedium = base.displayMedium.copy(fontFamily = family),
        displaySmall = base.displaySmall.copy(fontFamily = family),
        headlineLarge = base.headlineLarge.copy(fontFamily = family),
        headlineMedium = base.headlineMedium.copy(fontFamily = family),
        headlineSmall = base.headlineSmall.copy(fontFamily = family),
        titleLarge = base.titleLarge.copy(fontFamily = family),
        titleMedium = base.titleMedium.copy(fontFamily = family),
        titleSmall = base.titleSmall.copy(fontFamily = family),
        bodyLarge = base.bodyLarge.copy(fontFamily = family),
        bodyMedium = base.bodyMedium.copy(fontFamily = family),
        bodySmall = base.bodySmall.copy(fontFamily = family),
        labelLarge = base.labelLarge.copy(fontFamily = family),
        labelMedium = base.labelMedium.copy(fontFamily = family),
        labelSmall = base.labelSmall.copy(fontFamily = family)
    )
}

@Composable
internal fun CaptureOverlayContent(state: CaptureState, onIntent: (CaptureIntent) -> Unit) {
    val typography = remember { AppFontTypography() }
    MaterialTheme(typography = typography) {
        when (state) {
            CaptureState.Ready -> Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ActionButton(R.string.select_region) { onIntent(CaptureIntent.SelectRegion) }
                ActionButton(R.string.stop_capture) { onIntent(CaptureIntent.Stop) }
            }
            is CaptureState.Selecting -> RegionSelection(onIntent)
            is CaptureState.Live -> LiveControls(state.status, state.usingPc, onIntent)
        }
    }
}

/**
 * 전체 화면 반투명 딤(Dim) 위에서 사용자가 드래그로 번역 영역을 지정할 수 있게 하는 UI.
 *
 * 드래그 종료 시 최소 크기(`12.dp`) 이상이면 뷰 좌표를 화면 절대 좌표(`localToScreen`)로 변환해
 * `CaptureIntent.SubmitRegion`으로 전달합니다.
 */
@Composable
private fun RegionSelection(onIntent: (CaptureIntent) -> Unit) {
    /** 로컬 드래그 좌표를 화면 절대 좌표로 변환하기 위해 보관하는 레이아웃 좌표 참조. */
    var coordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }

    /** 사용자가 현재 드래그 중인 선택 사각형 영역 (드래그 중이 아니면 `null`). */
    var selection by remember { mutableStateOf<DrawRect?>(null) }

    Box(Modifier.fillMaxSize()) {
        Canvas(
            Modifier.fillMaxSize()
                .onGloballyPositioned { coordinates = it }
                .pointerInput(onIntent) {
                    awaitEachGesture {
                        val down = awaitFirstDown()
                        down.consume()
                        val start = down.position
                        val completed = drag(down.id) { change ->
                            val end = Offset(
                                change.position.x.coerceIn(0f, size.width.toFloat()),
                                change.position.y.coerceIn(0f, size.height.toFloat())
                            )
                            selection = DrawRect(
                                min(start.x, end.x), min(start.y, end.y),
                                max(start.x, end.x), max(start.y, end.y)
                            )
                            change.consume()
                        }
                        val region = selection
                        selection = null
                        val minimum = 12.dp.toPx()
                        if (completed && region != null &&
                            region.width >= minimum && region.height >= minimum
                        ) {
                            val origin = coordinates?.localToScreen(Offset.Zero)
                            if (origin != null && origin.x.isFinite() && origin.y.isFinite()) {
                                onIntent(CaptureIntent.SubmitRegion(Rect(
                                    (origin.x + region.left).roundToInt(),
                                    (origin.y + region.top).roundToInt(),
                                    (origin.x + region.right).roundToInt(),
                                    (origin.y + region.bottom).roundToInt()
                                )))
                            }
                        }
                    }
                }
        ) {
            val region = selection
            val shade = Color.Black.copy(alpha = 0.4f)
            if (region == null) {
                drawRect(shade)
            } else {
                // 선택 영역 안쪽은 투명하게 비워 두고 바깥쪽만 어둡게 칠합니다.
                clipRect(region.left, region.top, region.right, region.bottom, ClipOp.Difference) {
                    drawRect(shade)
                }
                drawRect(Color.White, region.topLeft, region.size, style = Stroke(2.dp.toPx()))
            }
        }
        Surface(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
            shape = MaterialTheme.shapes.medium
        ) {
            Row(
                Modifier.padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(stringResource(R.string.drag_hint), Modifier.weight(1f))
                ActionButton(android.R.string.cancel) { onIntent(CaptureIntent.CancelSelection) }
            }
        }
    }
}

/**
 * 실시간 번역 실행 중에 현재 엔진(PC AI/모바일), 진행 상태와
 * '재번역', '다시 선택', '중지' 버튼을 표시하는 플로팅 컨트롤 바 UI.
 */
@Composable
private fun LiveControls(status: LiveStatus, usingPc: Boolean, onIntent: (CaptureIntent) -> Unit) {
    Surface(shape = MaterialTheme.shapes.medium) {
        Row(
            Modifier.padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            val engine = stringResource(if (usingPc) R.string.engine_badge_pc else R.string.engine_badge_mobile)
            val label = when (status) {
                LiveStatus.ACTIVE -> R.string.live_translation
                LiveStatus.TRANSLATING -> R.string.live_translating
                LiveStatus.INCOMPLETE -> R.string.live_incomplete
            }
            Text("$engine · ${stringResource(label)}", style = MaterialTheme.typography.labelMedium)
            ActionButton(R.string.refresh_translation) { onIntent(CaptureIntent.RefreshTranslation) }
            ActionButton(R.string.reselect_region) { onIntent(CaptureIntent.SelectRegion) }
            ActionButton(R.string.stop_live_translation) { onIntent(CaptureIntent.StopLiveTranslation) }
        }
    }
}

/** 문자열 리소스 ID를 라벨로 사용하는 공통 Material3 액션 버튼. */
@Composable
private fun ActionButton(label: Int, onClick: () -> Unit) {
    Button(onClick) { Text(stringResource(label)) }
}

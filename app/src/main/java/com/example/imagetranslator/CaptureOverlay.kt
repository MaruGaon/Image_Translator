package com.example.imagetranslator

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.Build
import android.util.DisplayMetrics
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import androidx.compose.ui.platform.ComposeView
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import kotlin.math.roundToInt

/**
 * `WindowManager` 위에 Jetpack Compose 기반 오버레이 창을 생성·관리하는 클래스.
 *
 * `Service`에는 기본적으로 `LifecycleOwner`와 `SavedStateRegistryOwner`가 없으므로
 * 이 클래스가 직접 구현하여 `ComposeView`가 정상적으로 컴포지션 수명주기를 갖도록 합니다.
 */
@Suppress("DEPRECATION")
internal class CaptureOverlay(service: Context) : SavedStateRegistryOwner {
    /** Android 버전에 맞는 시스템 오버레이 창 타입 (`TYPE_APPLICATION_OVERLAY` / `TYPE_PHONE`). */
    private val windowType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
    } else {
        WindowManager.LayoutParams.TYPE_PHONE
    }

    /** 기본 디스플레이 인스턴스 (화면 해상도·회전 조회에 사용). */
    private val display = checkNotNull(
        service.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
    )

    /** 기본 디스플레이에 바인딩된 컨텍스트. */
    private val displayContext = service.createDisplayContext(display)

    /** 오버레이 창 생성에 사용할 컨텍스트 (Android 11+에서는 WindowContext 사용). */
    private val context = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        displayContext.createWindowContext(windowType, null)
    } else {
        displayContext
    }

    /** 오버레이 뷰를 화면에 추가·제거하는 시스템 `WindowManager`. */
    private val windows = context.getSystemService(WindowManager::class.java)

    /** `ComposeView`에 제공할 생명주기 레지스트리. */
    private val registry = LifecycleRegistry(this)

    /** `ComposeView`에 제공할 SavedState 컨트롤러. */
    private val savedState = SavedStateRegistryController.create(this)

    override val lifecycle: Lifecycle get() = registry
    override val savedStateRegistry get() = savedState.savedStateRegistry

    /** 현재 표시 중인 컨트롤 바 / 영역 선택 / 언어 팩 패널 오버레이 뷰. */
    private var shown: ComposeView? = null

    /** 실시간 번역 모드(`Live`)에서 번역 결과 라벨을 그리는 터치 투과 오버레이 뷰. */
    private var translationView: ComposeView? = null

    /** 실시간 번역 모드의 최신 Compose 상태 (같은 영역이면 창을 재생성하지 않고 상태만 갱신). */
    private var liveState by mutableStateOf<CaptureState.Live?>(null)

    init {
        savedState.performAttach()
        savedState.performRestore(null)
        registry.currentState = Lifecycle.State.RESUMED
    }

    /**
     * 현재 기본 디스플레이의 전체 픽셀 크기, 밀도(DPI), 회전 각도를 반환합니다.
     */
    fun screenGeometry(): ScreenGeometry {
        val metrics = DisplayMetrics().also { display.getRealMetrics(it) }
        val bounds = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            windows.maximumWindowMetrics.bounds
        } else {
            null
        }
        return ScreenGeometry(
            bounds?.width() ?: metrics.widthPixels,
            bounds?.height() ?: metrics.heightPixels,
            context.resources.configuration.densityDpi,
            display.rotation
        )
    }

    /**
     * 전달된 `CaptureState`에 맞게 오버레이 창을 추가하거나 상태를 갱신합니다.
     * - `Live` 상태에서 영역이 동일하면 기존 창을 유지하고 `liveState`만 교체해 깜빡임을 방지합니다.
     */
    fun render(state: CaptureState, onIntent: (CaptureIntent) -> Unit) {
        if (state is CaptureState.Live && state.region == liveState?.region) {
            liveState = state
            return
        }
        clear()
        if (state is CaptureState.Live) {
            liveState = state
            val region = state.region
            translationView = addOverlay(translationLayout(region)) {
                LiveTranslationOverlay(liveState?.labels.orEmpty())
            }
            // 선택 영역이 화면 위쪽에 있으면 컨트롤 바를 아래에, 아래쪽에 있으면 위에 배치합니다.
            val edge = if (region.centerY() < screenGeometry().height / 2) Gravity.BOTTOM else Gravity.TOP
            shown = addOverlay(controlLayout(edge)) {
                liveState?.let { CaptureOverlayContent(it, onIntent) }
            }
            return
        }

        val params = when (state) {
            is CaptureState.Selecting -> layout(MATCH, MATCH, Gravity.TOP or Gravity.START).apply {
                flags = flags or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    setFitInsetsTypes(0)
                    layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    @Suppress("DEPRECATION")
                    layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }
            is CaptureState.LanguagePacks -> {
                val screen = screenGeometry()
                layout(minOf(dp(420), screen.width - dp(32)), screen.height / 2, Gravity.CENTER)
            }
            else -> controlLayout(Gravity.TOP)
        }
        shown = addOverlay(params) { CaptureOverlayContent(state, onIntent) }
    }

    /**
     * OCR용 원본 화면을 캡처하기 직전에 번역 오버레이(및 선택 영역과 겹치는 컨트롤 바)를 잠시 숨기거나 복원합니다.
     *
     * @param hidden `true`이면 캡처 방해 요소를 투명(`alpha = 0f`) 처리, `false`이면 복원.
     * @return 실제로 숨겨진 오버레이가 있어 화면 반영 대기(`OVERLAY_SETTLE_MS`)가 필요한지 여부.
     */
    fun setSamplingHidden(hidden: Boolean): Boolean {
        val current = liveState ?: return false
        translationView?.alpha = if (hidden) 0f else 1f
        val controls = shown ?: return current.labels.isNotEmpty()
        val position = IntArray(2).also(controls::getLocationOnScreen)
        val hideControls = hidden && (!controls.isLaidOut || Rect.intersects(
            current.region,
            Rect(position[0], position[1], position[0] + controls.width, position[1] + controls.height)
        ))
        controls.alpha = if (hideControls) 0f else 1f
        return hidden && (current.labels.isNotEmpty() || hideControls)
    }

    /** LifecycleOwner와 SavedStateRegistryOwner를 연결한 `ComposeView`를 생성해 WindowManager에 부착합니다. */
    private fun addOverlay(params: WindowManager.LayoutParams, content: @Composable () -> Unit): ComposeView {
        val view = ComposeView(context).apply {
            id = View.generateViewId()
            setViewTreeLifecycleOwner(this@CaptureOverlay)
            setViewTreeSavedStateRegistryOwner(this@CaptureOverlay)
            setContent(content)
        }
        windows.addView(view, params)
        return view
    }

    /** 모든 오버레이 창을 제거하고 생명주기를 `DESTROYED`로 전환합니다. */
    fun close() {
        clear()
        registry.currentState = Lifecycle.State.DESTROYED
    }

    /** 현재 표시된 모든 오버레이 뷰를 WindowManager에서 즉시 제거하고 컴포지션을 해제합니다. */
    private fun clear() {
        listOfNotNull(shown, translationView).forEach { view ->
            windows.removeViewImmediate(view)
            view.disposeComposition()
        }
        shown = null
        translationView = null
        liveState = null
    }

    /** 우측 상단 또는 우측 하단에 배치되는 플로팅 컨트롤 바용 `LayoutParams`를 생성합니다. */
    private fun controlLayout(edge: Int) = layout(WRAP, WRAP, edge or Gravity.END).apply {
        x = dp(12)
        y = dp(16)
    }

    /**
     * 선택된 영역(`region`)과 정확히 일치하는 위치·크기의 번역 표시용 `LayoutParams`를 생성합니다.
     * - `FLAG_NOT_TOUCHABLE`로 아래 앱의 터치를 방해하지 않습니다.
     * - `alpha = 0.94f`로 약간의 투명을 유지해 패시브 감시 캡처 시 라벨 뒤의 화면 변화를 감지할 수 있게 합니다.
     */
    @SuppressLint("RtlHardcoded")
    private fun translationLayout(region: Rect) =
        layout(region.width(), region.height(), Gravity.TOP or Gravity.LEFT).apply {
            x = region.left
            y = region.top
            flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                setFitInsetsTypes(0)
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                @Suppress("DEPRECATION")
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
            // Keep slight transparency so passive capture can still detect screen changes under labels.
            alpha = 0.94f
        }

    /** 포커스를 빼앗지 않는(`FLAG_NOT_FOCUSABLE`) 반투명 오버레이 공통 `LayoutParams`를 생성합니다. */
    private fun layout(width: Int, height: Int, gravity: Int) = WindowManager.LayoutParams(
        width, height, windowType, WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
        PixelFormat.TRANSLUCENT
    ).apply { this.gravity = gravity }

    /** `dp` 값을 현재 디스플레이 밀도 기준 픽셀(`Int`)로 변환합니다. */
    private fun dp(value: Int) = (value * context.resources.displayMetrics.density).roundToInt()

    private companion object {
        const val MATCH = WindowManager.LayoutParams.MATCH_PARENT
        const val WRAP = WindowManager.LayoutParams.WRAP_CONTENT
    }
}

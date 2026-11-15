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

@Suppress("DEPRECATION")
internal class CaptureOverlay(service: Context) : SavedStateRegistryOwner {
    private val windowType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
    } else {
        WindowManager.LayoutParams.TYPE_PHONE
    }
    private val display = checkNotNull(
        service.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
    )
    private val displayContext = service.createDisplayContext(display)
    private val context = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        displayContext.createWindowContext(windowType, null)
    } else {
        displayContext
    }
    private val windows = context.getSystemService(WindowManager::class.java)
    private val registry = LifecycleRegistry(this)
    private val savedState = SavedStateRegistryController.create(this)
    override val lifecycle: Lifecycle get() = registry
    override val savedStateRegistry get() = savedState.savedStateRegistry
    private var shown: ComposeView? = null
    private var translationView: ComposeView? = null
    private var liveState by mutableStateOf<CaptureState.Live?>(null)

    init {
        savedState.performAttach()
        savedState.performRestore(null)
        registry.currentState = Lifecycle.State.RESUMED
    }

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

    fun close() {
        clear()
        registry.currentState = Lifecycle.State.DESTROYED
    }

    private fun clear() {
        listOfNotNull(shown, translationView).forEach { view ->
            windows.removeViewImmediate(view)
            view.disposeComposition()
        }
        shown = null
        translationView = null
        liveState = null
    }

    private fun controlLayout(edge: Int) = layout(WRAP, WRAP, edge or Gravity.END).apply {
        x = dp(12)
        y = dp(16)
    }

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

    private fun layout(width: Int, height: Int, gravity: Int) = WindowManager.LayoutParams(
        width, height, windowType, WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
        PixelFormat.TRANSLUCENT
    ).apply { this.gravity = gravity }

    private fun dp(value: Int) = (value * context.resources.displayMetrics.density).roundToInt()

    private companion object {
        const val MATCH = WindowManager.LayoutParams.MATCH_PARENT
        const val WRAP = WindowManager.LayoutParams.WRAP_CONTENT
    }
}

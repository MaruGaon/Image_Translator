package com.example.imagetranslator

import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Handler
import androidx.core.graphics.createBitmap
import java.nio.ByteBuffer

/**
 * 캡처 시점의 화면 해상도, 밀도(DPI), 회전 각도를 묶어 표현하는 불변 데이터 클래스.
 * 화면 크기나 회전이 바뀌었는지 비교할 때 사용합니다.
 */
internal data class ScreenGeometry(
    val width: Int,
    val height: Int,
    val densityDpi: Int,
    val rotation: Int
)

/**
 * `MediaProjection` 기반의 가상 디스플레이(`VirtualDisplay`)와 `ImageReader`를 이용해
 * 화면에서 지정된 사각형 영역만 `Bitmap`으로 잘라 캡처하는 클래스.
 */
internal class SelectedRegionCapture(
    projection: MediaProjection,
    screen: ScreenGeometry,
    private val handler: Handler
) {
    /** 화면 미러링 출력을 받는 가상 디스플레이 (필요할 때만 `surface`를 연결해 전력·부하를 줄임). */
    private val display = checkNotNull(
        projection.createVirtualDisplay(
            "Selected region",
            screen.width, screen.height, screen.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            null, null, handler
        )
    )

    /** 가상 디스플레이 프레임을 RGBA 이미지로 수신하는 리더. */
    private var reader: ImageReader? = null

    /** 현재 `reader`가 생성된 화면 지오메트리 (화면 변경 시 재생성 판단용). */
    private var readerGeometry: ScreenGeometry? = null

    /** 현재 단일 프레임 캡처 요청이 진행 중인지 여부. */
    private var reading = false

    /** 픽셀 크롭 시 매번 할당을 피하기 위해 재사용하는 Direct ByteBuffer. */
    private var cropBuffer: ByteBuffer? = null

    /**
     * 지정된 영역(`selection`)의 최신 화면 프레임 1장을 비동기로 캡처해 `onFrame`으로 전달합니다.
     * 캡처가 끝나거나 오류가 나면 즉시 `cancel()`로 가상 디스플레이 surface 연결을 끊습니다.
     */
    fun read(screen: ScreenGeometry, selection: Rect, onFrame: (Bitmap?) -> Unit) {
        val region = Rect(selection)
        if (!region.intersect(0, 0, screen.width, screen.height)) {
            onFrame(null)
            return
        }
        try {
            val source = readerFor(screen)
            // 이전에 버퍼에 남아 있을 수 있는 오래된 프레임을 비웁니다.
            source.acquireLatestImage()?.close()
            reading = true
            source.setOnImageAvailableListener({ available ->
                if (reading && reader === available) {
                    val bitmap = try {
                        available.acquireLatestImage()?.use { crop(it, region) }
                    } catch (_: RuntimeException) {
                        cancel()
                        onFrame(null)
                        return@setOnImageAvailableListener
                    }
                    if (bitmap != null) {
                        cancel()
                        onFrame(bitmap)
                    }
                }
            }, handler)
            display.surface = source.surface
        } catch (_: RuntimeException) {
            cancel()
            onFrame(null)
        }
    }

    /** 진행 중인 프레임 대기를 중단하고 리스너 및 가상 디스플레이 surface 연결을 해제합니다. */
    fun cancel() {
        if (!reading) return
        reading = false
        reader?.setOnImageAvailableListener(null, null)
        display.surface = null
    }

    /** `ImageReader`, `VirtualDisplay`, 재사용 버퍼 등 모든 네이티브 리소스를 해제합니다. */
    fun close() {
        cancel()
        reader?.close()
        reader = null
        display.release()
        cropBuffer = null
    }

    /** 현재 화면 크기·밀도에 맞는 `ImageReader`를 반환하거나, 해상도가 달라졌으면 재생성합니다. */
    private fun readerFor(screen: ScreenGeometry): ImageReader {
        val existing = reader
        if (existing != null && readerGeometry == screen) return existing
        existing?.close()
        reader = null
        display.resize(screen.width, screen.height, screen.densityDpi)
        return ImageReader.newInstance(screen.width, screen.height, PixelFormat.RGBA_8888, 2).also {
            reader = it
            readerGeometry = screen
        }
    }

    /**
     * 전체 화면 `Image` 버퍼에서 `region` 영역의 픽셀만 행 단위로 복사해 `Bitmap`으로 생성합니다.
     * 행 끝의 패딩(`rowStride` 차이)을 건너뛰어 정확한 선택 영역만 추출합니다.
     */
    private fun crop(image: Image, region: Rect): Bitmap {
        val plane = image.planes[0]
        val bitmap = createBitmap(region.width(), region.height())
        val pixels = cropBuffer?.takeIf { it.capacity() >= bitmap.byteCount }
            ?: ByteBuffer.allocateDirect(bitmap.byteCount).also { cropBuffer = it }
        pixels.clear()
        val source = plane.buffer
        val rowBytes = region.width() * plane.pixelStride
        // Copy only the selected pixels and skip padding at the end of each screen row.
        for (row in region.top until region.bottom) {
            val start = row * plane.rowStride + region.left * plane.pixelStride
            source.limit(start + rowBytes)
            source.position(start)
            pixels.put(source)
        }
        pixels.flip()
        bitmap.copyPixelsFromBuffer(pixels)
        return bitmap
    }
}

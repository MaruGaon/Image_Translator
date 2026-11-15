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

internal data class ScreenGeometry(
    val width: Int,
    val height: Int,
    val densityDpi: Int,
    val rotation: Int
)

internal class SelectedRegionCapture(
    projection: MediaProjection,
    screen: ScreenGeometry,
    private val handler: Handler
) {
    private val display = checkNotNull(
        projection.createVirtualDisplay(
            "Selected region",
            screen.width, screen.height, screen.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            null, null, handler
        )
    )
    private var reader: ImageReader? = null
    private var readerGeometry: ScreenGeometry? = null
    private var reading = false
    private var cropBuffer: ByteBuffer? = null

    fun read(screen: ScreenGeometry, selection: Rect, onFrame: (Bitmap?) -> Unit) {
        val region = Rect(selection)
        if (!region.intersect(0, 0, screen.width, screen.height)) {
            onFrame(null)
            return
        }
        try {
            val source = readerFor(screen)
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

    fun cancel() {
        if (!reading) return
        reading = false
        reader?.setOnImageAvailableListener(null, null)
        display.surface = null
    }

    fun close() {
        cancel()
        reader?.close()
        reader = null
        display.release()
        cropBuffer = null
    }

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

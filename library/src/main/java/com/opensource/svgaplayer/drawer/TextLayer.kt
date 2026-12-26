package com.opensource.svgaplayer.drawer

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ComposeShader
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Shader
import com.opensource.svgaplayer.utils.log.LogUtils

/**
 * The scroll cycle includes the entire text and its gap. Only the current window needs pixels.
 * A Picture prepared on a worker can later be played on hardware, so use the same limits everywhere.
 */
internal class TextLayer(
    val width: Int,
    val height: Int,
    val cycleWidth: Int,
    private val drawContent: (Canvas) -> Unit,
) {
    companion object {
        const val CACHE_BYTES = 16 * 1024 * 1024
        private const val MAX_SCROLL_BYTES = 4 * 1024 * 1024
    }

    private class Window(val start: Int, val bitmap: Bitmap, val shader: ScrollShader?)

    private class ScrollShader(bitmap: Bitmap, mode: Shader.TileMode, fade: Shader) {
        val matrix = Matrix()
        val image = BitmapShader(bitmap, mode, Shader.TileMode.CLAMP)
        val composed = ComposeShader(image, fade, PorterDuff.Mode.DST_IN)
    }

    val scrolling = cycleWidth > width
    private val bitmapWidth = chooseBitmapWidth()
    // Reserve one ARGB_8888 window. Its size stays constant when the window moves.
    val cacheBytes = (bitmapWidth * height * 4).coerceAtLeast(1)

    private var window: Window? = null
    private var drawDirectly = bitmapWidth == 0
    private var fadePaint: Paint? = null
    private val fade = if (scrolling) {
        val ratio = (24f / width).coerceIn(0.08f, 0.18f)
        LinearGradient(0f, 0f, width.toFloat(), 0f,
            intArrayOf(Color.TRANSPARENT, Color.BLACK, Color.BLACK, Color.TRANSPARENT),
            floatArrayOf(0f, ratio, 1f - ratio, 1f), Shader.TileMode.CLAMP)
    } else null

    private fun chooseBitmapWidth(): Int {
        if (height !in 1..MAX_HARDWARE_BITMAP_SIZE || width !in 1..MAX_HARDWARE_BITMAP_SIZE) return 0
        val budget = if (scrolling) MAX_SCROLL_BYTES else CACHE_BYTES
        val limit = minOf(MAX_HARDWARE_BITMAP_SIZE, budget / (height * 4))
        if (cycleWidth <= limit) return cycleWidth
        // Avoid rebuilding a nearly viewport-sized bitmap on every small advance.
        if (limit < width + minOf(width, 128)) return 0
        return minOf(limit, maxOf(512, 2 * width))
    }

    fun draw(canvas: Canvas, offset: Float, paint: Paint) {
        if (drawDirectly) return drawDirect(canvas, offset, paint)
        var current = window
        var local = offset - (current?.start ?: 0)
        if (local < 0f) local += cycleWidth
        if (current == null || (bitmapWidth < cycleWidth && local + width > bitmapWidth)) {
            val start = if (bitmapWidth == cycleWidth) 0 else offset.toInt()
            current = rasterize(start)
            window = current
            if (current == null) {
                // Do not retry a failed allocation on every frame.
                drawDirectly = true
                return drawDirect(canvas, offset, paint)
            }
            local = offset - start
        }
        val shader = current.shader
        if (shader == null) {
            canvas.drawBitmap(current.bitmap, 0f, 0f, paint)
            return
        }
        shader.matrix.setTranslate(-local, 0f)
        shader.image.setLocalMatrix(shader.matrix)
        paint.shader = shader.composed
        try {
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)
        } finally {
            paint.shader = null
        }
    }

    private fun rasterize(start: Int): Window? {
        // Never erase, reuse or recycle a published window. Previous display lists may still draw it.
        val next = try {
            Bitmap.createBitmap(bitmapWidth, height, Bitmap.Config.ARGB_8888)
        } catch (error: OutOfMemoryError) {
            LogUtils.error("SVGACanvasDrawer", error)
            return null
        } catch (error: IllegalArgumentException) {
            LogUtils.error("SVGACanvasDrawer", error)
            return null
        }
        drawRange(Canvas(next), start.toFloat(), bitmapWidth)
        val mode = if (bitmapWidth == cycleWidth) Shader.TileMode.REPEAT else Shader.TileMode.CLAMP
        return Window(start, next, fade?.let { ScrollShader(next, mode, it) })
    }

    // An oversized viewport cannot fit a useful window. The caller has already clipped the layer.
    private fun drawDirect(canvas: Canvas, offset: Float, paint: Paint) {
        val save = canvas.saveLayer(0f, 0f, width.toFloat(), height.toFloat(), paint)
        try {
            drawRange(canvas, offset, width)
            if (fade != null) {
                val mask = fadePaint ?: Paint().apply {
                    shader = fade
                    xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
                }.also { fadePaint = it }
                canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), mask)
            }
        } finally {
            canvas.restoreToCount(save)
        }
    }

    private fun drawRange(canvas: Canvas, start: Float, length: Int) {
        drawAt(canvas, -start)
        // The viewport and each window are at most one cycle wide.
        val next = cycleWidth - start
        if (next < length) drawAt(canvas, next)
    }

    private fun drawAt(canvas: Canvas, x: Float) {
        val save = canvas.save()
        try {
            canvas.translate(x, 0f)
            if (canvas.clipRect(0f, 0f, cycleWidth.toFloat(), height.toFloat())) drawContent(canvas)
        } finally {
            canvas.restoreToCount(save)
        }
    }
}

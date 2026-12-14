package com.opensource.svgaplayer.entities

import android.graphics.Matrix
import android.graphics.Path
import kotlin.math.abs
import kotlin.math.hypot

internal class SvgaClipOval private constructor(
    private val centerX: Float,
    private val centerY: Float,
    private val radiusX: Float,
    private val radiusY: Float,
) : SvgaBitmapClip {
    override val estimatedBytes get() = 32L

    override fun addTransformed(path: Path, matrix: Matrix, values: FloatArray): Boolean {
        if (!matrix.isAffine) return false
        matrix.getValues(values)
        val a = values[Matrix.MSCALE_X]
        val b = values[Matrix.MSKEW_Y]
        val c = values[Matrix.MSKEW_X]
        val d = values[Matrix.MSCALE_Y]

        val ax = a * radiusX
        val by = b * radiusX
        val cx = c * radiusY
        val dy = d * radiusY
        val horizontal = hypot(ax, cx)
        val vertical = hypot(by, dy)
        if (!(horizontal > 0f && horizontal <= MAX_RADIUS && vertical > 0f && vertical <= MAX_RADIUS)) return false
        // A rotated circle remains axis-aligned. Preserve the original path if the
        // transform gives the ellipse a visible tilt.
        if (abs(ax * by + cx * dy) > horizontal * vertical * AXIS_TOLERANCE) return false
        val x = a * centerX + c * centerY + values[Matrix.MTRANS_X]
        val y = b * centerX + d * centerY + values[Matrix.MTRANS_Y]
        if (!x.isFinite() || !y.isFinite()) return false
        path.addOval(x - horizontal, y - vertical, x + horizontal, y + vertical, Path.Direction.CW)
        return true
    }

    companion object {
        private const val CUBIC_HANDLE = 0.55228475f
        private const val MAX_ROUNDING = 0.002f
        private const val RELATIVE_ROUNDING = 0.0002f
        private const val AXIS_TOLERANCE = 0.0001f
        // Bound the visible difference between the standard cubic approximation and the
        // native oval, including the exporter rounding of its control points.
        private const val MAX_RADIUS = 1024f

        fun fromCubics(points: FloatArray): SvgaClipOval? {
            if (points.size != 26) return null
            val ends = intArrayOf(0, 6, 12, 18)
            val left = ends.minOf { points[it] }
            val right = ends.maxOf { points[it] }
            val top = ends.minOf { points[it + 1] }
            val bottom = ends.maxOf { points[it + 1] }
            val radiusX = (right - left) * 0.5f
            val radiusY = (bottom - top) * 0.5f
            if (!radiusX.isFinite() || !radiusY.isFinite() || radiusX <= 0f || radiusY <= 0f) return null
            val centerX = left + radiusX
            val centerY = top + radiusY
            val toleranceX = minOf(MAX_ROUNDING, radiusX * RELATIVE_ROUNDING)
            val toleranceY = minOf(MAX_ROUNDING, radiusY * RELATIVE_ROUNDING)
            val anchors = floatArrayOf(centerX, top, right, centerY, centerX, bottom, left, centerY)

            fun matches(index: Int, x: Float, y: Float) =
                abs(points[index] - x) <= toleranceX && abs(points[index + 1] - y) <= toleranceY

            val start = (0..3).firstOrNull { matches(0, anchors[it * 2], anchors[it * 2 + 1]) } ?: return null
            val clockwise = (start + 1) % 4 * 2
            val direction = if (matches(6, anchors[clockwise], anchors[clockwise + 1])) 1 else 3
            var current = start
            for (offset in 2 until points.size step 6) {
                val next = (current + direction) % 4
                val startX = anchors[current * 2]
                val startY = anchors[current * 2 + 1]
                val endX = anchors[next * 2]
                val endY = anchors[next * 2 + 1]
                if (!matches(offset, startX + CUBIC_HANDLE * (endX - centerX), startY + CUBIC_HANDLE * (endY - centerY)) ||
                    !matches(offset + 2, endX + CUBIC_HANDLE * (startX - centerX), endY + CUBIC_HANDLE * (startY - centerY)) ||
                    !matches(offset + 4, endX, endY)
                ) return null
                current = next
            }
            return SvgaClipOval(centerX, centerY, radiusX, radiusY)
        }
    }
}

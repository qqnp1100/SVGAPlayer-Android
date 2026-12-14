package com.opensource.svgaplayer.entities

import android.graphics.Matrix
import android.graphics.Path
import java.util.StringTokenizer

/** Immutable geometry used only for hardware-accelerated bitmap clipping. */
internal sealed interface SvgaBitmapClip {
    val estimatedBytes: Long

    /** On failure leave [path] untouched so the caller can copy the original mask. */
    fun addTransformed(path: Path, matrix: Matrix, values: FloatArray): Boolean

    companion object {
        // Bound both the scratch array and the all-edges convexity check.
        private const val MAX_EDGES = 32

        /** Accept only a single, closed contour of explicit cubic segments. */
        fun fromPathData(data: String): SvgaBitmapClip? {
            val edges = data.count { it == 'C' || it == 'c' }
            if (edges !in 3..MAX_EDGES) return null
            val tokens = StringTokenizer(data.trim(), "MCcZz", true)
            val points = FloatArray(2 + edges * 6)
            if (tokens.nextToken() != "M" || !readPoints(tokens, points, 0, 2)) return null
            var straight = true
            var ovalCandidate = edges == 4
            for (i in 2 until points.size step 6) {
                if (!tokens.hasMoreTokens()) return null
                val verb = tokens.nextToken()
                if (verb != "C" && verb != "c") return null
                if (!readPoints(tokens, points, i, 6)) return null
                val relative = verb == "c"
                val x = points[i - 2]
                val y = points[i - 1]
                // Only replace a cubic if both handles coincide with their respective endpoints.
                val startX = if (relative) 0f else x
                val startY = if (relative) 0f else y
                if (points[i] != startX || points[i + 1] != startY ||
                    points[i + 2] != points[i + 4] || points[i + 3] != points[i + 5]
                ) straight = false
                if (relative) {
                    ovalCandidate = false
                    points[i + 4] += x
                    points[i + 5] += y
                    if (!points[i + 4].isFinite() || !points[i + 5].isFinite()) return null
                }
                if (!straight && !ovalCandidate) return null
            }
            if (!tokens.hasMoreTokens()) return null
            val close = tokens.nextToken()
            if ((close != "Z" && close != "z") || tokens.hasMoreTokens()) return null
            if (!straight) return SvgaClipOval.fromCubics(points)
            if (points[edges * 6] != points[0] || points[edges * 6 + 1] != points[1]) return null
            return SvgaClipPolygon.fromCubics(points, edges)
        }

        private fun readPoints(tokens: StringTokenizer, points: FloatArray, offset: Int, count: Int): Boolean {
            if (!tokens.hasMoreTokens()) return false
            val coordinates = StringTokenizer(tokens.nextToken(), " ")
            for (i in offset until offset + count) {
                if (!coordinates.hasMoreTokens()) return false
                val value = coordinates.nextToken().toFloatOrNull() ?: return false
                if (!value.isFinite()) return false
                points[i] = value
            }
            return !coordinates.hasMoreTokens()
        }
    }
}

private class SvgaClipPolygon private constructor(private val vertices: FloatArray) : SvgaBitmapClip {
    override val estimatedBytes get() = 40L + vertices.size * 4L

    override fun addTransformed(path: Path, matrix: Matrix, values: FloatArray): Boolean {
        path.moveTo(vertices[0], vertices[1])
        for (i in 2 until vertices.size step 2) path.lineTo(vertices[i], vertices[i + 1])
        path.close()
        path.transform(matrix)
        return true
    }

    companion object {
        fun fromCubics(points: FloatArray, edges: Int): SvgaClipPolygon? {
            // Each other vertex must lie strictly on the same side of every edge.
            // Checking only adjacent turns would also admit self-intersecting stars.
            var direction = 0
            for (i in 0 until edges) {
                val x = points[i * 6].toDouble()
                val y = points[i * 6 + 1].toDouble()
                val dx = points[i * 6 + 6] - x
                val dy = points[i * 6 + 7] - y
                for (j in 0 until edges) {
                    if (j == i || j == (i + 1) % edges) continue
                    val cross = dx * (points[j * 6 + 1] - y) - dy * (points[j * 6] - x)
                    if (cross == 0.0) return null
                    val side = if (cross > 0.0) 1 else -1
                    if (direction != 0 && direction != side) return null
                    direction = side
                }
            }
            return SvgaClipPolygon(FloatArray(edges * 2) { points[it / 2 * 6 + it % 2] })
        }
    }
}

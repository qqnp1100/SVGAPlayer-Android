package com.opensource.svgaplayer.entities

import com.opensource.svgaplayer.proto.FrameEntity
import org.junit.Assert.*
import org.junit.Test

class SvgaClipOvalTest {
    private val oval = "M0 -10 C-5.523 -10 -10 -5.523 -10 0 " +
        "C-10 5.523 -5.523 10 0 10 C5.523 10 10 5.523 10 0 C10 -5.523 5.523 -10 0 -10 Z"

    @Test fun recognizesAnOvalWithRoundedControlPoints() {
        assertTrue(SvgaBitmapClip.fromPathData(oval) is SvgaClipOval)
    }

    @Test fun leavesCustomCurvesAndExtraContoursAsPaths() {
        assertNull(SvgaBitmapClip.fromPathData(oval.replace("C-5.523 -10", "C-5.4 -10")))
        assertNull(SvgaBitmapClip.fromPathData("$oval M1 1 L2 2 Z"))
    }

    @Test fun preparesClipWhenDecodingAndKeepsOriginalPathForOtherDraws() {
        val pool = SvgaFramePool()
        val source = FrameEntity.Builder().clipPath(oval.replace(" ", ",")).build()
        val frame = pool.frame(source, null)
        assertTrue(frame.bitmapClip is SvgaClipOval)
        assertSame(frame.bitmapClip, pool.frame(source, null).bitmapClip)
        assertEquals(oval, frame.maskPath?.pathData)
        assertNull(pool.frame(FrameEntity.Builder().build(), null).bitmapClip)
    }

    @Test fun recognizesClosedConvexMasksWithAbsoluteAndRelativeStraightCubics() {
        val absolute = "M1 2 C1 2 11 2 11 2 C11 2 1 12 1 12 C1 12 1 2 1 2 Z"
        val relative = "M1 2 c0 0 10 0 10 0 c0 0 -10 10 -10 10 c0 0 0 -10 0 -10 z"
        for (data in listOf(absolute, relative)) {
            assertNotNull(SvgaBitmapClip.fromPathData(data))
            assertNull(SvgaBitmapClip.fromPathData(data.dropLast(1)))
            assertNull(SvgaBitmapClip.fromPathData("$data $data"))
        }
        assertNull(SvgaBitmapClip.fromPathData(absolute.replaceFirst("C1 2", "C1 2.1")))
        assertNull(SvgaBitmapClip.fromPathData(relative.replaceFirst("c0 0", "c0.1 0")))
        assertNull(SvgaBitmapClip.fromPathData(absolute.replace("1 2 1 2 Z", "2 2 2 2 Z")))
    }

    @Test fun rejectsConcaveSelfIntersectingDegenerateAndMalformedMasks() {
        fun polygon(vararg vertices: String) = buildString {
            append("M${vertices[0]}")
            for (i in vertices.indices) {
                val next = vertices[(i + 1) % vertices.size]
                append(" C${vertices[i]} $next $next")
            }
            append(" Z")
        }
        for (data in listOf(
            polygon("0 0", "8 0", "1 1", "0 8"),
            polygon("0 0", "8 8", "0 8", "8 0"),
            polygon("0 0", "4 0", "8 0"),
            polygon("0 0", "8 0", "8 0", "0 8"),
            polygon("0 0", "NaN 0", "0 8"),
            oval.replaceFirst("C-5.523", "C"),
            oval.replaceFirst("C-5.523", "C1 2"),
            "M0 0 C C C",
        )) assertNull(data, SvgaBitmapClip.fromPathData(data))
    }
}

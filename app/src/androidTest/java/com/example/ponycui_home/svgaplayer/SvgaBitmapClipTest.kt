package com.example.ponycui_home.svgaplayer

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathIterator
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.opensource.svgaplayer.SvgaRenderOptions
import com.opensource.svgaplayer.SvgaResource
import com.opensource.svgaplayer.entities.SVGAPathEntity
import com.opensource.svgaplayer.proto.FrameEntity
import com.opensource.svgaplayer.proto.Layout
import com.opensource.svgaplayer.proto.MovieEntity
import com.opensource.svgaplayer.proto.MovieParams
import com.opensource.svgaplayer.proto.SpriteEntity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.DeflaterOutputStream

class SvgaBitmapClipTest {
    private val outline = "M12 13 C12 13 232 39 232 39 c0 0 -30 178 -30 178 " +
        "C202 217 42 222 42 222 C42 222 12 13 12 13 Z"

    // Use Android's own cubics as the reference so this works across Skia versions.
    private fun original() = Path().apply {
        moveTo(12f, 13f)
        cubicTo(12f, 13f, 232f, 39f, 232f, 39f)
        rCubicTo(0f, 0f, -30f, 178f, -30f, 178f)
        cubicTo(202f, 217f, 42f, 222f, 42f, 222f)
        cubicTo(42f, 222f, 12f, 13f, 12f, 13f)
        close()
    }

    private fun bitmap() = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888)

    @Test fun dashedVectorKeepsOriginalCubics() {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 7f
            pathEffect = DashPathEffect(floatArrayOf(12f, 8f), 0f)
        }
        val expected = bitmap()
        val actual = bitmap()
        try {
            Canvas(expected).drawPath(original(), paint)
            val parsed = Path()
            SVGAPathEntity(outline).buildPath(parsed)
            Canvas(actual).drawPath(parsed, paint)
            assertTrue(expected.sameAs(actual))
        } finally {
            expected.recycle()
            actual.recycle()
        }
    }

    private suspend fun resource(vararg masks: String): SvgaResource {
        val frames = masks.map {
            FrameEntity.Builder().alpha(1f).layout(Layout(0f, 0f, 256f, 256f)).clipPath(it).build()
        }
        val movie = MovieEntity("2.0", MovieParams(256f, 256f, 30, frames.size), emptyMap(),
            listOf(SpriteEntity("layer", frames, null)), emptyList())
        val bytes = ByteArrayOutputStream().also { output ->
            DeflaterOutputStream(output).use { it.write(MovieEntity.ADAPTER.encode(movie)) }
        }.toByteArray()
        val cache = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        return SvgaResource.decode(bytes.inputStream(), cache)
    }

    @Test fun softwareBitmapMaskKeepsOriginalCubicsAfterPreparation() = runBlocking {
        val resource = resource(outline)
        val source = bitmap().apply { eraseColor(Color.RED) }
        val expected = bitmap()
        val actual = bitmap()
        try {
            Canvas(expected).apply {
                clipPath(original())
                drawBitmap(source, 0f, 0f, null)
            }
            resource.newRenderer().use { renderer ->
                renderer.bindings.setDynamicImage(source, "layer")
                renderer.prepare(256, 256)
                renderer.draw(Canvas(actual), 256, 256, 0, 0L)
            }
            assertTrue(expected.sameAs(actual))
        } finally {
            source.recycle()
            expected.recycle()
            actual.recycle()
        }
    }

    @Test
    @SdkSuppress(minSdkVersion = 34)
    fun switchAppliesToBothMasksOnTheSameRenderer() = runBlocking {
        val initial = SvgaRenderOptions.bitmapClipOptimizationEnabled
        assertTrue(initial)
        val oval = "M100 0 C155.228 0 200 44.772 200 100 C200 155.228 155.228 200 100 200 " +
            "C44.772 200 0 155.228 0 100 C0 44.772 44.772 0 100 0 Z"
        val source = bitmap()
        val target = bitmap()
        // Inspect the path handed to the hardware branch independently of GPU antialiasing.
        val canvas = object : Canvas(target) {
            val verbs = mutableListOf<Int>()
            override fun isHardwareAccelerated() = true
            override fun clipPath(path: Path): Boolean {
                verbs.addAll(path.pathIterator.asSequence().map { it.verb })
                return true
            }
        }
        try {
            resource(outline, oval).newRenderer().use { renderer ->
                renderer.bindings.setDynamicImage(source, "layer")
                fun cubicCount(frame: Int): Int {
                    canvas.verbs.clear()
                    renderer.draw(canvas, 256, 256, frame, 0L)
                    assertTrue(canvas.verbs.isNotEmpty())
                    return canvas.verbs.count { it == PathIterator.VERB_CUBIC }
                }
                for (frame in 0..1) {
                    assertEquals(0, cubicCount(frame))
                    SvgaRenderOptions.bitmapClipOptimizationEnabled = false
                    assertEquals(4, cubicCount(frame))
                    SvgaRenderOptions.bitmapClipOptimizationEnabled = true
                    assertEquals(0, cubicCount(frame))
                }
            }
        } finally {
            SvgaRenderOptions.bitmapClipOptimizationEnabled = initial
            target.recycle()
            source.recycle()
        }
    }
}

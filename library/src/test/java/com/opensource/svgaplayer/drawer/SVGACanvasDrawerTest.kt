package com.opensource.svgaplayer.drawer

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RenderNode
import android.text.BoringLayout
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.widget.ImageView
import com.opensource.svgaplayer.SVGADynamicEntity
import com.opensource.svgaplayer.SVGAVideoEntity
import com.opensource.svgaplayer.proto.FrameEntity
import com.opensource.svgaplayer.proto.MovieEntity
import com.opensource.svgaplayer.proto.MovieParams
import com.opensource.svgaplayer.proto.SpriteEntity
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import com.opensource.svgaplayer.proto.Layout as FrameLayout

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30, 35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Suppress("DEPRECATION")
class SVGACanvasDrawerTest {
    private val width = 128
    private val height = 48
    private val dynamic = SVGADynamicEntity()
    private val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 24f; color = Color.WHITE }
    private fun bitmap(w: Int = width, h: Int = height) = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)

    private fun sprite(key: String, w: Int = width, h: Int = height): SpriteEntity {
        val frame = FrameEntity.Builder().alpha(1f).layout(FrameLayout(0f, 0f, w.toFloat(), h.toFloat())).build()
        return SpriteEntity(key, listOf(frame), null)
    }

    private fun drawer(vararg sprites: SpriteEntity): SVGACanvasDrawer {
        val movie = MovieEntity.Builder().params(MovieParams(width.toFloat(), height.toFloat(), 20, 1))
            .sprites(sprites.toList()).build()
        return SVGACanvasDrawer(SVGAVideoEntity(movie, File(".")), dynamic)
    }

    private fun SVGACanvasDrawer.render(canvas: Canvas, time: Long = 0L) =
        renderFrame(canvas, 0, ImageView.ScaleType.FIT_XY, width, height, time)

    @Test fun textAndSizedDrawerNeverQueryCanvasLimits() {
        val canvas = object : Canvas(bitmap()) {
            override fun isHardwareAccelerated() = true
            override fun getMaximumBitmapWidth(): Int = error("Synchronous width query")
            override fun getMaximumBitmapHeight(): Int = error("Synchronous height query")
        }
        val sizes = mutableListOf<Pair<Int, Int>>()
        for (key in listOf("text", "oversize", "invalid", "tooTall")) {
            dynamic.setDynamicDrawerSized({ _, _, w, h -> sizes.add(w to h) }, key)
        }
        dynamic.setDynamicImage(bitmap(), "text")
        dynamic.setDynamicText("label", paint, "text")
        drawer(sprite("text"), sprite("oversize", Int.MAX_VALUE), sprite("invalid", h = 0),
            sprite("tooTall", h = 4097)).render(canvas)
        assertEquals(listOf(width to height), sizes)
    }

    @Test fun softwareDrawerStillChecksTheByteBudget() {
        var calls = 0
        dynamic.setDynamicDrawerSized({ _, _, _, _ -> calls++; true }, "test")
        drawer(sprite("test", 8192, 2048), sprite("test", 8192, 2049)).render(Canvas(bitmap()))
        assertEquals(1, calls)
    }

    @Test fun pictureRecordedForHardwareUsesTheDestinationLimit() {
        val calls = mutableListOf<Int>()
        dynamic.setDynamicDrawerSized({ _, _, w, _ -> calls.add(w) }, "test")
        val drawer = drawer(sprite("test", 4096), sprite("test", 4097))
        val node = RenderNode("static frame").apply { setPosition(0, 0, width, height) }
        val recording = StaticFrameRecording(width, height, hardwareAccelerated = true)
        try {
            val target = node.beginRecording()
            drawer.renderFrame(target, 0, ImageView.ScaleType.FIT_XY, width, height, 0L, recording = recording)
            recording.finishRecording()
            recording.draw(target)
        } finally {
            node.endRecording()
        }
        assertEquals(listOf(4096), calls)
    }

    private class CaptureCanvas(bitmap: Bitmap) : Canvas(bitmap) {
        val drawn = mutableListOf<Bitmap>()
        override fun drawBitmap(bitmap: Bitmap, left: Float, top: Float, paint: Paint?) {
            drawn.add(bitmap)
            super.drawBitmap(bitmap, left, top, paint)
        }
    }

    @Test fun previouslyRecordedTextSurvivesInvalidationAndClear() {
        dynamic.setDynamicImage(bitmap(), "text")
        dynamic.setDynamicText("first", paint, "text")
        val drawer = drawer(sprite("text"))
        val canvas = CaptureCanvas(bitmap())
        drawer.render(canvas)
        val first = canvas.drawn.single()
        val node = RenderNode("cached text").apply { setPosition(0, 0, width, height) }
        try {
            drawer.render(node.beginRecording())
        } finally {
            node.endRecording()
        }
        dynamic.setDynamicText("second", paint, "text")
        drawer.render(canvas)
        assertNotSame(first, canvas.drawn.last())
        assertFalse(first.isRecycled)
        val second = canvas.drawn.last()
        dynamic.setDynamicImage(bitmap(width * 2), "text")
        drawer.render(canvas)
        assertEquals(width * 2, canvas.drawn.last().width)
        assertFalse(second.isRecycled)
        drawer.clearCaches()
        assertFalse(canvas.drawn.last().isRecycled)
    }

    @Test fun textCacheEvictionDoesNotRecyclePreviousDraws() {
        val image = bitmap(1536, 1536)
        for (key in listOf("first", "second")) {
            dynamic.setDynamicImage(image, key)
            dynamic.setDynamicText(key, paint, key)
        }
        val canvas = CaptureCanvas(bitmap())
        val drawer = drawer(sprite("first"), sprite("second"))
        drawer.render(canvas)
        assertEquals(2, canvas.drawn.size)
        assertTrue(canvas.drawn.none { it.isRecycled })
        drawer.render(canvas)
        assertNotSame("Two 9 MiB entries exceed the 16 MiB cache", canvas.drawn[0], canvas.drawn[2])
    }

    @Test fun clearingMatteDropsTheReferenceWithoutRecycling() {
        val values = SVGACanvasDrawer.ShareValues()
        values.shareMatteCanvas(width, height)
        val matte = checkNotNull(values.sharedMatteBitmap())
        values.clear()
        assertNull(values.sharedMatteBitmap())
        assertFalse(matte.isRecycled)
    }

    @Test fun longPlainTextShowsTheTailBeyondTheBitmapLimit() = checkTail { source ->
        dynamic.setDynamicText(source, paint, "text")
    }

    @Test fun longBoringLayoutShowsTheTailBeyondTheBitmapLimit() = checkTail { source ->
        val layout = BoringLayout.make(source, paint, width, Layout.Alignment.ALIGN_CENTER,
            1f, 0f, BoringLayout.isBoring(source, paint), false)
        dynamic.setDynamicText(layout, "text")
    }

    @Test fun longStaticLayoutShowsTheTailOfTheOriginalUnellipsizedText() = checkTail { source ->
        val layout = StaticLayout.Builder.obtain(source, 0, source.length, paint, width)
            .setEllipsize(TextUtils.TruncateAt.END).setMaxLines(1).build()
        dynamic.setDynamicText(layout, "text", source)
    }

    private fun checkTail(bind: (String) -> Unit) {
        val prefix = " ".repeat(8_000)
        val distance = paint.measureText(prefix) - 24f
        assertTrue(distance > 32_766)
        dynamic.setDynamicImage(bitmap(), "text")
        bind(prefix + "TAIL")
        dynamic.setDynamicTextScrollSpeed("text", distance * 10f)
        val drawer = drawer(sprite("text"))
        val blank = bitmap()
        val output = bitmap()
        drawer.render(Canvas(output))
        assertTrue(drawer.hasActiveScrollingText)
        assertTrue(blank.sameAs(output))
        drawer.render(Canvas(output), 100_000_000L)
        assertFalse("Tail must appear after scrolling past 32,766 px", blank.sameAs(output))
    }

    @Test fun staticFrameReplaysLongTextWithoutRecordingTheBackgroundAgain() {
        var draws = 0
        dynamic.setDynamicDrawer({ _, _ -> draws++; true }, "background")
        dynamic.setDynamicImage(bitmap(), "text")
        val prefix = " ".repeat(8_000)
        dynamic.setDynamicText(prefix + "END", paint, "text")
        dynamic.setDynamicTextScrollSpeed("text", (paint.measureText(prefix) - 24f) * 10f)
        val drawer = drawer(sprite("background"), sprite("text"))
        val first = bitmap()
        val last = bitmap()
        drawer.drawStaticFrame(Canvas(first), ImageView.ScaleType.FIT_XY, 0L)
        drawer.drawStaticFrame(Canvas(last), ImageView.ScaleType.FIT_XY, 100_000_000L)
        assertFalse(first.sameAs(last))
        assertEquals(1, draws)
        dynamic.setDynamicText("Hi", paint, "text")
        drawer.drawStaticFrame(Canvas(bitmap()), ImageView.ScaleType.FIT_XY, 200_000_000L)
        assertFalse(drawer.hasActiveScrollingText)
        assertEquals(2, draws)
    }

    @Test fun scrollingWindowReusesPixelsAndWrapsAcrossTheGap() {
        val cycle = 50_000
        val red = Paint().apply { color = Color.RED }
        val blue = Paint().apply { color = Color.BLUE }
        var draws = 0
        val layer = TextLayer(width, height, cycle) { canvas ->
            draws++
            assertTrue(canvas.width < cycle)
            canvas.drawRect(0f, 0f, 100f, height.toFloat(), red)
            canvas.drawRect(cycle - 100f, 0f, cycle - 16f, height.toFloat(), blue)
        }
        fun frame(offset: Float) = bitmap().also { layer.draw(Canvas(it), offset, Paint()) }
        val first = frame(0f)
        assertEquals(Color.RED, first.getPixel(64, 24))
        assertTrue(Color.alpha(first.getPixel(0, 24)) < 64)
        frame(12.5f)
        assertEquals(1, draws)
        val wrapped = frame(cycle - 64f)
        assertEquals(Color.BLUE, wrapped.getPixel(32, 24))
        assertEquals(Color.TRANSPARENT, wrapped.getPixel(56, 24))
        assertEquals(Color.RED, wrapped.getPixel(80, 24))
        assertEquals(3, draws)
        assertTrue(first.sameAs(frame(0f)))
        assertEquals("The window already contains the start of the next cycle", 3, draws)
    }

    @Test fun tallTextWindowStaysWithinBudgetAndOversizedViewsDrawDirectly() {
        val tall = TextLayer(512, 1024, 100_000) {
            assertTrue(it.width.toLong() * it.height * 4 <= 4 * 1024 * 1024)
            it.drawColor(Color.WHITE)
        }
        val output = bitmap()
        tall.draw(Canvas(output), 0f, Paint())
        assertEquals(Color.WHITE, output.getPixel(100, 24))
        val canvas = Canvas(output)
        canvas.scale(width / 5000f, 1f)
        val wide = TextLayer(5000, height, 100_000) {
            assertSame(canvas, it)
            it.drawRect(80_000f, 0f, 85_000f, height.toFloat(), paint)
        }
        output.eraseColor(Color.TRANSPARENT)
        wide.draw(canvas, 80_000f, Paint().apply { alpha = 128 })
        assertEquals(128, Color.alpha(output.getPixel(64, 24)))
        assertTrue(Color.alpha(output.getPixel(0, 24)) < 64)
    }
}

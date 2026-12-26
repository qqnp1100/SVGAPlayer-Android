package com.opensource.svgaplayer.glide5

import android.content.ContextWrapper
import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RenderNode
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.Looper
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.widget.FrameLayout
import android.widget.ImageView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.setViewTreeLifecycleOwner
import com.bumptech.glide.Glide
import com.bumptech.glide.load.DataSource
import com.bumptech.glide.load.engine.GlideException
import com.bumptech.glide.request.RequestListener
import com.bumptech.glide.request.RequestOptions
import com.bumptech.glide.request.target.Target
import com.opensource.svgaplayer.SVGADynamicEntity
import com.opensource.svgaplayer.SVGADrawable
import com.opensource.svgaplayer.SVGAImageView
import com.opensource.svgaplayer.SvgaDecodeOptions
import com.opensource.svgaplayer.SvgaHiddenBehavior
import com.opensource.svgaplayer.loader.*
import kotlinx.coroutines.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowChoreographer
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
@LooperMode(LooperMode.Mode.PAUSED)
class SvgaGlideLoaderTest {
    @get:Rule val temporary = TemporaryFolder()
    private val context by lazy {
        object : ContextWrapper(RuntimeEnvironment.getApplication()) {
            override fun getApplicationContext() = this
            override fun getCacheDir() = temporary.root
        }
    }
    private lateinit var engine: SvgaEngine
    private lateinit var loader: SvgaImageLoader
    private lateinit var server: MockWebServer
    private lateinit var scope: CoroutineScope
    private val data by lazy {
        ByteArrayOutputStream().also { output ->
            ZipOutputStream(output).use { zip ->
                zip.putNextEntry(ZipEntry("movie.spec"))
                zip.write("""{"movie":{"viewBox":{"width":100,"height":80},"fps":20,"frames":2},"images":{},"sprites":[]}""".toByteArray())
                zip.closeEntry()
            }
        }.toByteArray()
    }
    private fun request(path: String = "/gift.svga") = SvgaRequest(server.url(path).toString())
    private fun response() = MockResponse().setHeader("Cache-Control", "max-age=3600").setBody(Buffer().write(data))

    @Before fun setUp() {
        Glide.tearDown()
        server = MockWebServer().apply { start() }
        engine = SvgaEngine(context)
        loader = SvgaImageLoader(RuntimeEnvironment.getApplication(), engine)
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
    @After fun tearDown() {
        scope.cancel(); loader.close()
        shadowOf(Looper.getMainLooper()).idle()
        engine.close(); Glide.tearDown(); server.shutdown()
    }
    private fun <T> await(task: Deferred<T>): T {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (!task.isCompleted && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        assertTrue("Coroutine did not complete", task.isCompleted)
        return runBlocking { task.await() }
    }
    private fun <T> runTask(block: suspend () -> T): T = await(scope.async { block() })
    private fun png(width: Int, height: Int): File {
        val file = File(temporary.root, "image-$width-$height.png")
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
        return file
    }

    @Test fun glideLoadsPreparedResourcesAndUsesEngineCacheAndProgress() {
        val progress = mutableListOf<SvgaDownloadProgress>()
        server.enqueue(response())
        val resource = runTask { loader.load(request()) { progress.add(it) } }
        assertEquals(2, resource.frames)
        assertEquals(100, resource.width)
        assertTrue(progress.last().completed)
        assertSame(resource, runTask { loader.load(request().copy(cacheOnly = true)) })
        assertEquals(1, server.requestCount)
        assertEquals(1, engine.decodeCount.get())
    }

    @Test fun nonePolicyBypassesGlideAndEngineCaches() {
        val request = request().copy(cachePolicy = SvgaCachePolicy.NONE)
        repeat(2) { server.enqueue(response()); runTask { loader.load(request) } }
        assertEquals(2, server.requestCount)
        assertEquals(2, engine.decodeCount.get())
    }

    @Test fun hostCacheOnlyDefaultsDoNotOverrideSvgaRequestPolicy() {
        loader.imageLoader.applyDefaultRequestOptions(RequestOptions().onlyRetrieveFromCache(true))
        server.enqueue(response())
        assertEquals(2, runTask { loader.load(request()) }.frames)
        assertEquals(1, server.requestCount)
    }

    @Test fun requiredImageFailurePropagatesAndKeepsManagerUsable() {
        val source = png(32, 16)
        val bindings = svgaBindings {
            image("avatar", source, size = 32)
            image("required", File(temporary.root, "missing.png"))
        }
        val failure = runTask { runCatching { bindings.prepare(loader.imageLoader, context, SvgaCachePolicy.NONE) } }
        assertTrue(failure.isFailure)
        // The shared Glide manager remains available after an error and target cleanup.
        val dynamic = runTask {
            svgaBindings { image("avatar", source, size = 32) }.prepare(loader.imageLoader, context, SvgaCachePolicy.NONE)
        }
        assertEquals(Color.RED, dynamic.getDynamicImage("avatar")!!.getPixel(0, 0))
        dynamic.clearDynamicObjects()
    }

    @Test fun cancellingOneSubscriberKeepsTheOtherAndItsProgress() {
        server.enqueue(response().setBodyDelay(400, TimeUnit.MILLISECONDS))
        val started = CompletableDeferred<Unit>()
        val first = scope.async { loader.load(request()) { started.complete(Unit) } }
        await(scope.async { started.await() })
        val progress = mutableListOf<SvgaDownloadProgress>()
        val secondStarted = CompletableDeferred<Unit>()
        val second = scope.async { loader.load(request()) { progress.add(it); secondStarted.complete(Unit) } }
        await(scope.async { secondStarted.await() })
        first.cancel()
        assertEquals(2, await(second).frames)
        assertTrue(progress.last().completed)
        assertTrue(first.isCancelled)
        assertEquals(1, server.requestCount)
    }

    @Test fun preDownloadLeavesParsingUntilTheFirstLoad() {
        server.enqueue(response())
        runTask { loader.preDownload(request()) }
        assertEquals(0, engine.decodeCount.get())
        assertEquals(2, runTask { loader.load(request().copy(cacheOnly = true)) }.frames)
        assertEquals(1, server.requestCount)
        assertEquals(1, engine.decodeCount.get())
    }

    @Test fun closingAdapterCancelsItsRequestAndKeepsSharedEngineUsable() {
        server.enqueue(response().setBodyDelay(400, TimeUnit.MILLISECONDS))
        val started = CompletableDeferred<Unit>()
        val pending = scope.async { loader.load(request()) { started.complete(Unit) } }
        await(scope.async { started.await() })
        loader.close()
        runTask { pending.join() }
        assertTrue(pending.isCancelled)
        server.enqueue(response())
        SvgaImageLoader(RuntimeEnvironment.getApplication(), engine).use { next ->
            assertEquals(2, runTask { next.load(request("/next.svga")) }.frames)
        }
    }

    @Test fun dynamicImagesSurviveGlideClearsAndRecycleWithTheirInstance() {
        val file = png(1024, 64)
        val bindings = svgaBindings { image("avatar", file, size = 64) }
        val first = runTask { bindings.prepare(loader.imageLoader, context, SvgaCachePolicy.ALL) }
        val second = runTask { bindings.prepare(loader.imageLoader, context, SvgaCachePolicy.ALL) }
        val firstBitmap = first.getDynamicImage("avatar")!!
        val secondBitmap = second.getDynamicImage("avatar")!!
        assertNotSame(firstBitmap, secondBitmap)
        assertTrue(maxOf(firstBitmap.width, firstBitmap.height) <= 64)
        assertEquals(Color.RED, firstBitmap.getPixel(0, 0))
        first.clearDynamicObjects()
        assertTrue(firstBitmap.isRecycled)
        assertFalse(secondBitmap.isRecycled)
        assertEquals(Color.RED, secondBitmap.getPixel(0, 0))
        second.clearDynamicObjects()
        assertTrue(secondBitmap.isRecycled)
    }

    @Test fun identicalDynamicImagesReuseGlideMemoryCache() {
        val sources = mutableListOf<DataSource>()
        loader.imageLoader.addDefaultRequestListener(object : RequestListener<Any> {
            override fun onLoadFailed(e: GlideException?, model: Any?, target: Target<Any>, isFirstResource: Boolean) = false
            override fun onResourceReady(resource: Any, model: Any, target: Target<Any>?, dataSource: DataSource,
                isFirstResource: Boolean): Boolean {
                if (resource is Bitmap) sources.add(dataSource)
                return false
            }
        })
        val file = png(128, 64)
        repeat(2) {
            val dynamic = runTask {
                svgaBindings { image("avatar", file, size = 64) }.prepare(loader.imageLoader, context, SvgaCachePolicy.ALL)
            }
            dynamic.clearDynamicObjects()
        }
        assertEquals(2, sources.size)
        assertEquals(DataSource.MEMORY_CACHE, sources.last())

        val uncached = runTask {
            svgaBindings { image("avatar", file, size = 64) }.prepare(loader.imageLoader, context, SvgaCachePolicy.NONE)
        }
        uncached.clearDynamicObjects()
        assertNotEquals(DataSource.MEMORY_CACHE, sources.last())
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test fun circlesAndOptionalFailuresKeepFallbackAndBorrowedPixels() {
        val borrowed = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        val bindings = svgaBindings {
            image("borrowed", borrowed)
            image("avatar", png(128, 64), size = 32, circleCrop = true)
            image("avatar", File(temporary.root, "missing.png"), required = false)
        }
        val dynamic = runTask { bindings.prepare(loader.imageLoader, context, SvgaCachePolicy.NONE) }
        val circle = dynamic.getDynamicImage("avatar")!!
        assertEquals(32, circle.width); assertEquals(32, circle.height)
        assertEquals(0, Color.alpha(circle.getPixel(0, 0)))
        assertEquals(Color.RED, circle.getPixel(16, 16))
        dynamic.clearDynamicObjects()
        assertTrue(circle.isRecycled)
        assertFalse(borrowed.isRecycled)
    }

    @Test fun replacingOwnedPixelsRecyclesOnlyTheOwnedBitmap() {
        val owned = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        val borrowed = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        val dynamic = SVGADynamicEntity()
        dynamic.setOwnedDynamicImage(owned, "avatar")
        dynamic.setDynamicImage(borrowed, "avatar")
        assertTrue(owned.isRecycled)
        dynamic.clearDynamicObjects()
        assertFalse(borrowed.isRecycled)
    }

    @Test fun stopObservesLifecycleChangesBetweenSlowFramesUntilExplicitResume() {
        val file = temporary.newFile("stop.svga").apply { writeBytes(data) }
        val activity = Robolectric.buildActivity(Activity::class.java).setup().visible()
        val owner = object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry(this)
        }
        try {
            owner.lifecycle.currentState = Lifecycle.State.STARTED
            val view = SVGAImageView(activity.get())
            view.setViewTreeLifecycleOwner(owner)
            activity.get().setContentView(view)
            view.layout(0, 0, 192, 192)
            val ready = CompletableDeferred<Unit>()
            var finished = 0
            val handle = view.loadSvga(file) {
                loader = this@SvgaGlideLoaderTest.loader
                hiddenBehavior = SvgaHiddenBehavior.STOP
                speed = .25f
                iterations = 1
                autoPlay = false
                onReady = { ready.complete(Unit) }
                onError = { ready.completeExceptionally(it) }
                onFinished = { finished++ }
            }
            await(scope.async { ready.await() })
            val main = shadowOf(Looper.getMainLooper())
            val observers = owner.lifecycle.observerCount
            // Otherwise Robolectric advances time automatically on each posted vsync.
            ShadowChoreographer.setPaused(true)
            handle.resume()
            assertEquals(observers + 1, owner.lifecycle.observerCount)
            main.idleFor(50, TimeUnit.MILLISECONDS)
            assertEquals(0, finished)
            owner.lifecycle.currentState = Lifecycle.State.CREATED
            assertEquals(observers, owner.lifecycle.observerCount)
            owner.lifecycle.currentState = Lifecycle.State.STARTED
            repeat(40) { main.idleFor(20, TimeUnit.MILLISECONDS) }
            assertEquals(0, finished)
            handle.resume()
            repeat(40) { main.idleFor(20, TimeUnit.MILLISECONDS) }
            assertEquals(1, finished)
            assertEquals(observers, owner.lifecycle.observerCount)
            handle.close()
        } finally {
            ShadowChoreographer.setPaused(false)
            activity.pause().stop().destroy()
        }
    }

    @Test fun viewLoadsStaticFrameReusesMatchingRequestAndReleasesOnDetach() {
        val file = temporary.newFile("gift.svga").apply { writeBytes(data) }
        val ready = CompletableDeferred<Unit>()
        val activity = Robolectric.buildActivity(Activity::class.java).setup().visible()
        try {
            val root = FrameLayout(activity.get())
            val view = SVGAImageView(activity.get())
            activity.get().setContentView(root)
            root.addView(view, FrameLayout.LayoutParams(192, 192))
            view.layout(0, 0, 192, 192)
            val first = view.loadSvga(file) {
                loader = this@SvgaGlideLoaderTest.loader
                staticImage = true
                onReady = { ready.complete(Unit) }
                onError = { ready.completeExceptionally(it) }
            }
            await(scope.async { ready.await() })
            assertEquals(0, (view.drawable as SVGADrawable).currentFrame)
            val second = view.loadSvga(file) { loader = this@SvgaGlideLoaderTest.loader; staticImage = true }
            assertSame(first, second)
            root.removeView(view)
            assertNull(view.drawable)
            first.resume()
            assertNull(view.drawable)
        } finally { activity.pause().stop().destroy() }
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(sdk = [28, 30])
    @Suppress("DEPRECATION")
    @Test fun staticLayoutScrollsOnTheFirstFrameWithoutRebuildingOtherLayers() {
        val file = temporary.newFile("scroll.svga")
        ZipOutputStream(file.outputStream()).use { zip ->
            fun sprite(key: String, width: Int = 80, x: Int = 0, matte: String = "") =
                """{"imageKey":"$key","matteKey":"$matte","frames":[{
                    "alpha":1,"layout":{"width":$width,"height":32},"transform":{"a":1,"d":1,"tx":$x}
                }]}"""
            val sprites = listOf(sprite("background"), sprite("mask.matte"), sprite("label", matte = "mask.matte"),
                sprite("cover", width = 16, x = 55))
            zip.putNextEntry(ZipEntry("movie.spec"))
            zip.write("""{"movie":{"viewBox":{"width":80,"height":32},"fps":20,"frames":1},
                "images":{},"sprites":[${sprites.joinToString()}]}""".toByteArray())
            zip.closeEntry()
        }
        val resource = runTask { loader.load(SvgaRequest(SvgaSource.LocalFile(file))) }
        fun bitmap(width: Int, color: Int) = Bitmap.createBitmap(width, 32, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
        val mask = bitmap(80, Color.TRANSPARENT).also {
            Canvas(it).drawRect(0f, 0f, 64f, 32f, Paint().apply { color = Color.WHITE })
        }
        val source = "Long text with several different letters"
        fun layout(text: String) = StaticLayout.Builder.obtain(text, 0, text.length,
            TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 22f; color = Color.WHITE }, 80)
            .setMaxLines(1).setEllipsize(TextUtils.TruncateAt.END).build()
        val dynamic = runTask {
            svgaBindings {
                image("background", bitmap(80, Color.BLUE))
                image("cover", bitmap(16, Color.RED))
                image("mask", mask)
                image("label", bitmap(80, Color.TRANSPARENT))
                text("label", layout(source), scrollPixelsPerSecond = 280f, scrollText = source)
            }.prepare(loader.imageLoader, context, SvgaCachePolicy.NONE, resource)
        }
        var staticDraws = 0
        dynamic.setDynamicDrawer({ _, _ -> staticDraws++; true }, "background")
        val drawable = SVGADrawable(resource.newVideoEntity(), dynamic).apply { scaleType = ImageView.ScaleType.FIT_XY }
        var tick: Runnable? = null
        val callback = object : Drawable.Callback {
            override fun invalidateDrawable(who: Drawable) = Unit
            override fun scheduleDrawable(who: Drawable, what: Runnable, `when`: Long) { tick = what }
            override fun unscheduleDrawable(who: Drawable, what: Runnable) { if (tick === what) tick = null }
        }
        drawable.callback = callback
        try {
            drawable.showStaticFrame()
            fun render() = bitmap(80, Color.TRANSPARENT).also { drawable.draw(Canvas(it)) }
            val first = render()
            assertNotNull("Long text schedules a tick", tick)
            shadowOf(Looper.getMainLooper()).idleFor(80, TimeUnit.MILLISECONDS)
            val pendingTick = checkNotNull(tick)
            tick = null
            pendingTick.run()
            assertNull("An offscreen view would stop here until drawn again", tick)
            val second = render()
            assertNotNull("Drawing moving text schedules another tick", tick)
            assertFalse("The text pixels change", first.sameAs(second))
            assertEquals("Only one recording of the background", 1, staticDraws)
            assertEquals(0, drawable.currentFrame)
            for (y in 0 until 32) {
                assertEquals(Color.RED, second.getPixel(60, y))
                assertEquals(Color.BLUE, second.getPixel(75, y))
            }
            if (Build.VERSION.SDK_INT >= 29) {
                val node = RenderNode("test").apply { setPosition(0, 0, 80, 32) }
                repeat(2) {
                    val canvas = node.beginRecording()
                    try {
                        drawable.draw(canvas)
                    } finally {
                        node.endRecording()
                    }
                }
                assertEquals("The hardware scene also records its background once", 2, staticDraws)
            }
            dynamic.setDynamicText(layout("Hi"), "label")
            render()
            assertNull("Fitting text cancels the tick", tick)
        } finally {
            drawable.clear()
            // Drawable holds its host weakly. Keep this test host alive through the last draw.
            java.lang.ref.Reference.reachabilityFence(callback)
        }
    }

    @Test fun viewControlsPreservePlayingFrameWhenBindingsChange() = assertViewControlsSurviveBindingUpdate(true)

    @Test fun viewRenderScaleOverridesRequestAndGlobalDefaultsAndInvalidatesRebind() {
        val defaults = SvgaDecodeOptions.defaults
        val file = temporary.newFile("scaled.svga").apply { writeBytes(data) }
        val activity = Robolectric.buildActivity(Activity::class.java).setup().visible()
        try {
            SvgaDecodeOptions.defaults = defaults.copy(renderScale = .5f)
            val root = FrameLayout(activity.get())
            val view = SVGAImageView(activity.get())
            activity.get().setContentView(root)
            root.addView(view, FrameLayout.LayoutParams(192, 192))
            view.layout(0, 0, 192, 192)
            val request = SvgaRequest(file).copy(width = 192, height = 192, renderScale = .25f)
            fun load(source: SvgaRequest, scale: Float?): SvgaViewHandle {
                val ready = CompletableDeferred<Unit>()
                val handle = view.loadSvga(source) {
                    loader = this@SvgaGlideLoaderTest.loader
                    staticImage = true
                    renderScale = scale
                    onReady = { ready.complete(Unit) }
                    onError = { ready.completeExceptionally(it) }
                }
                await(scope.async { ready.await() })
                return handle
            }
            val full = load(request, 1f)
            val same = view.loadSvga(request) {
                loader = this@SvgaGlideLoaderTest.loader; staticImage = true; renderScale = 1f
            }
            assertSame(full, same)
            runTask { loader.load(request.copy(renderScale = 1f, progressive = true)) }
            assertEquals(1, engine.decodeCount.get())

            val quarter = load(request, null)
            assertNotSame(full, quarter)
            runTask { loader.load(request.copy(progressive = true)) }
            assertEquals(2, engine.decodeCount.get())

            val half = load(request.copy(renderScale = null), null)
            assertNotSame(quarter, half)
            runTask { loader.load(request.copy(renderScale = .5f, progressive = true)) }
            assertEquals(3, engine.decodeCount.get())
            view.clearSvga()
        } finally {
            SvgaDecodeOptions.defaults = defaults
            activity.pause().stop().destroy()
        }
    }

    @Test fun viewControlsPreservePausedFrameWhenBindingsChange() = assertViewControlsSurviveBindingUpdate(false)

    private fun assertViewControlsSurviveBindingUpdate(shouldPlay: Boolean) {
        val file = temporary.newFile("gift.svga").apply { writeBytes(data) }
        val ready = CompletableDeferred<Unit>()
        val activity = Robolectric.buildActivity(Activity::class.java).setup().visible()
        try {
            val view = SVGAImageView(activity.get())
            activity.get().setContentView(view)
            view.layout(0, 0, 192, 192)
            val handle = view.loadSvga(file) {
                loader = this@SvgaGlideLoaderTest.loader
                useViewControls = true
                autoPlay = !shouldPlay
                bindings = svgaBindings { image("avatar", png(64, 32), size = 32) }
                onReady = { ready.complete(Unit) }
                onError = { ready.completeExceptionally(it) }
            }
            await(scope.async { ready.await() })
            val original = view.drawable as SVGADrawable
            val owned = original.dynamicItem.getDynamicImage("avatar")!!
            // Hold the frame fixed while idle() dispatches the asynchronous text replacement.
            // Auto-advancing vsync can otherwise run an infinite animation inside idle().
            ShadowChoreographer.setPaused(true)
            // Manual View controls can change playback independently of the handle's autoplay option.
            view.stepToFrame(1, shouldPlay)
            handle.updateBindings(svgaBindings { text("name", "updated") })
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (view.drawable === original && System.nanoTime() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(5)
            }
            val replacement = view.drawable as SVGADrawable
            assertNotSame(original, replacement)
            assertEquals(1, replacement.currentFrame)
            assertEquals(shouldPlay, view.isAnimating)
            assertTrue(owned.isRecycled)
            view.clearSvga()
        } finally {
            ShadowChoreographer.setPaused(false)
            activity.pause().stop().destroy()
        }
    }

    @Test fun replacingViewRequestCancelsPendingBindingsAndClearsOwnedPixels() {
        val file = temporary.newFile("gift.svga").apply { writeBytes(data) }
        val started = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val ready = CompletableDeferred<Unit>()
        val activity = Robolectric.buildActivity(Activity::class.java).setup().visible()
        try {
            val view = SVGAImageView(activity.get())
            activity.get().setContentView(view)
            view.layout(0, 0, 192, 192)
            view.loadSvga(file) {
                loader = this@SvgaGlideLoaderTest.loader; staticImage = true
                bindingsFactory = {
                    started.complete(Unit)
                    try { awaitCancellation() } finally { cancelled.complete(Unit) }
                }
                onError = { started.completeExceptionally(it) }
            }
            await(scope.async { started.await() })
            val image = png(64, 32)
            view.loadSvga(file) {
                loader = this@SvgaGlideLoaderTest.loader; staticImage = true
                bindings = svgaBindings { image("avatar", image, size = 32) }
                onReady = { ready.complete(Unit) }
                onError = { ready.completeExceptionally(it) }
            }
            await(scope.async { cancelled.await(); ready.await() })
            val bitmap = (view.drawable as SVGADrawable).dynamicItem.getDynamicImage("avatar")!!
            view.clearSvga()
            assertTrue(bitmap.isRecycled)
            assertNull(view.drawable)
        } finally { activity.pause().stop().destroy() }
    }
}

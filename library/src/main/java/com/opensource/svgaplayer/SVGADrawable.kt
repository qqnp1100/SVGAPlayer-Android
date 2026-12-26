package com.opensource.svgaplayer

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import android.os.SystemClock
import android.widget.ImageView
import com.opensource.svgaplayer.drawer.SVGACanvasDrawer
import kotlinx.coroutines.*

class SVGADrawable(val videoItem: SVGAVideoEntity, val dynamicItem: SVGADynamicEntity) :
    Drawable() {

    constructor(videoItem: SVGAVideoEntity) : this(videoItem, SVGADynamicEntity())

    @Volatile
    var cleared = true
        internal set(value) {
            if (field == value) {
                return
            }
            field = value
            if (value) {
                textScrollTicker.stop()
                drawer.pauseTextScrolling()
            }
            invalidateSelf()
        }

    var currentFrame = 0
        private set

    var scaleType: ImageView.ScaleType = ImageView.ScaleType.MATRIX

    private val drawer = SVGACanvasDrawer(videoItem, dynamicItem)
    @Volatile private var released = false
    private var staticFrame = false
    private var externalClock = false
    private var presentationTimeNanos = 0L
    private val frameScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var pendingFrame: Job? = null
    private var drawnFrame = -1

    /** The modern adapter owns scheduling; scrolling text uses the same presentation timeline. */
    fun advanceExternalClock(frame: Int, timeNanos: Long) {
        if (staticFrame) {
            staticFrame = false
            drawer.discardStaticFrame()
            drawer.pauseTextScrolling()
        }
        externalClock = true
        textScrollTicker.stop()
        val changed = currentFrame != frame
        updateCurrentFrame(frame, false)
        presentationTimeNanos = timeNanos
        videoItem.deferredImages?.let { it.request(frame); it.requestPrefetch() }
        if (changed || drawer.hasActiveScrollingText || (dynamicItem.hasScrollingText && !cleared && resumeText)) invalidateSelf()
        resumeText = false
    }

    /** Refresh a moving text layer without re-requesting the same video pixels. */
    fun advanceScrollingText(timeNanos: Long) {
        presentationTimeNanos = timeNanos
        if (drawer.hasActiveScrollingText) invalidateSelf()
    }

    /** Hold the first video frame and schedule eligible scrolling text independently. */
    fun showStaticFrame() {
        staticFrame = true
        externalClock = false
        updateCurrentFrame(0, false)
        cleared = false
        setTextScrollEnabled(true)
        invalidateSelf()
    }

    /** Prepare text/path caches on a worker before the first visible frame. */
    fun prepare(width: Int, height: Int) {
        if (!released) videoItem.deferredImages?.preparePlayback(currentFrame)
        synchronized(drawer) {
            if (released || !drawer.needsFramePreRecording()) return
            val picture = android.graphics.Picture()
            val canvas = picture.beginRecording(width, height)
            val frame = currentFrame
            val images = videoItem.deferredImages
            images?.beginDraw(frame)
            try { drawer.renderFrame(canvas, frame, scaleType, width, height, 0L) }
            finally { picture.endRecording(); images?.endDraw(frame) }
        }
    }
    /** Prepare only this frame's deferred pixels on the caller's worker thread. */
    fun prepareFrame(frame: Int) { if (!released) videoItem.deferredImages?.prepare(frame) }
    /** Configure only deferred presentations; eagerly decoded resources take no extra path. */
    fun configureFramePrefetch(startFrame: Int, endFrame: Int, reverse: Boolean = false) {
        if (!released) videoItem.deferredImages?.configurePrefetch(startFrame, endFrame, reverse)
    }
    /** Capture the request before dispatch so obsolete workers cannot undo a seek or replay. */
    suspend fun awaitFrame(frame: Int) {
        if (released) return
        val images = videoItem.deferredImages ?: return
        val ticket = images.request(frame)
        withContext(Dispatchers.Default) { images.prepare(frame, ticket, coroutineContext) }
        images.requestPrefetch()
    }
    fun isFrameReady(frame: Int): Boolean = !released && videoItem.deferredImages?.isReady(frame) != false
    internal fun prepareAllImages() { if (!released) videoItem.deferredImages?.prepareAll() }
    internal fun areAllImagesReady(): Boolean = videoItem.deferredImages?.allReady() != false
    private var textScrollAttached = true
    private var textScrollVisible = true
    private val textScrollTicker = TextScrollTicker(
        nowUptimeMillis = SystemClock::uptimeMillis,
        schedule = { runnable, deadline -> scheduleSelf(runnable, deadline) },
        unschedule = { runnable -> unscheduleSelf(runnable) },
        invalidate = { invalidateSelf() },
        // A clipped static view has no video frames to drive it. Wait until it draws again.
        waitForDraw = { staticFrame },
    )

    fun updateCurrentFrame(frame: Int, invalidate: Boolean = true) {
        if (currentFrame == frame) {
            return
        }
        currentFrame = frame
        if (invalidate) {
            invalidateSelf()
        }
    }

    override fun draw(canvas: Canvas) {
        // A hidden View must not wait for its initial worker preparation.
        if (released || cleared) {
            textScrollTicker.onDraw(false)
            return
        }
        synchronized(drawer) {
            if (released) return
            drawLocked(canvas)
        }
    }

    private fun drawLocked(canvas: Canvas) {
        if (cleared) {
            textScrollTicker.onDraw(false)
            return
        }
        val frame = currentFrame
        if (staticFrame && drawnFrame == 0 && isFrameReady(0)) {
            drawStaticTextFrame(canvas)
            return
        }
        if (!isFrameReady(frame) && callback is android.view.View) {
            // Covers a View drawing during initial preparation or direct Drawable frame updates.
            if (pendingFrame?.isActive != true) pendingFrame = frameScope.launch {
                try {
                    awaitFrame(frame)
                    ensureActive()
                    invalidateSelf()
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    cleared = true
                    android.util.Log.e("SVGADrawable", "Frame decode failed", e)
                }
            }
            if (drawnFrame < 0 || !isFrameReady(drawnFrame)) return
        } else prepareFrame(frame)
        val displayFrame = if (isFrameReady(frame)) frame else drawnFrame
        val images = videoItem.deferredImages
        images?.beginDraw(displayFrame)
        try {
            when {
                staticFrame -> drawStaticTextFrame(canvas)
                externalClock -> drawer.renderFrame(canvas, displayFrame, scaleType, canvas.width, canvas.height, presentationTimeNanos)
                else -> {
                    drawer.drawFrame(canvas, displayFrame, scaleType)
                    textScrollTicker.onDraw(drawer.hasActiveScrollingText)
                }
            }
            drawnFrame = displayFrame
            images?.afterDraw(displayFrame, canvas, callback as? android.view.View)
        } finally {
            images?.endDraw(displayFrame)
        }
    }

    private fun drawStaticTextFrame(canvas: Canvas) {
        drawer.drawStaticFrame(canvas, scaleType, System.nanoTime())
        textScrollTicker.onDraw(drawer.hasActiveScrollingText)
    }

    internal fun setTextScrollEnabled(enabled: Boolean) {
        drawer.pauseTextScrolling()
        if (enabled && !cleared) {
            textScrollTicker.setEnabled(true)
        } else {
            textScrollTicker.stop()
        }
    }

    private var resumeText = false

    /** Used by external clocks to stop scrolling work while paused or off screen. */
    fun setPlaybackActive(active: Boolean) {
        if (staticFrame) return
        if (externalClock) {
            if (!active) {
                resumeText = true
                drawer.pauseTextScrolling()
            }
        }
        else setTextScrollEnabled(active)
    }

    internal fun setTextScrollAttached(attached: Boolean) {
        textScrollAttached = attached
        if (!attached) {
            drawer.pauseTextScrolling()
        }
        updateTextScrollHostActive()
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun setVisible(visible: Boolean, restart: Boolean): Boolean {
        val changed = super.setVisible(visible, restart)
        textScrollVisible = visible
        if (!visible) {
            drawer.pauseTextScrolling()
        }
        updateTextScrollHostActive()
        return changed
    }

    private fun updateTextScrollHostActive() {
        textScrollTicker.setHostActive(textScrollAttached && textScrollVisible)
    }

    override fun setAlpha(alpha: Int) {

    }

    override fun getOpacity(): Int {
        return PixelFormat.TRANSPARENT
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {

    }

    @Deprecated("Deprecated since 3.0.0. Use SvgaViewHandle.resume or SvgaState.resume; custom renderers own a SvgaAudioSession.")
    fun resume() {
        videoItem.audioList.forEach { audio ->
            audio.playIDs?.map {
                if (SVGASoundManager.isInit()) {
                    SVGASoundManager.resume(it)
                } else {
                    videoItem.soundPool?.resume(it)
                }
            }
        }
    }

    @Deprecated("Deprecated since 3.0.0. Use SvgaViewHandle.pause or SvgaState.pause; custom renderers own a SvgaAudioSession.")
    fun pause() {
        videoItem.audioList.forEach { audio ->
            audio.playIDs?.map {
                if (SVGASoundManager.isInit()) {
                    SVGASoundManager.pause(it)
                } else {
                    videoItem.soundPool?.pause(it)
                }
            }
        }
    }

    @Deprecated("Deprecated since 3.0.0. Use SvgaViewHandle.cancel or clearSvga; custom renderers close their SvgaAudioSession.")
    fun stop() {
        videoItem.audioList.forEach { audio ->
            audio.playIDs?.map {
                if (SVGASoundManager.isInit()) {
                    SVGASoundManager.stop(it)
                } else {
                    videoItem.soundPool?.stop(it)
                }
            }
        }
    }

    fun clear() {
        synchronized(drawer) {
            if (released) return
            released = true
            cleared = true
            clearLocked()
        }
    }

    private fun clearLocked() {
        frameScope.cancel()
        textScrollTicker.stop()
        drawer.pauseTextScrolling()
        drawer.clearCaches()
        videoItem.audioList.forEach { audio ->
            audio.playIDs?.map {
                if (SVGASoundManager.isInit()) {
                    SVGASoundManager.stop(it)
                } else {
                    videoItem.soundPool?.stop(it)
                }
            }
            audio.playIDs = null
        }
        videoItem.clear()
        dynamicItem.clearDynamicObjects()
    }
}

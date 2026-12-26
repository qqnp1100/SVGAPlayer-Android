package com.opensource.svgaplayer

import android.view.Choreographer
import androidx.annotation.RestrictTo
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.findViewTreeLifecycleOwner

/** Single outstanding callback per presentation, including reentrant seek/replay from listeners. */
@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
class SvgaFrameScheduler(private val owner: Choreographer.FrameCallback) : Choreographer.FrameCallback {
    private var pending = false
    private var refreshRate = 60f
    private var stopWatching: (() -> Unit)? = null
    var callbackCount = 0L
        private set

    fun restart(view: SVGAImageView, onHidden: (() -> Unit)? = null) {
        cancel()
        // STOP must observe even a brief hide between scheduled frames or during decoding.
        if (onHidden != null) {
            val lifecycle = view.findViewTreeLifecycleOwner()?.lifecycle
            val observer = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_STOP) onHidden()
            }
            view.onPlaybackHidden = onHidden
            lifecycle?.addObserver(observer)
            stopWatching = {
                if (view.onPlaybackHidden === onHidden) view.onPlaybackHidden = null
                lifecycle?.removeObserver(observer)
            }
        }
        refreshRate = view.display?.refreshRate ?: 60f
        post(0L)
    }

    fun next(clock: SvgaPlayback, speed: Float, matchSourceFrameRate: Boolean, drawable: SVGADrawable?) {
        if (pending) return
        val delay = if (matchSourceFrameRate && drawable?.dynamicItem?.hasScrollingText != true)
            clock.nextFrameDelayMillis(System.nanoTime(), speed, refreshRate) else 0L
        post(delay)
    }

    private fun post(delayMillis: Long) {
        pending = true
        Choreographer.getInstance().postFrameCallbackDelayed(this, delayMillis)
    }

    override fun doFrame(frameTimeNanos: Long) {
        pending = false
        callbackCount++
        owner.doFrame(frameTimeNanos)
    }

    fun cancel() {
        if (pending) Choreographer.getInstance().removeFrameCallback(this)
        pending = false
        stopWatching?.invoke()
        stopWatching = null
    }
}

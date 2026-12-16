package com.opensource.svgaplayer.drawer

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Picture
import android.graphics.Rect
import android.graphics.RenderNode
import android.os.Build
import androidx.annotation.RequiresApi

/** Keeps fixed drawing commands in their original order around the scrolling text. */
internal class StaticFrameRecording(
    private val width: Int,
    private val height: Int,
    private val hardwareAccelerated: Boolean,
) {
    private val commands = ArrayList<(Canvas) -> Unit>()
    private val hardwareScene = if (hardwareAccelerated && Build.VERSION.SDK_INT >= 29) {
        HardwareScene(width, height)
    } else null
    private var picture: Picture? = null
    private var recordingCanvas: Canvas? = null

    var hasScrollingText = false
        private set

    val canvas: Canvas
        get() = recordingCanvas ?: Picture().let {
            picture = it
            it.beginRecording(width, height).also { canvas -> recordingCanvas = canvas }
        }

    fun addCommand(draw: (Canvas) -> Unit) {
        finishRecording()
        commands.add(draw)
    }

    fun addScrollingText(bounds: Rect, draw: (Canvas) -> Unit) {
        hasScrollingText = true
        addCommand(hardwareScene?.addTextLayer(bounds, draw) ?: draw)
    }

    fun finishRecording() {
        val picture = this.picture ?: return
        this.picture = null
        recordingCanvas = null
        picture.endRecording()
        commands.add(when {
            hardwareAccelerated && Build.VERSION.SDK_INT < 23 -> {
                // These releases can replay a Picture on a software Canvas only.
                val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                Canvas(bitmap).drawPicture(picture)
                bitmap.density = Bitmap.DENSITY_NONE
                val draw: (Canvas) -> Unit = { it.drawBitmap(bitmap, 0f, 0f, null) }
                draw
            }
            else -> { canvas: Canvas -> canvas.drawPicture(picture) }
        })
    }

    fun draw(canvas: Canvas) {
        val scene = hardwareScene
        if (scene == null) commands.forEach { it(canvas) } else scene.draw(canvas, commands)
    }

    @RequiresApi(29)
    private class HardwareScene(width: Int, height: Int) {
        private val scene = RenderNode("SVGA static frame").apply {
            setPosition(0, 0, width, height)
            setClipToBounds(false)
        }
        private val updateText = ArrayList<() -> Unit>()

        fun addTextLayer(bounds: Rect, draw: (Canvas) -> Unit): (Canvas) -> Unit {
            val node = RenderNode("SVGA scrolling text").apply {
                setPosition(bounds.left, bounds.top, bounds.right, bounds.bottom)
            }
            updateText.add {
                record(node) {
                    it.translate(-bounds.left.toFloat(), -bounds.top.toFloat())
                    draw(it)
                }
            }
            return { it.drawRenderNode(node) }
        }

        fun draw(canvas: Canvas, commands: List<(Canvas) -> Unit>) {
            updateText.forEach { it() }
            if (!scene.hasDisplayList()) record(scene) { target -> commands.forEach { it(target) } }
            canvas.drawRenderNode(scene)
        }

        private fun record(node: RenderNode, draw: (Canvas) -> Unit) {
            val target = node.beginRecording()
            try {
                draw(target)
            } finally {
                node.endRecording()
            }
        }
    }
}

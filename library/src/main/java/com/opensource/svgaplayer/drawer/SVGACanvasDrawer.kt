package com.opensource.svgaplayer.drawer

import android.graphics.*
import android.os.Build
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.widget.ImageView
import com.opensource.svgaplayer.SVGADynamicEntity
import com.opensource.svgaplayer.SVGADynamicImage
import com.opensource.svgaplayer.SVGASoundManager
import com.opensource.svgaplayer.SVGAVideoEntity
import com.opensource.svgaplayer.SvgaRenderOptions
import com.opensource.svgaplayer.entities.SVGAVideoShapeEntity
import com.opensource.svgaplayer.entities.SvgaFrameTransform
import com.opensource.svgaplayer.utils.log.LogUtils

/**
 * Created by cuiminghui on 2017/3/29.
 */

internal class SVGACanvasDrawer(videoItem: SVGAVideoEntity, val dynamicItem: SVGADynamicEntity) :
    SGVADrawer(videoItem) {

    private data class ScrollingTextShader(
        val bitmap: Bitmap,
        val viewportWidth: Int,
        val bitmapShader: BitmapShader,
        val composedShader: ComposeShader,
    )

    private data class StaticFrameKey(
        val width: Int,
        val height: Int,
        val scaleType: ImageView.ScaleType,
        val hardwareAccelerated: Boolean,
    )

    companion object {
        private const val DEFAULT_MAX_TEMP_BITMAP_SIZE = 32766
        private const val MAX_TEMP_BITMAP_BYTES = 64L * 1024L * 1024L
        private const val MAX_TEXT_BITMAP_CACHE_BYTES = 16L * 1024L * 1024L
    }

    private val sharedValues = ShareValues()
    private val drawTextCache: HashMap<String, Bitmap> = hashMapOf()
    private val scrollingTextShaders = HashMap<String, ScrollingTextShader>()
    private val scrollTimeline = TextScrollTimeline()
    private val frameChangeGate = FrameChangeGate()
    private val pathCache = PathCache()
    private val matteSprites: HashMap<String, SVGADrawerSprite> = hashMapOf()
    private val matrixValues = FloatArray(9)
    private val clickMatrixValues = FloatArray(9)
    private val frameTransformMatrix = Matrix()
    private var copiedFrameTransform: SvgaFrameTransform? = null

    private var mySoundId: Int? = null
    private var textCacheCanvasWidth: Int = 0
    private var textCacheCanvasHeight: Int = 0
    private var frameTimeNanos = 0L
    private var staticFrameKey: StaticFrameKey? = null
    private var staticFrame: StaticFrameRecording? = null

    @Volatile
    var hasActiveScrollingText = false
        private set

    private var viewportWidth = 0
    private var viewportHeight = 0

    // Bitmap layers can draw immediately after their pixels are ready. Keep preparation for
    // text caches and for bindings that can update state or invoke callbacks during drawing.
    fun needsFramePreRecording(): Boolean = videoItem.resource?.isBitmapOnly != true ||
        dynamicItem.isTextDirty || dynamicItem.dynamicText.isNotEmpty() ||
        dynamicItem.dynamicStaticLayoutText.isNotEmpty() || dynamicItem.dynamicBoringLayoutText.isNotEmpty() ||
        dynamicItem.dynamicDrawer.isNotEmpty() || dynamicItem.dynamicDrawerSized.isNotEmpty() ||
        dynamicItem.dynamicIClickArea.isNotEmpty() ||
        dynamicItem.dynamicInAnimatedImage.isNotEmpty() || dynamicItem.dynamicOutAnimatedImage.isNotEmpty()

    override fun drawFrame(canvas: Canvas, frameIndex: Int, scaleType: ImageView.ScaleType) {
        renderFrame(canvas, frameIndex, scaleType, canvas.width, canvas.height, System.nanoTime(), true)
    }

    fun drawStaticFrame(canvas: Canvas, scaleType: ImageView.ScaleType, timeNanos: Long) {
        val width = canvas.width
        val height = canvas.height
        if (width <= 0 || height <= 0 || dynamicItem.dynamicScrollTextSpeed.values.none { it.isFinite() && it > 0f }) {
            renderFrame(canvas, 0, scaleType, width, height, 0L)
            return
        }
        val key = StaticFrameKey(width, height, scaleType, canvas.isHardwareAccelerated)
        if (staticFrameKey != key || dynamicItem.isTextDirty) {
            discardStaticFrame()
            val recording = StaticFrameRecording(width, height, key.hardwareAccelerated)
            try {
                renderFrame(canvas, 0, scaleType, width, height, 0L, recording = recording)
                recording.finishRecording()
                staticFrame = recording
            } catch (error: OutOfMemoryError) {
                LogUtils.error("SVGACanvasDrawer", error)
            }
            staticFrameKey = key
        }
        val recording = staticFrame
        if (recording == null) {
            renderFrame(canvas, 0, scaleType, width, height, timeNanos)
            return
        }
        frameTimeNanos = timeNanos
        hasActiveScrollingText = recording.hasScrollingText
        recording.draw(canvas)
    }

    @Synchronized
    fun discardStaticFrame() {
        staticFrameKey = null
        staticFrame = null
    }

    // A worker can prepare the same drawer that a View draws. Protect the entire frame,
    // including sprite pooling and caches, rather than individual Path operations.
    // Presentation owners use this same monitor when releasing their video/bindings.
    @Synchronized
    fun renderFrame(canvas: Canvas, frameIndex: Int, scaleType: ImageView.ScaleType,
                    width: Int, height: Int, timeNanos: Long, legacyAudio: Boolean = false,
                    recording: StaticFrameRecording? = null) {
        viewportWidth = width
        viewportHeight = height
        hasActiveScrollingText = false
        if (viewportWidth <= 0 || viewportHeight <= 0) {
            return
        }
        val optimizeBitmapClips = SvgaRenderOptions.bitmapClipOptimizationEnabled &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && canvas.isHardwareAccelerated
        frameTimeNanos = timeNanos
        scaleInfo.performScaleType(width.toFloat(), height.toFloat(), videoItem.videoSize.width.toFloat(), videoItem.videoSize.height.toFloat(), scaleType)
        if (legacyAudio && frameChangeGate.shouldProcess(frameIndex)) {
            playAudio(frameIndex)
        }
        if (textCacheCanvasWidth != viewportWidth || textCacheCanvasHeight != viewportHeight || dynamicItem.isTextDirty) {
            clearTextBitmapCaches()
            dynamicItem.isTextDirty = false
            textCacheCanvasWidth = viewportWidth
            textCacheCanvasHeight = viewportHeight
        }
        this.pathCache.onSizeChanged(width, height)
        val sprites = requestFrameSprites(frameIndex)
        // Filter null sprites
        if (sprites.count() <= 0) return
        matteSprites.clear()
        var saveID = -1

        for (sprite in sprites) {
            val key = sprite.imageKey
            if (key != null && key.endsWith(".matte")) matteSprites[key] = sprite
        }
        try {
            sprites.forEachIndexed { index, sprite ->
                if (sprite.imageKey?.endsWith(".matte") == true) return@forEachIndexed
                if (recording != null) {
                    if (isMatteBegin(index, sprites) && matteSprites.containsKey(sprite.matteKey)) {
                        recording.addCommand { it.saveLayer(0f, 0f, width.toFloat(), height.toFloat(), null) }
                    }
                    drawSprite(sprite, recording.canvas, frameIndex, false, recording)
                    if (isMatteEnd(index, sprites)) {
                        matteSprites[sprite.matteKey]?.let { matte ->
                            val mattePaint = Paint(sharedValues.shareMattePaint())
                            recording.addCommand {
                                it.saveLayer(0f, 0f, width.toFloat(), height.toFloat(), mattePaint)
                            }
                            drawSprite(matte, recording.canvas, frameIndex, false, recording)
                            recording.addCommand { it.restore(); it.restore() }
                        }
                    }
                    return@forEachIndexed
                }
                if (matteSprites.isEmpty()) {
                    drawSprite(sprite, canvas, frameIndex, optimizeBitmapClips)
                    return@forEachIndexed
                }
                if (isMatteBegin(index, sprites)) {
                    saveID = canvas.saveLayer(0f, 0f, viewportWidth.toFloat(), viewportHeight.toFloat(), null)
                }
                drawSprite(sprite, canvas, frameIndex, optimizeBitmapClips)
                if (isMatteEnd(index, sprites)) {
                    matteSprites[sprite.matteKey]?.let { matte ->
                        val matteCanvas = sharedValues.shareMatteCanvas(viewportWidth, viewportHeight)
                        val bitmap = sharedValues.sharedMatteBitmap()
                        if (matteCanvas != null && bitmap != null) {
                            // The matte is rendered into a software bitmap even on a hardware canvas.
                            drawSprite(matte, matteCanvas, frameIndex, optimizeBitmapClips = false)
                            canvas.drawBitmap(bitmap, 0f, 0f, sharedValues.shareMattePaint())
                        }
                    }
                    if (saveID != -1) { canvas.restoreToCount(saveID); saveID = -1 }
                }
            }
        } finally {
            if (saveID != -1) canvas.restoreToCount(saveID)
            releaseFrameSprites(sprites)
        }
    }

    private fun isMatteBegin(index: Int, sprites: List<SVGADrawerSprite>): Boolean {
        val key = sprites[index].matteKey
        return !key.isNullOrEmpty() && sprites.getOrNull(index - 1)?.matteKey != key
    }

    private fun isMatteEnd(index: Int, sprites: List<SVGADrawerSprite>): Boolean {
        val key = sprites[index].matteKey
        return !key.isNullOrEmpty() && sprites.getOrNull(index + 1)?.matteKey != key
    }

    private fun playAudio(frameIndex: Int) {
        this.videoItem.audioList.forEach { audio ->
            if (audio.startFrame == frameIndex) {
                if (SVGASoundManager.isInit()) {
                    audio.soundID?.let { soundID ->
                        audio.playIDs?.add(
                            SVGASoundManager.play(soundID).apply { mySoundId = this })
                    }
                } else {
                    this.videoItem.soundPool?.let { soundPool ->
                        audio.soundID?.let { soundID ->
                            audio.playIDs?.add(
                                soundPool.play(soundID, 1.0f, 1.0f, 1, 0, 1.0f)
                                    .apply { mySoundId = this })
                        }
                    }
                }

            }
            if (audio.endFrame <= frameIndex) {
                mySoundId?.let {
                    if (SVGASoundManager.isInit()) {
                        SVGASoundManager.stop(it)
                    } else {
                        this.videoItem.soundPool?.stop(it)
                    }
                    audio.playIDs?.remove(mySoundId)
                }
                audio.playIDs = null
            }
        }
    }

    private fun shareFrameMatrix(transform: SvgaFrameTransform): Matrix {
        val matrix = this.sharedValues.sharedMatrix()
        matrix.postScale(scaleInfo.scaleFx, scaleInfo.scaleFy)
        matrix.postTranslate(scaleInfo.tranFx, scaleInfo.tranFy)
        if (copiedFrameTransform !== transform) {
            transform.copyTo(frameTransformMatrix, matrixValues)
            copiedFrameTransform = transform
        }
        matrix.preConcat(frameTransformMatrix)
        return matrix
    }

    private fun safeScrollTextBitmapWidth(
        canvas: Canvas,
        drawingBitmapHeight: Int,
        frameMatrix: Matrix,
        textWidth: Float
    ): Int {
        if (viewportWidth <= 0 || drawingBitmapHeight <= 0) {
            return 0
        }
        frameMatrix.getValues(matrixValues)
        val requestedWidth = textWidth.toDouble() +
            dynamicItem.srcollTextSpace.toDouble() *
            videoItem.videoSize.width.toDouble() *
            mappedXScale(matrixValues).toDouble() /
            viewportWidth.toDouble()
        if (!java.lang.Double.isFinite(requestedWidth) || requestedWidth <= 0.0) {
            return 0
        }
        val requestedInt = kotlin.math.ceil(requestedWidth)
            .coerceAtMost(Int.MAX_VALUE.toDouble())
            .toInt()
        return safeTempBitmapWidth(
            requestedInt,
            drawingBitmapHeight,
            Bitmap.Config.ARGB_8888,
            canvas,
            "scroll text"
        )
    }

    private fun createTempBitmap(
        requestedWidth: Int,
        requestedHeight: Int,
        config: Bitmap.Config,
        canvas: Canvas,
        usage: String
    ): Bitmap? {
        val safeWidth = safeTempBitmapWidth(requestedWidth, requestedHeight, config, canvas, usage)
        if (safeWidth <= 0) {
            return null
        }
        return try {
            Bitmap.createBitmap(safeWidth, requestedHeight, config)
        } catch (error: OutOfMemoryError) {
            LogUtils.error("SVGACanvasDrawer", error)
            null
        } catch (error: IllegalArgumentException) {
            LogUtils.error("SVGACanvasDrawer", error)
            null
        }
    }

    private fun clearTextBitmapCaches() {
        discardStaticFrame()
        this.scrollingTextShaders.clear()
        this.scrollTimeline.clear()
        this.drawTextCache.values.forEach { bitmap ->
            if (!bitmap.isRecycled) {
                bitmap.recycle()
            }
        }
        this.drawTextCache.clear()
    }

    @Synchronized
    fun clearCaches() {
        clearTextBitmapCaches()
        this.frameChangeGate.clear()
        this.pathCache.clear()
        this.sharedValues.clear()
    }

    @Synchronized
    fun pauseTextScrolling() {
        hasActiveScrollingText = false
        scrollTimeline.pause()
    }

    private fun cacheTextBitmap(cacheKey: String, bitmap: Bitmap, recycleEvicted: Boolean) {
        drawTextCache.put(cacheKey, bitmap)?.let {
            if (it !== bitmap && !it.isRecycled) {
                discardScrollingTextShader(it)
                if (recycleEvicted) it.recycle()
            }
        }
        trimTextBitmapCache(drawTextCache, bitmap, recycleEvicted)
    }

    private fun discardScrollingTextShader(bitmap: Bitmap) {
        scrollingTextShaders.entries.removeAll { it.value.bitmap === bitmap }
    }

    private fun trimTextBitmapCache(cache: HashMap<String, Bitmap>, protectedBitmap: Bitmap, recycleEvicted: Boolean) {
        var totalBytes = cache.values.sumOf { bitmapByteCount(it) }
        if (totalBytes <= MAX_TEXT_BITMAP_CACHE_BYTES) {
            return
        }
        val iterator = cache.entries.iterator()
        while (iterator.hasNext() && totalBytes > MAX_TEXT_BITMAP_CACHE_BYTES) {
            val entry = iterator.next()
            if (entry.value === protectedBitmap) {
                continue
            }
            totalBytes -= bitmapByteCount(entry.value)
            if (!entry.value.isRecycled) {
                discardScrollingTextShader(entry.value)
                if (recycleEvicted) entry.value.recycle()
            }
            iterator.remove()
        }
    }

    private fun bitmapByteCount(bitmap: Bitmap): Long {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT) {
            bitmap.allocationByteCount.toLong()
        } else {
            bitmap.byteCount.toLong()
        }
    }

    private fun mappedXScale(matrixValues: FloatArray): Float {
        val scaleX = matrixValues[Matrix.MSCALE_X].toDouble()
        val skewY = matrixValues[Matrix.MSKEW_Y].toDouble()
        val scale = Math.sqrt(scaleX * scaleX + skewY * skewY).toFloat()
        return if (java.lang.Float.isFinite(scale) && scale > 0f) scale else 1f
    }

    private fun safeTempBitmapWidth(
        requestedWidth: Int,
        requestedHeight: Int,
        config: Bitmap.Config,
        canvas: Canvas,
        usage: String
    ): Int {
        if (requestedWidth <= 0 || requestedHeight <= 0) {
            LogUtils.warn(msg = "Skip $usage bitmap, invalid size ${requestedWidth}x${requestedHeight}.")
            return 0
        }
        val maxCanvasWidth = canvas.maximumBitmapWidth
            .takeIf { it > 0 }
            ?: DEFAULT_MAX_TEMP_BITMAP_SIZE
        val maxCanvasHeight = canvas.maximumBitmapHeight
            .takeIf { it > 0 }
            ?: DEFAULT_MAX_TEMP_BITMAP_SIZE
        if (requestedHeight > maxCanvasHeight) {
            LogUtils.warn(msg = "Skip $usage bitmap, height $requestedHeight exceeds canvas limit $maxCanvasHeight.")
            return 0
        }
        val byteLimitedWidth = (
            MAX_TEMP_BITMAP_BYTES /
                (requestedHeight.toLong() * bytesPerPixel(config).toLong())
            )
            .coerceAtLeast(1L)
            .coerceAtMost(Int.MAX_VALUE.toLong())
            .toInt()
        val safeWidth = minOf(requestedWidth, maxCanvasWidth, byteLimitedWidth)
        if (safeWidth < requestedWidth) {
            LogUtils.warn(msg = "Clamp $usage bitmap width from $requestedWidth to $safeWidth.")
        }
        return safeWidth
    }

    private fun bytesPerPixel(config: Bitmap.Config): Int {
        return when (config) {
            Bitmap.Config.ALPHA_8 -> 1
            Bitmap.Config.RGB_565,
            Bitmap.Config.ARGB_4444 -> 2
            else -> 4
        }
    }

    private fun drawSprite(
        sprite: SVGADrawerSprite, canvas: Canvas, frameIndex: Int, optimizeBitmapClips: Boolean,
        recording: StaticFrameRecording? = null,
    ) {
        drawImage(sprite, canvas, frameIndex, optimizeBitmapClips, recording)
        val foregroundCanvas = recording?.canvas ?: canvas
        drawShape(sprite, foregroundCanvas)
        drawDynamic(sprite, foregroundCanvas, frameIndex)
    }

    private fun drawImage(
        sprite: SVGADrawerSprite, canvas: Canvas, frameIndex: Int, optimizeBitmapClips: Boolean,
        recording: StaticFrameRecording?,
    ) {
        val imageKey = sprite.imageKey ?: return
        val isHidden = dynamicItem.dynamicHidden[imageKey] == true
        if (isHidden) {
            return
        }
        val bitmapKey = if (imageKey.endsWith(".matte")) imageKey.substring(
            0,
            imageKey.length - 6
        ) else imageKey
        val dynamicAnimatedImage = dynamicItem.getDynamicAnimatedImage(bitmapKey)
        val drawingBitmap = dynamicItem.getDynamicImage(bitmapKey) ?: videoItem.bitmap(bitmapKey)
        if (dynamicAnimatedImage == null && drawingBitmap == null) {
            return
        }
        val imageWidth = dynamicAnimatedImage?.width ?: drawingBitmap?.width ?: return
        val imageHeight = dynamicAnimatedImage?.height ?: drawingBitmap?.height ?: return
        if (imageWidth <= 0 || imageHeight <= 0) {
            return
        }
        val layoutWidth = sprite.frameEntity.layout.width
        val layoutHeight = sprite.frameEntity.layout.height
        val frameMatrix = shareFrameMatrix(sprite.frameEntity.transform)
        val paint = this.sharedValues.sharedPaint()
        paint.isAntiAlias = videoItem.antiAlias
        paint.isFilterBitmap = videoItem.antiAlias
        paint.alpha = (sprite.frameEntity.alpha * 255).toInt()
        if (dynamicAnimatedImage != null) {
            drawAnimatedImage(
                dynamicAnimatedImage,
                canvas,
                sprite,
                frameMatrix,
                paint,
                frameIndex
            )
            dynamicItem.dynamicIClickArea.let {
                it.get(imageKey)?.let { listener ->
                    frameMatrix.getValues(clickMatrixValues)
                    listener.onResponseArea(
                        imageKey,
                        clickMatrixValues[2].toInt(),
                        clickMatrixValues[5].toInt(),
                        (layoutWidth * clickMatrixValues[0] + clickMatrixValues[2]).toInt(),
                        (layoutHeight * clickMatrixValues[4] + clickMatrixValues[5]).toInt()
                    )
                }
            }
            drawTextOnBitmap(canvas, layoutWidth.toInt(), layoutHeight.toInt(), sprite, frameMatrix, recording)
            return
        }
        val clip = sprite.frameEntity.maskPath?.let { mask ->
            val path = sharedValues.sharedPath()
            val optimized = optimizeBitmapClips &&
                sprite.frameEntity.bitmapClip?.addTransformed(path, frameMatrix, matrixValues) == true
            if (!optimized) {
                mask.buildPath(path)
                path.transform(frameMatrix)
            }
            path
        }
        frameMatrix.preScale(
            (layoutWidth / imageWidth).toFloat(),
            (layoutHeight / imageHeight).toFloat(),
        )
        if (drawingBitmap != null && !drawingBitmap.isRecycled) {
            if (clip == null) {
                canvas.drawBitmap(drawingBitmap, frameMatrix, paint)
            } else {
                val saveCount = canvas.save()
                try {
                    canvas.clipPath(clip)
                    canvas.drawBitmap(drawingBitmap, frameMatrix, paint)
                } finally {
                    canvas.restoreToCount(saveCount)
                }
            }
        }
        dynamicItem.dynamicIClickArea.let {
            it.get(imageKey)?.let { listener ->
                frameMatrix.getValues(clickMatrixValues)
                listener.onResponseArea(
                    imageKey,
                    clickMatrixValues[2].toInt(),
                    clickMatrixValues[5].toInt(),
                    (imageWidth * clickMatrixValues[0] + clickMatrixValues[2]).toInt(),
                    (imageHeight * clickMatrixValues[4] + clickMatrixValues[5]).toInt()
                )
            }
        }
        drawTextOnBitmap(canvas, imageWidth, imageHeight, sprite, frameMatrix, recording)
    }

    private fun drawAnimatedImage(
        dynamicAnimatedImage: SVGADynamicImage,
        canvas: Canvas,
        sprite: SVGADrawerSprite,
        frameMatrix: Matrix,
        paint: Paint,
        frameIndex: Int
    ) {
        val layoutWidth = sprite.frameEntity.layout.width.toFloat()
        val layoutHeight = sprite.frameEntity.layout.height.toFloat()
        if (layoutWidth <= 0f || layoutHeight <= 0f) {
            return
        }
        val scale = maxOf(
            layoutWidth / dynamicAnimatedImage.width.toFloat(),
            layoutHeight / dynamicAnimatedImage.height.toFloat()
        )
        val offsetX = (layoutWidth - dynamicAnimatedImage.width * scale) / 2f
        val offsetY = (layoutHeight - dynamicAnimatedImage.height * scale) / 2f
        val imageMatrix = this.sharedValues.sharedMatrix2()
        imageMatrix.postScale(scale, scale)
        imageMatrix.postTranslate(offsetX, offsetY)

        val saveCount = canvas.save()
        canvas.concat(frameMatrix)
        canvas.clipRect(0f, 0f, layoutWidth, layoutHeight)
        sprite.frameEntity.maskPath?.let { maskPath ->
            val path = this.sharedValues.sharedPath()
            maskPath.buildPath(path)
            canvas.clipPath(path)
        }
        dynamicAnimatedImage.draw(canvas, imageMatrix, paint, frameIndex, videoItem.FPS)
        canvas.restoreToCount(saveCount)
    }

    private fun drawTextOnBitmap(
        canvas: Canvas,
        drawingBitmapWidth: Int,
        drawingBitmapHeight: Int,
        sprite: SVGADrawerSprite,
        frameMatrix: Matrix,
        recording: StaticFrameRecording?,
    ) {
        val imageKey = sprite.imageKey ?: return
        val recycleEvicted = recording == null
        var textBitmap: Bitmap? = null
        val scrollSpeed = dynamicItem.dynamicScrollTextSpeed[imageKey] ?: -1f
        dynamicItem.dynamicText[imageKey]?.let { drawingText ->
            dynamicItem.dynamicTextPaint[imageKey]?.let { drawingTextPaint ->
                drawTextCache[imageKey]?.let {
                    textBitmap = it
                } ?: kotlin.run {
                    var bitmapWidth = drawingBitmapWidth
                    var textDrawStart = drawingBitmapWidth / 2f
                    val originalTextAlign = drawingTextPaint.textAlign
                    var restoreTextAlign = false
                    if (scrollSpeed.isFinite() && scrollSpeed > 0) {
                        val textWidth = drawingTextPaint.measureText(drawingText)
                        if (textWidth > drawingBitmapWidth) {
                            bitmapWidth = safeScrollTextBitmapWidth(
                                canvas,
                                drawingBitmapHeight,
                                frameMatrix,
                                textWidth
                            )
                            textDrawStart = 0f
                            drawingTextPaint.textAlign = Paint.Align.LEFT
                            restoreTextAlign = true
                        }
                    }
                    if (bitmapWidth > 0 && drawingBitmapHeight > 0) {
                        textBitmap = createTempBitmap(
                            bitmapWidth,
                            drawingBitmapHeight,
                            Bitmap.Config.ARGB_8888,
                            canvas,
                            "dynamic text"
                        )?.apply {
                            val drawRect = Rect(0, 0, width, height)
                            val textCanvas = Canvas(this)
                            drawingTextPaint.isAntiAlias = true
                            val fontMetrics = drawingTextPaint.getFontMetrics();
                            val top = fontMetrics.top
                            val bottom = fontMetrics.bottom
                            val baseLineY = drawRect.centerY() - top / 2 - bottom / 2
                            textCanvas.drawText(
                                drawingText,
                                textDrawStart,
                                baseLineY,
                                drawingTextPaint
                            );
                            cacheTextBitmap(imageKey, this, recycleEvicted)
                        }
                    }
                    if (restoreTextAlign) {
                        drawingTextPaint.textAlign = originalTextAlign
                    }
                }
            }
        }

        dynamicItem.dynamicBoringLayoutText[imageKey]?.let {
            drawTextCache[imageKey]?.let {
                textBitmap = it
            } ?: kotlin.run {
                it.paint.isAntiAlias = true
                var bitmapWidth = drawingBitmapWidth
                val originalTextAlign = it.paint.textAlign
                var restoreTextAlign = false
                if (scrollSpeed.isFinite() && scrollSpeed > 0) {
                    val textWidth = it.paint.measureText(it.text, 0, it.text.length)
                    if (textWidth > drawingBitmapWidth) {
                        bitmapWidth = safeScrollTextBitmapWidth(
                            canvas,
                            drawingBitmapHeight,
                            frameMatrix,
                            textWidth
                        )
                        it.paint.textAlign = Paint.Align.LEFT
                        restoreTextAlign = true
                    }
                }
                if (bitmapWidth > 0 && drawingBitmapHeight > 0) {
                    textBitmap = createTempBitmap(
                        bitmapWidth,
                        drawingBitmapHeight,
                        Bitmap.Config.ARGB_8888,
                        canvas,
                        "boring layout text"
                    )?.apply {
                        val textCanvas = Canvas(this)
                        textCanvas.translate(0f, ((drawingBitmapHeight - it.height) / 2).toFloat())
                        it.draw(textCanvas)
                        cacheTextBitmap(imageKey, this, recycleEvicted)
                    }
                }
                if (restoreTextAlign) {
                    it.paint.textAlign = originalTextAlign
                }
            }
        }

        dynamicItem.dynamicStaticLayoutText[imageKey]?.let { layout ->
            textBitmap = drawTextCache[imageKey] ?: createStaticLayoutBitmap(
                canvas, layout, imageKey, drawingBitmapWidth, drawingBitmapHeight, frameMatrix, scrollSpeed,
            )?.also { cacheTextBitmap(imageKey, it, recycleEvicted) }
        }
        val bitmap = textBitmap ?: return
        if (drawingBitmapWidth <= 0 || drawingBitmapHeight <= 0) return
        val scrolling = TextScrollTimeline.isActive(bitmap.width, drawingBitmapWidth, scrollSpeed)
        val alpha = (sprite.frameEntity.alpha * 255).toInt()
        val clip = sprite.frameEntity.maskPath?.let { mask ->
            val path = if (scrolling && recording != null) Path() else sharedValues.sharedPath()
            mask.buildPath(path)
            path
        }
        if (scrolling && recording != null) {
            val matrix = Matrix(frameMatrix)
            val area = RectF(0f, 0f, drawingBitmapWidth.toFloat(), drawingBitmapHeight.toFloat())
            matrix.mapRect(area)
            if (!area.intersect(0f, 0f, viewportWidth.toFloat(), viewportHeight.toFloat())) return
            val bounds = Rect()
            area.roundOut(bounds)
            recording.addScrollingText(bounds) { target ->
                drawTextBitmap(target, imageKey, bitmap, drawingBitmapWidth, drawingBitmapHeight,
                    matrix, clip, alpha, scrollSpeed, scrolling = true)
            }
        } else {
            hasActiveScrollingText = hasActiveScrollingText || scrolling
            drawTextBitmap(canvas, imageKey, bitmap, drawingBitmapWidth, drawingBitmapHeight,
                frameMatrix, clip, alpha, scrollSpeed, scrolling)
        }
    }

    private fun createStaticLayoutBitmap(
        canvas: Canvas,
        original: StaticLayout,
        imageKey: String,
        width: Int,
        height: Int,
        frameMatrix: Matrix,
        scrollSpeed: Float,
    ): Bitmap? {
        val paint = TextPaint(original.paint).apply { isAntiAlias = true }
        val source = dynamicItem.dynamicStaticLayoutScrollText[imageKey] ?: original.text
        val desiredWidth = if (scrollSpeed.isFinite() && scrollSpeed > 0f) Layout.getDesiredWidth(source, paint) else 0f
        val overflow = desiredWidth.isFinite() && desiredWidth > width
        val bitmapWidth = if (overflow) safeScrollTextBitmapWidth(canvas, height, frameMatrix, desiredWidth) else width
        val safeWidth = safeTempBitmapWidth(bitmapWidth, height, Bitmap.Config.ARGB_8888, canvas, "static layout text")
        if (safeWidth <= 0) return null
        val scrolling = overflow && safeWidth > width
        val text = if (scrolling) source else original.text
        val layoutWidth = if (scrolling) kotlin.math.ceil(desiredWidth).toInt().coerceAtMost(safeWidth) else safeWidth
        val layout = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val builder = StaticLayout.Builder.obtain(text, 0, text.length, paint, layoutWidth)
                .setAlignment(original.alignment)
            if (scrolling) {
                builder.setLineSpacing(original.spacingAdd, original.spacingMultiplier)
                    .setIncludePad(original.topPadding != 0 || original.bottomPadding != 0)
                    .setMaxLines(original.lineCount.coerceAtLeast(1))
            } else {
                val maxLines = runCatching {
                    StaticLayout::class.java.getDeclaredField("mMaximumVisibleLineCount").apply {
                        isAccessible = true
                    }.getInt(original)
                }.getOrDefault(Int.MAX_VALUE)
                builder.setMaxLines(maxLines).setEllipsize(TextUtils.TruncateAt.END)
            }
            builder.build()
        } else {
            @Suppress("DEPRECATION")
            StaticLayout(text, paint, layoutWidth, original.alignment, original.spacingMultiplier,
                original.spacingAdd, scrolling && (original.topPadding != 0 || original.bottomPadding != 0))
        }
        return createTempBitmap(safeWidth, height, Bitmap.Config.ARGB_8888, canvas, "static layout text")?.apply {
            val textCanvas = Canvas(this)
            textCanvas.translate(0f, (height - layout.height) / 2f)
            layout.draw(textCanvas)
        }
    }

    private fun drawTextBitmap(
        canvas: Canvas,
        imageKey: String,
        bitmap: Bitmap,
        width: Int,
        height: Int,
        frameMatrix: Matrix,
        clip: Path?,
        alpha: Int,
        scrollSpeed: Float,
        scrolling: Boolean,
    ) {
        val paint = sharedValues.sharedPaint()
        paint.isAntiAlias = videoItem.antiAlias
        paint.alpha = alpha
        paint.isFilterBitmap = videoItem.antiAlias
        val saveCount = canvas.save()
        try {
            canvas.concat(frameMatrix)
            canvas.clipRect(0f, 0f, width.toFloat(), height.toFloat())
            if (clip != null) canvas.clipPath(clip)
            if (scrolling) {
                drawScrollingTextBitmap(canvas, imageKey, bitmap, width, height, frameMatrix, paint, scrollSpeed)
            } else {
                canvas.drawBitmap(bitmap, 0f, 0f, paint)
            }
        } finally {
            canvas.restoreToCount(saveCount)
        }
    }

    private fun drawScrollingTextBitmap(
        canvas: Canvas,
        imageKey: String,
        textBitmap: Bitmap,
        drawingBitmapWidth: Int,
        drawingBitmapHeight: Int,
        frameMatrix: Matrix,
        paint: Paint,
        configuredSpeed: Float,
    ) {
        frameMatrix.getValues(matrixValues)
        val pixelsPerSecond = configuredSpeed *
            videoItem.videoSize.width.toFloat() *
            mappedXScale(matrixValues) /
            viewportWidth.toFloat()
        val offset = scrollTimeline.offsetFor(
            imageKey,
            textBitmap.width.toFloat(),
            pixelsPerSecond,
            frameTimeNanos,
        )
        val shader = scrollingTextShader(imageKey, textBitmap, drawingBitmapWidth)
        val shaderMatrix = sharedValues.sharedMatrix3()
        shaderMatrix.setTranslate(-offset, 0f)
        shader.bitmapShader.setLocalMatrix(shaderMatrix)
        paint.shader = shader.composedShader
        canvas.drawRect(
            0f,
            0f,
            drawingBitmapWidth.toFloat(),
            drawingBitmapHeight.toFloat(),
            paint,
        )
        paint.shader = null
    }

    private fun scrollingTextShader(
        imageKey: String,
        textBitmap: Bitmap,
        drawingBitmapWidth: Int,
    ): ScrollingTextShader {
        scrollingTextShaders[imageKey]?.let {
            if (it.bitmap === textBitmap && it.viewportWidth == drawingBitmapWidth) {
                return it
            }
        }
        val bitmapShader = BitmapShader(
            textBitmap,
            Shader.TileMode.REPEAT,
            Shader.TileMode.CLAMP,
        )
        val fadeRatio = (24f / drawingBitmapWidth.toFloat()).coerceIn(0.08f, 0.18f)
        val fadeShader = LinearGradient(
            0f,
            0f,
            drawingBitmapWidth.toFloat(),
            0f,
            intArrayOf(Color.TRANSPARENT, Color.BLACK, Color.BLACK, Color.TRANSPARENT),
            floatArrayOf(0f, fadeRatio, 1f - fadeRatio, 1f),
            Shader.TileMode.CLAMP,
        )
        return ScrollingTextShader(
            textBitmap,
            drawingBitmapWidth,
            bitmapShader,
            ComposeShader(bitmapShader, fadeShader, PorterDuff.Mode.DST_IN),
        ).also { scrollingTextShaders[imageKey] = it }
    }

    private fun drawShape(sprite: SVGADrawerSprite, canvas: Canvas) {
        val frameMatrix = shareFrameMatrix(sprite.frameEntity.transform)
        sprite.frameEntity.shapes.forEach { shape ->
            shape.buildPath()
            shape.shapePath?.let {
                val paint = this.sharedValues.sharedPaint()
                paint.reset()
                paint.isAntiAlias = videoItem.antiAlias
                paint.alpha = (sprite.frameEntity.alpha * 255).toInt()
                val path = this.sharedValues.sharedPath()
                path.reset()
                path.addPath(this.pathCache.buildPath(shape))
                val shapeMatrix = this.sharedValues.sharedMatrix2()
                shapeMatrix.reset()
                shape.transform?.let {
                    shapeMatrix.postConcat(it)
                }
                shapeMatrix.postConcat(frameMatrix)
                path.transform(shapeMatrix)
                shape.styles?.fill?.let {
                    if (it != 0x00000000) {
                        paint.style = Paint.Style.FILL
                        paint.color = it
                        val alpha =
                            Math.min(255, Math.max(0, (sprite.frameEntity.alpha * 255).toInt()))
                        if (alpha != 255) {
                            paint.alpha = alpha
                        }
                        if (sprite.frameEntity.maskPath !== null) canvas.save()
                        sprite.frameEntity.maskPath?.let { maskPath ->
                            val path2 = this.sharedValues.sharedPath2()
                            maskPath.buildPath(path2)
                            path2.transform(frameMatrix)
                            canvas.clipPath(path2)
                        }
                        canvas.drawPath(path, paint)
                        if (sprite.frameEntity.maskPath !== null) canvas.restore()
                    }
                }
                shape.styles?.strokeWidth?.let {
                    if (it > 0) {
                        paint.alpha = (sprite.frameEntity.alpha * 255).toInt()
                        paint.style = Paint.Style.STROKE
                        shape.styles?.stroke?.let {
                            paint.color = it
                            val alpha =
                                Math.min(255, Math.max(0, (sprite.frameEntity.alpha * 255).toInt()))
                            if (alpha != 255) {
                                paint.alpha = alpha
                            }
                        }
                        val scale = matrixScale(frameMatrix)
                        shape.styles?.strokeWidth?.let {
                            paint.strokeWidth = it * scale
                        }
                        shape.styles?.lineCap?.let {
                            when {
                                it.equals("butt", true) -> paint.strokeCap = Paint.Cap.BUTT
                                it.equals("round", true) -> paint.strokeCap = Paint.Cap.ROUND
                                it.equals("square", true) -> paint.strokeCap = Paint.Cap.SQUARE
                            }
                        }
                        shape.styles?.lineJoin?.let {
                            when {
                                it.equals("miter", true) -> paint.strokeJoin = Paint.Join.MITER
                                it.equals("round", true) -> paint.strokeJoin = Paint.Join.ROUND
                                it.equals("bevel", true) -> paint.strokeJoin = Paint.Join.BEVEL
                            }
                        }
                        shape.styles?.miterLimit?.let {
                            paint.strokeMiter = it.toFloat() * scale
                        }
                        shape.styles?.lineDash?.let {
                            if (it.size == 3 && (it[0] > 0 || it[1] > 0)) {
                                paint.pathEffect = DashPathEffect(
                                    floatArrayOf(
                                        (if (it[0] < 1.0f) 1.0f else it[0]) * scale,
                                        (if (it[1] < 0.1f) 0.1f else it[1]) * scale
                                    ), it[2] * scale
                                )
                            }
                        }
                        if (sprite.frameEntity.maskPath !== null) canvas.save()
                        sprite.frameEntity.maskPath?.let { maskPath ->
                            val path2 = this.sharedValues.sharedPath2()
                            maskPath.buildPath(path2)
                            path2.transform(frameMatrix)
                            canvas.clipPath(path2)
                        }
                        canvas.drawPath(path, paint)
                        if (sprite.frameEntity.maskPath !== null) canvas.restore()
                    }
                }
            }

        }
    }

    private val matrixScaleTempValues = FloatArray(16)

    private fun matrixScale(matrix: Matrix): Float {
        matrix.getValues(matrixScaleTempValues)
        if (matrixScaleTempValues[0] == 0f) {
            return 0f
        }
        var A = matrixScaleTempValues[0].toDouble()
        var B = matrixScaleTempValues[3].toDouble()
        var C = matrixScaleTempValues[1].toDouble()
        var D = matrixScaleTempValues[4].toDouble()
        if (A * D == B * C) return 0f
        var scaleX = Math.sqrt(A * A + B * B)
        A /= scaleX
        B /= scaleX
        var skew = A * C + B * D
        C -= A * skew
        D -= B * skew
        var scaleY = Math.sqrt(C * C + D * D)
        C /= scaleY
        D /= scaleY
        skew /= scaleY
        if (A * D < B * C) {
            scaleX = -scaleX
        }
        return if (scaleInfo.ratioX) Math.abs(scaleX.toFloat()) else Math.abs(scaleY.toFloat())
    }

    private fun drawDynamic(sprite: SVGADrawerSprite, canvas: Canvas, frameIndex: Int) {
        val imageKey = sprite.imageKey ?: return
        dynamicItem.dynamicDrawer[imageKey]?.let {
            val frameMatrix = shareFrameMatrix(sprite.frameEntity.transform)
            val saveCount = canvas.save()
            try {
                canvas.concat(frameMatrix)
                it.invoke(canvas, frameIndex)
            } catch (error: OutOfMemoryError) {
                LogUtils.error("SVGACanvasDrawer", error)
            } catch (error: Exception) {
                LogUtils.error("SVGACanvasDrawer", error)
            } finally {
                canvas.restoreToCount(saveCount)
            }
        }
        dynamicItem.dynamicDrawerSized[imageKey]?.let {
            val layoutWidth = sprite.frameEntity.layout.width
            val layoutHeight = sprite.frameEntity.layout.height
            if (!isSafeDynamicDrawerSize(layoutWidth, layoutHeight, canvas, imageKey)) {
                return@let
            }
            val frameMatrix = shareFrameMatrix(sprite.frameEntity.transform)
            val saveCount = canvas.save()
            try {
                canvas.concat(frameMatrix)
                it.invoke(
                    canvas,
                    frameIndex,
                    layoutWidth.toInt(),
                    layoutHeight.toInt()
                )
            } catch (error: OutOfMemoryError) {
                LogUtils.error("SVGACanvasDrawer", error)
            } catch (error: Exception) {
                LogUtils.error("SVGACanvasDrawer", error)
            } finally {
                canvas.restoreToCount(saveCount)
            }
        }
    }

    private fun isSafeDynamicDrawerSize(
        width: Double,
        height: Double,
        canvas: Canvas,
        imageKey: String
    ): Boolean {
        if (!java.lang.Double.isFinite(width) || !java.lang.Double.isFinite(height)) {
            LogUtils.warn(msg = "Skip dynamic drawer $imageKey, non-finite size ${width}x${height}.")
            return false
        }
        val intWidth = width.toInt()
        val intHeight = height.toInt()
        if (intWidth <= 0 || intHeight <= 0) {
            LogUtils.warn(msg = "Skip dynamic drawer $imageKey, invalid size ${intWidth}x${intHeight}.")
            return false
        }
        val maxCanvasWidth = canvas.maximumBitmapWidth
            .takeIf { it > 0 }
            ?: DEFAULT_MAX_TEMP_BITMAP_SIZE
        val maxCanvasHeight = canvas.maximumBitmapHeight
            .takeIf { it > 0 }
            ?: DEFAULT_MAX_TEMP_BITMAP_SIZE
        if (intWidth > maxCanvasWidth || intHeight > maxCanvasHeight) {
            LogUtils.warn(
                msg = "Skip dynamic drawer $imageKey, size ${intWidth}x${intHeight} exceeds canvas limit ${maxCanvasWidth}x${maxCanvasHeight}."
            )
            return false
        }
        if (intWidth.toLong() * intHeight.toLong() * bytesPerPixel(Bitmap.Config.ARGB_8888).toLong() > MAX_TEMP_BITMAP_BYTES) {
            LogUtils.warn(msg = "Skip dynamic drawer $imageKey, size ${intWidth}x${intHeight} exceeds memory budget.")
            return false
        }
        return true
    }

    class ShareValues {

        private val sharedPaint = Paint()
        private val sharedPath = Path()
        private val sharedPath2 = Path()
        private val sharedMatrix = Matrix()
        private val sharedMatrix2 = Matrix()
        private val sharedMatrix3 = Matrix()

        private val shareMattePaint = Paint()
        private var shareMatteCanvas: Canvas? = null
        private var sharedMatteBitmap: Bitmap? = null

        fun sharedPaint(): Paint {
            sharedPaint.reset()
            return sharedPaint
        }

        fun sharedPath(): Path {
            sharedPath.reset()
            return sharedPath
        }

        fun sharedPath2(): Path {
            sharedPath2.reset()
            return sharedPath2
        }

        fun sharedMatrix(): Matrix {
            sharedMatrix.reset()
            return sharedMatrix
        }

        fun sharedMatrix2(): Matrix {
            sharedMatrix2.reset()
            return sharedMatrix2
        }

        fun sharedMatrix3(): Matrix {
            sharedMatrix3.reset()
            return sharedMatrix3
        }

        fun shareMattePaint(): Paint {
            shareMattePaint.setXfermode(PorterDuffXfermode(PorterDuff.Mode.DST_IN))
            return shareMattePaint
        }

        fun sharedMatteBitmap(): Bitmap? {
            return sharedMatteBitmap
        }

        fun shareMatteCanvas(width: Int, height: Int): Canvas? {
            if (width <= 0 || height <= 0) {
                LogUtils.warn(msg = "Skip matte bitmap, invalid size ${width}x${height}.")
                return null
            }
            if (width > DEFAULT_MAX_TEMP_BITMAP_SIZE || height > DEFAULT_MAX_TEMP_BITMAP_SIZE) {
                LogUtils.warn(msg = "Skip matte bitmap, size ${width}x${height} exceeds limit.")
                return null
            }
            if (width.toLong() * height.toLong() > MAX_TEMP_BITMAP_BYTES) {
                LogUtils.warn(msg = "Skip matte bitmap, size ${width}x${height} exceeds memory budget.")
                return null
            }
            val bitmap = sharedMatteBitmap
            if (
                bitmap == null ||
                bitmap.isRecycled ||
                bitmap.width != width ||
                bitmap.height != height
            ) {
                try {
                    sharedMatteBitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ALPHA_8)
                    shareMatteCanvas = Canvas(sharedMatteBitmap!!)
                } catch (error: OutOfMemoryError) {
                    LogUtils.error("SVGACanvasDrawer", error)
                    sharedMatteBitmap = null
                    shareMatteCanvas = null
                    return null
                } catch (error: IllegalArgumentException) {
                    LogUtils.error("SVGACanvasDrawer", error)
                    sharedMatteBitmap = null
                    shareMatteCanvas = null
                    return null
                }
            }
            shareMatteCanvas?.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
            return shareMatteCanvas
        }

        fun clear() {
            sharedMatteBitmap?.let {
                if (!it.isRecycled) {
                    it.recycle()
                }
            }
            sharedMatteBitmap = null
            shareMatteCanvas = null
        }
    }

    class PathCache {

        private var canvasWidth: Int = 0
        private var canvasHeight: Int = 0
        private val cache = HashMap<SVGAVideoShapeEntity, Path>()

        fun onSizeChanged(viewportWidth: Int, viewportHeight: Int) {
            if (this.canvasWidth != viewportWidth || this.canvasHeight != viewportHeight) {
                this.cache.clear()
            }
            this.canvasWidth = viewportWidth
            this.canvasHeight = viewportHeight
        }

        fun buildPath(shape: SVGAVideoShapeEntity): Path {
            if (!this.cache.containsKey(shape) && shape.shapePath != null) {
                val path = Path()
                path.set(shape.shapePath!!)
                this.cache[shape] = path
            }
            return this.cache[shape]!!
        }

        fun clear() {
            this.cache.clear()
        }

    }

}

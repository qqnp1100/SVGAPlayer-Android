package com.opensource.svgaplayer

import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Path
import android.widget.ImageView
import com.opensource.svgaplayer.bitmap.SvgaImageDecoder
import com.opensource.svgaplayer.bitmap.SvgaImageSize
import com.opensource.svgaplayer.drawer.SVGACanvasDrawer
import com.opensource.svgaplayer.proto.MovieEntity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject
import org.json.JSONException
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.io.IOException
import java.util.zip.InflaterInputStream
import java.util.zip.ZipInputStream

/** Shared animation data and immutable pixels. Mutable pooled pixels belong to presentations. */
class SvgaResource private constructor(
    private val data: SVGAVideoEntity,
    internal val isBitmapOnly: Boolean,
) {
    /** A request budget failure must not invalidate an otherwise intact ZIP cache. */
    class DecodeBudgetExceededException internal constructor() : IllegalArgumentException("Decoded image budget exceeded")
    /** Only content failures from an existing directory are eligible for a ZIP rebuild. */
    class DirectoryDecodeException internal constructor(cause: Exception) : IOException("Invalid SVGA directory", cause)
    val width get() = data.videoSize.width.toInt()
    val height get() = data.videoSize.height.toInt()
    val frames get() = data.frames
    val fps get() = data.FPS
    val hasImageDecodeError: Boolean get() = data.sharedImages?.hasDecodeError == true
    val layerKeys: List<String> get() = data.spriteList.mapNotNull { it.imageKey }.filterNot { it.endsWith(".matte") }.distinct()
    val sizeBytes: Long get() = audioTracks.sumOf { it.bytes.size.toLong() } + data.imageMap.values.sumOf { it.allocationByteCount.toLong() } +
        data.deferredImageSources.values.sumOf { it.bytes.size.toLong() } +
        (data.sharedImages?.sizeBytes ?: 0L) +
        data.frameStorageBytes + 1024
    /** Frame pacing belongs to this presentation, never to the cached resource. */
    @JvmOverloads
    fun newVideoEntity(matchSourceFrameRate: Boolean = true): SVGAVideoEntity =
        SVGAVideoEntity(data).also {
            it.resource = this
            it.matchSourceFrameRate = matchSourceFrameRate
        }
    fun layerSize(key: String): android.util.Size? {
        val sprite = data.spriteList.firstOrNull { it.imageKey?.removeSuffix(".matte") == key } ?: return null
        return android.util.Size(sprite.frames.maxOfOrNull { it.layout.width.toInt() } ?: 0,
            sprite.frames.maxOfOrNull { it.layout.height.toInt() } ?: 0)
    }
    /** Maximum image fill size across all uses, including frame transforms and presentation scale. */
    fun layerImageSize(key: String, scaleX: Float = 1f, scaleY: Float = 1f): android.util.Size? {
        require(scaleX.isFinite() && scaleX > 0 && scaleY.isFinite() && scaleY > 0)
        val usage = SvgaImageSize()
        val matrix = FloatArray(9)
        data.spriteList.filter { it.imageKey?.removeSuffix(".matte") == key.removeSuffix(".matte") }.forEach { sprite ->
            val matte = sprite.imageKey?.endsWith(".matte") == true
            sprite.frames.forEach { frame ->
                frame.transform.getValues(matrix)
                usage.include(frame.layout.width, frame.layout.height,
                    matrix[Matrix.MSCALE_X].toDouble() * scaleX, matrix[Matrix.MSKEW_Y].toDouble() * scaleY,
                    matrix[Matrix.MSKEW_X].toDouble() * scaleX, matrix[Matrix.MSCALE_Y].toDouble() * scaleY,
                    visible = matte || !(frame.alpha <= 0.0))
            }
        }
        val size = usage.displayedSize() ?: return null
        return android.util.Size(size.first, size.second)
    }
    fun newRenderer(bindings: SVGADynamicEntity = SVGADynamicEntity()) = SvgaRenderer(newVideoEntity(), bindings)

    companion object {
        const val MAX_INPUT_BYTES = 64L * 1024 * 1024
        const val MAX_EXPANDED_BYTES = 128L * 1024 * 1024

        /** Caller supplies a private staging directory, which may be removed after this returns. */
        suspend fun decode(input: InputStream, directory: File, width: Int = 0, height: Int = 0,
            maxDecodedBytes: Long = MAX_EXPANDED_BYTES,
            decodeOptions: SvgaDecodeOptions = SvgaDecodeOptions.defaults,
            onImageDecodeError: () -> Unit = {}): SvgaResource {
            val job = currentCoroutineContext()
            fun bounded(stream: InputStream, limit: Long) = object : FilterInputStream(stream) {
                var total = 0L
                private fun count(n: Int): Int { job.ensureActive(); if (n > 0) {
                    total += n; require(total <= limit) { "SVGA stream exceeds $limit bytes" }
                }; return n }
                override fun read(): Int { val n = super.read(); count(if (n < 0) 0 else 1); return n }
                override fun read(b: ByteArray, off: Int, len: Int) = count(`in`.read(b, off, len))
            }
            val stream = bounded(input, MAX_INPUT_BYTES).buffered()
            stream.mark(4)
            val zip = stream.read() == 0x50 && stream.read() == 0x4b
            stream.reset()
            if (zip) {
                directory.mkdirs()
                var total = 0L
                var entries = 0
                ZipInputStream(stream).use { archive ->
                    val buffer = ByteArray(8192)
                    while (true) {
                        job.ensureActive()
                        val entry = archive.nextEntry ?: break
                        require(++entries <= 4096) { "Too many ZIP entries" }
                        val file = File(directory, entry.name).canonicalFile
                        require(file.path.startsWith(directory.canonicalPath + File.separator)) { "Unsafe ZIP entry" }
                        if (entry.isDirectory) file.mkdirs() else {
                            file.parentFile?.mkdirs()
                            file.outputStream().use { out ->
                                while (true) {
                                    job.ensureActive()
                                    val n = archive.read(buffer); if (n < 0) break
                                    total += n; require(total <= MAX_EXPANDED_BYTES) { "ZIP too large" }
                                    out.write(buffer, 0, n)
                                }
                            }
                        }
                        archive.closeEntry()
                    }
                }
                return decodeDirectory(directory, width, height, maxDecodedBytes, decodeOptions, onImageDecodeError)
            }
            val video = bounded(InflaterInputStream(stream), MAX_EXPANDED_BYTES).use {
                SVGAVideoEntity(MovieEntity.ADAPTER.decode(it), directory)
            }
            return buildResource(video, directory, null, width, height, maxDecodedBytes, decodeOptions, onImageDecodeError)
        }

        /** Read an immutable expanded ZIP. No files are modified or retained by the returned resource. */
        suspend fun decodeFromDirectory(directory: File, width: Int = 0, height: Int = 0,
            maxDecodedBytes: Long = MAX_EXPANDED_BYTES,
            decodeOptions: SvgaDecodeOptions = SvgaDecodeOptions.defaults,
            onImageDecodeError: () -> Unit = {}): SvgaResource {
            try {
                var files = 0
                var bytes = 0L
                val prefix = directory.canonicalPath + File.separator
                directory.walkTopDown().forEach { file ->
                    currentCoroutineContext().ensureActive()
                    if (file != directory) require(file.canonicalPath.startsWith(prefix)) { "Unsafe directory entry" }
                    if (file.isFile) {
                        require(++files <= 4096) { "Too many ZIP files" }
                        bytes += file.length()
                        require(bytes <= MAX_EXPANDED_BYTES) { "ZIP too large" }
                    }
                }
                return decodeDirectory(directory, width, height, maxDecodedBytes, decodeOptions, onImageDecodeError)
            } catch (e: CancellationException) { throw e }
            catch (e: DecodeBudgetExceededException) { throw e }
            catch (e: IOException) { throw DirectoryDecodeException(e) }
            catch (e: JSONException) { throw DirectoryDecodeException(e) }
            catch (e: IllegalArgumentException) { throw DirectoryDecodeException(e) }
            catch (e: IllegalStateException) { throw DirectoryDecodeException(e) }
        }

        private suspend fun decodeDirectory(directory: File, width: Int, height: Int, maxDecodedBytes: Long,
            decodeOptions: SvgaDecodeOptions, onImageDecodeError: () -> Unit): SvgaResource {
            val binary = File(directory, "movie.binary")
            val spec = if (!binary.isFile) JSONObject(File(directory, "movie.spec").readText()) else null
            val video = if (binary.isFile) binary.inputStream().use { SVGAVideoEntity(MovieEntity.ADAPTER.decode(it), directory) }
                else SVGAVideoEntity(requireNotNull(spec), directory)
            return buildResource(video, directory, spec?.optJSONObject("images"), width, height, maxDecodedBytes,
                decodeOptions, onImageDecodeError)
        }

        private fun checkDecodedBudget(condition: Boolean) {
            if (!condition) throw DecodeBudgetExceededException()
        }

        private suspend fun buildResource(video: SVGAVideoEntity, directory: File, json: JSONObject?,
            width: Int, height: Int, maxDecodedBytes: Long, decodeOptions: SvgaDecodeOptions,
            onImageDecodeError: () -> Unit): SvgaResource {
            val job = currentCoroutineContext()
            require(video.frames in 1..100000 && video.FPS in 1..240 &&
                video.videoSize.width > 0 && video.videoSize.height > 0) { "Invalid SVGA metadata" }
            val images = video.movieItem?.images.orEmpty()
            val audioKeys = video.movieItem?.audios.orEmpty().mapNotNull { it.audioKey }.toSet()
            val keys = if (json != null) json.keys().asSequence().toList() else images.keys.toList()
            val usage = video.imageUsage()
            job.ensureActive()
            val viewportScale = if (width > 0 && height > 0)
                maxOf(width / video.videoSize.width, height / video.videoSize.height) else Double.NaN
            var pixels = 0L
            val sharedSources = HashMap<String, SvgaDeferredImage>()
            for (key in keys) {
                job.ensureActive()
                if (key in audioKeys) continue
                val imageUsage = usage[key.removeSuffix(".matte")]
                if ((decodeOptions.skipInvisibleImages || decodeOptions.inBitmap) && imageUsage?.hasVisibleFrame != true) continue
                val bytes = images[key]?.toByteArray()
                // Older exports can contain ID3 audio in images without an audios entry.
                if (bytes != null && bytes.size >= 10 && bytes[0] == 0x49.toByte() &&
                    bytes[1] == 0x44.toByte() && bytes[2] == 0x33.toByte() &&
                    bytes[3].toInt() in 2..4 && (6..9).all { bytes[it] >= 0 }) continue
                fun imageFile(name: String): File {
                    val file = listOf(name, "$name.png", "$key.png").map { File(directory, it).canonicalFile }
                        .firstOrNull { it.path.startsWith(directory.canonicalPath + File.separator) && it.isFile }
                    return requireNotNull(file) { "Missing image $key" }
                }
                var file = if (json != null) imageFile(json.getString(key)) else null
                val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                if (file != null) BitmapFactory.decodeFile(file.path, opts)
                else BitmapFactory.decodeByteArray(bytes!!, 0, bytes.size, opts)
                if (opts.outWidth <= 0 && bytes != null && bytes.size < 4096) {
                    file = imageFile(bytes.toString(Charsets.UTF_8)); BitmapFactory.decodeFile(file.path, opts)
                }
                require(opts.outWidth > 0 && opts.outHeight > 0) { "Invalid image $key" }
                val target = SvgaImageSize.target(imageUsage, opts.outWidth, opts.outHeight, viewportScale, decodeOptions.renderScale)
                if (decodeOptions.inBitmap && imageUsage?.visibleUseCount == 1) {
                    video.deferredImageSources[key.removeSuffix(".matte")] = SvgaDeferredImage(
                        file?.readBytes() ?: requireNotNull(bytes), checkNotNull(imageUsage.singleUseFrame),
                        opts.outWidth, opts.outHeight, target.first, target.second, decodeOptions)
                    continue
                }
                if (decodeOptions.progressive) {
                    val reserved = SvgaImageDecoder.sharedByteBudget(opts.outWidth, opts.outHeight, target.first, target.second)
                    checkDecodedBudget(reserved <= maxDecodedBytes - pixels)
                    sharedSources[key.removeSuffix(".matte")] = SvgaDeferredImage(
                        file?.readBytes() ?: requireNotNull(bytes), -1,
                        opts.outWidth, opts.outHeight, target.first, target.second, decodeOptions)
                    pixels += reserved
                    continue
                }
                // RGB_565 is a preference: alpha images can still require four bytes per pixel.
                checkDecodedBudget(target.first.toLong() <= (maxDecodedBytes - pixels) / 4 / target.second)
                val bitmap = requireNotNull(SvgaImageDecoder.decode(file, bytes, opts.outWidth, opts.outHeight,
                    target.first, target.second, decodeOptions)) { "Cannot decode $key" }
                if (bitmap.allocationByteCount.toLong() > maxDecodedBytes - pixels) {
                    bitmap.recycle()
                    throw DecodeBudgetExceededException()
                }
                pixels += bitmap.allocationByteCount
                video.imageMap[key.removeSuffix(".matte")] = bitmap.apply { prepareToDraw() }
            }
            if (sharedSources.isNotEmpty() || (decodeOptions.progressive && video.deferredImageSources.isNotEmpty())) {
                val frameKeys = HashMap<Int, MutableSet<String>>()
                video.spriteList.forEach { sprite ->
                    job.ensureActive()
                    val imageKey = sprite.imageKey ?: return@forEach
                    val key = imageKey.removeSuffix(".matte")
                    if (key !in sharedSources) return@forEach
                    sprite.frames.forEachIndexed { frame, data ->
                        if (imageKey.endsWith(".matte") || !(data.alpha <= 0.0)) {
                            frameKeys.getOrPut(frame) { LinkedHashSet() }.add(key)
                        }
                    }
                }
                video.sharedImages = SvgaSharedImages(sharedSources, frameKeys.mapValues { it.value.toList() }, onImageDecodeError)
            }
            video.deferredImageBudget = maxDecodedBytes - pixels
            video.deferredImageSources.values.groupBy { it.frame }.values.forEach { imagesInFrame ->
                checkDecodedBudget(imagesInFrame.sumOf { it.width.toLong() * it.height * 4 } <= video.deferredImageBudget)
            }
            val scratch = Path()
            var isBitmapOnly = true
            video.spriteList.forEach { sprite ->
                if (sprite.imageKey?.endsWith(".matte") == true || !sprite.matteKey.isNullOrEmpty()) {
                    isBitmapOnly = false
                }
                sprite.frames.forEach { frame ->
                    job.ensureActive()
                    frame.shapes.forEach {
                        isBitmapOnly = false
                        it.buildPath()
                    }
                    frame.maskPath?.let {
                        isBitmapOnly = false
                        it.buildPath(scratch)
                    }
                }
            }
            // Lazy images retain their bytes independently of temporary staging files.
            val resource = SvgaResource(video, isBitmapOnly)
            resource.audioTracks = video.movieItem?.audios.orEmpty().mapNotNull { audio ->
                images[audio.audioKey]?.let { SvgaAudioTrack(it.toByteArray(), audio.startFrame ?: 0,
                    audio.endFrame ?: video.frames, audio.startTime ?: 0) }
            }
            video.movieItem = null
            return resource
        }
    }
    internal var audioTracks: List<SvgaAudioTrack> = emptyList()
}

internal data class SvgaAudioTrack(val bytes: ByteArray, val startFrame: Int, val endFrame: Int, val startTimeMillis: Int)

/** Platform-neutral viewport contract; no View is created by this renderer. */
class SvgaRenderer internal constructor(private val video: SVGAVideoEntity, val bindings: SVGADynamicEntity) : AutoCloseable {
    private val drawer = SVGACanvasDrawer(video, bindings)
    @Volatile private var released = false
    private var drawnFrame = -1
    private var viewportWidth = 0
    private var viewportHeight = 0
    private val inverse = android.graphics.Matrix()
    private val hitTransform = android.graphics.Matrix()
    private val hitTransformValues = FloatArray(9)
    private val point = FloatArray(2)
    val hasActiveScrollingText get() = !released && drawer.hasActiveScrollingText
    fun prepare(width: Int, height: Int) {
        if (released) return
        video.deferredImages?.prepare(0)
        synchronized(drawer) {
            if (released || !drawer.needsFramePreRecording()) return
            val picture = android.graphics.Picture()
            val canvas = picture.beginRecording(width, height)
            try { drawer.renderFrame(canvas, 0, ImageView.ScaleType.FIT_XY, width, height, 0) }
            finally { picture.endRecording() }
        }
    }
    fun draw(canvas: Canvas, width: Int, height: Int, frame: Int, timeNanos: Long) {
        synchronized(drawer) {
            if (released || width <= 0 || height <= 0) return
            video.deferredImages?.prepare(frame)
            viewportWidth = width; viewportHeight = height; drawnFrame = frame
            val save = canvas.save()
            try {
                canvas.clipRect(0, 0, width, height)
                drawer.renderFrame(canvas, frame, ImageView.ScaleType.FIT_XY, width, height, timeNanos)
            } finally { canvas.restoreToCount(save) }
            video.deferredImages?.afterDraw(frame, canvas)
        }
    }
    /** Hit test the last displayed frame, inverse-transforming rotated/mirrored layers. */
    fun hitTest(x: Float, y: Float): String? {
        synchronized(drawer) {
            if (released || drawnFrame < 0) return null
            for (index in video.spriteList.indices.reversed()) {
                val sprite = video.spriteList[index]
                val key = sprite.imageKey ?: continue
                if (key.endsWith(".matte") || bindings.dynamicHidden[key] == true) continue
                val frame = sprite.frames.getOrNull(drawnFrame) ?: continue
                if (frame.alpha <= 0) continue
                frame.transform.copyTo(hitTransform, hitTransformValues)
                if (!hitTransform.invert(inverse)) continue
                point[0] = x * video.videoSize.width.toFloat() / viewportWidth
                point[1] = y * video.videoSize.height.toFloat() / viewportHeight
                inverse.mapPoints(point)
                if (point[0] >= 0 && point[1] >= 0 && point[0] < frame.layout.width && point[1] < frame.layout.height) return key
            }
            return null
        }
    }
    fun pause() = drawer.pauseTextScrolling()
    override fun close() {
        synchronized(drawer) {
            if (released) return
            released = true
            drawer.clearCaches(); video.clear(); bindings.clearDynamicObjects()
        }
    }
}

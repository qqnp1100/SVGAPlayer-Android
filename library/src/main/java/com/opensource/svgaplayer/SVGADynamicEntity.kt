package com.opensource.svgaplayer

import android.graphics.Bitmap
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.text.BoringLayout
import android.text.StaticLayout
import android.text.TextPaint
import android.widget.ImageView
import java.net.HttpURLConnection
import java.net.URL
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap

/**
 * Created by cuiminghui on 2017/3/30.
 */
class SVGADynamicEntity {
    private companion object {
        const val BUFFER_SIZE = 8 * 1024
        const val MAX_DYNAMIC_IMAGE_BYTES = 32 * 1024 * 1024
    }

    internal var dynamicHidden: HashMap<String, Boolean> = hashMapOf()

    internal var dynamicInImage: MutableMap<String, Bitmap> = ConcurrentHashMap()
    internal var dynamicOutImage: MutableMap<String, Bitmap> = ConcurrentHashMap()

    internal var dynamicInAnimatedImage: MutableMap<String, SVGADynamicImage> = ConcurrentHashMap()
    internal var dynamicOutAnimatedImage: MutableMap<String, SVGADynamicImage> = ConcurrentHashMap()

    internal var dynamicOutImageKeyUrl: MutableMap<String, String> = ConcurrentHashMap()
    private val ownedBitmapKeys: MutableSet<String> = ConcurrentHashMap.newKeySet()

    internal var dynamicText: HashMap<String, String> = hashMapOf()
    internal var dynamicScrollTextSpeed: HashMap<String, Float> = hashMapOf()
    // The text layer might first become visible on the frame we are about to draw.
    var hasScrollingText = false
        private set

    internal var dynamicTextPaint: HashMap<String, TextPaint> = hashMapOf()

    internal var dynamicStaticLayoutText: HashMap<String, StaticLayout> = hashMapOf()
    internal val dynamicStaticLayoutScrollText = HashMap<String, CharSequence>()

    internal var dynamicBoringLayoutText: HashMap<String, BoringLayout> = hashMapOf()

    internal var dynamicDrawer: HashMap<String, (canvas: Canvas, frameIndex: Int) -> Boolean> =
        hashMapOf()

    //点击事件回调map
    internal var mClickMap: MutableMap<String, IntArray> = ConcurrentHashMap()
    internal var dynamicIClickArea: MutableMap<String, IClickAreaListener> = ConcurrentHashMap()

    internal var dynamicDrawerSized: HashMap<String, (canvas: Canvas, frameIndex: Int, width: Int, height: Int) -> Boolean> =
        hashMapOf()


    internal var isTextDirty = false


    @Deprecated("Deprecated since 3.0.0. Set scrollSpacing in SvgaBindings.Builder.text or spacing in textScroll.")
    var srcollTextSpace = 10f
        set(value) {
            if (field != value) {
                field = value
                isTextDirty = true
            }
        }
    @Volatile
    private var isClean = false
    @Volatile
    private var isLoad = false
    private var imageGeneration = 0L

    @Deprecated("Deprecated since 3.0.0. Use SvgaBindings.Builder.hidden and SvgaViewHandle.updateBindings for updates.")
    fun setHidden(value: Boolean, forKey: String) {
        this.dynamicHidden.put(forKey, value)
    }

    @Deprecated("Deprecated since 3.0.0. Use SvgaBindings.Builder.image(key, bitmap).")
    @Synchronized fun setDynamicImage(bitmap: Bitmap, forKey: String) {
        this.isClean = false
        replaceBitmap(forKey, bitmap, dynamicOutImage, ownedByLibrary = false)
    }

    /** Transfers exclusive ownership; replacement and clearDynamicObjects recycle these pixels. */
    @Synchronized fun setOwnedDynamicImage(bitmap: Bitmap, forKey: String) {
        require(!bitmap.isRecycled) { "Cannot bind a recycled Bitmap" }
        this.isClean = false
        replaceBitmap(forKey, bitmap, dynamicOutImage, ownedByLibrary = true)
    }

    fun getDynamicImage(key: String): Bitmap? {
        return dynamicInImage[key] ?: dynamicOutImage[key]
    }

    internal fun getDynamicAnimatedImage(key: String): SVGADynamicImage? {
        return dynamicInAnimatedImage[key] ?: dynamicOutAnimatedImage[key]
    }

    @Deprecated("Deprecated since 3.0.0. Use SvgaBindings.Builder.image(key, source) with Coil image decoding.")
    @Synchronized fun setDynamicImage(data: ByteArray, forKey: String) {
        this.isClean = false
        SVGADynamicImage.decode(data)?.let {
            clearBitmapForKey(forKey)
            clearAnimatedImageForKey(forKey)
            this.dynamicOutAnimatedImage[forKey] = it
            return
        }
        BitmapFactory.decodeByteArray(data, 0, data.size)?.let {
            replaceBitmap(forKey, it, dynamicOutImage, ownedByLibrary = true)
        }
    }

    @Deprecated("Deprecated since 3.0.0. Legacy animated-image binding is retained for compatibility.")
    fun setDynamicGif(data: ByteArray, forKey: String) {
        setDynamicImage(data, forKey)
    }

    @Deprecated("Deprecated since 3.0.0. Legacy animated-image binding is retained for compatibility.")
    fun setDynamicWebp(data: ByteArray, forKey: String) {
        setDynamicImage(data, forKey)
    }

    @Deprecated("Deprecated since 3.0.0. Use SvgaBindings.Builder.image(key, source) with SvgaImageLoader.")
    @Synchronized fun setDynamicImage(url: String, forKey: String) {
        this.isClean = false
        dynamicOutImageKeyUrl[forKey] = url
    }

    private val imageLoadMutex = Mutex()

    @Deprecated("Deprecated since 3.0.0. loadSvga/SvgaView prepare SvgaBindings automatically; use SvgaBindings.prepare for custom rendering.")
    suspend fun requestDynamicImage(imageView: ImageView) = imageLoadMutex.withLock {
        try { requestDynamicImageLocked(imageView) }
        catch (e: Throwable) { isLoad = false; throw e }
    }

    private suspend fun requestDynamicImageLocked(imageView: ImageView) {
        if (isLoad) {
            return
        }
        isLoad = true
        val generation = synchronized(this) { imageGeneration }
        if (SVGAParser.customDynamicImageLoad != null) {
            val dynamicImageLoad = SVGAParser.customDynamicImageLoad ?: return
            val dynamicImageDataLoad =
                dynamicImageLoad as? SVGAParser.CustomDynamicImageLoadWithData
            for (entry in dynamicOutImageKeyUrl.entries.toList()) {
                if (isClean) {
                    return
                }
                var hasDecodedImageData = false
                dynamicImageDataLoad?.loadImageData(imageView, entry.value, entry.key)
                    ?.let { data ->
                        hasDecodedImageData = decodeDynamicImage(data, entry.key, generation)
                    }
                if (hasDecodedImageData) {
                    continue
                }
                dynamicImageLoad.loadImage(imageView, entry.value, entry.key)
                    ?.let {
                        synchronized(this) {
                            if (isClean || imageGeneration != generation) return
                            replaceBitmap(entry.key, it, dynamicOutImage, ownedByLibrary = false)
                        }
                    }
            }
            return
        }
        for (entry in dynamicOutImageKeyUrl.entries.toList()) {
            if (isClean) {
                return
            }
            (URL(entry.value).openConnection() as? HttpURLConnection)?.let {
                try {
                    it.connectTimeout = 20 * 1000
                    it.requestMethod = "GET"
                    it.readTimeout = 20 * 1000
                    it.connect()
                    it.inputStream.use { stream ->
                        val data = readDynamicImageBytes(stream)
                        decodeDynamicImage(data, entry.key, generation)
                    }
                } catch (e: Exception) {
                    e.printStackTrace()
                } finally {
                    try {
                        it.disconnect()
                    } catch (disconnectException: Throwable) {
                        // ignored here
                    }
                }
            }
        }
    }

    private fun decodeDynamicImage(data: ByteArray, key: String, generation: Long): Boolean {
        if (isClean) {
            return false
        }
        SVGADynamicImage.decode(data)?.let {
            synchronized(this) {
                if (isClean || imageGeneration != generation) {
                    it.clear()
                    return false
                }
                clearBitmapForKey(key)
                clearAnimatedImageForKey(key)
                dynamicInAnimatedImage[key] = it
                return true
            }
        }
        BitmapFactory.decodeByteArray(data, 0, data.size)?.let {
            synchronized(this) {
                if (isClean || imageGeneration != generation) {
                    it.recycle()
                    return false
                }
                replaceBitmap(key, it, dynamicInImage, ownedByLibrary = true)
                return true
            }
        }
        return false
    }

    private fun replaceBitmap(
        key: String,
        bitmap: Bitmap,
        target: MutableMap<String, Bitmap>,
        ownedByLibrary: Boolean
    ) {
        clearBitmapForKey(key)
        clearAnimatedImageForKey(key)
        target[key] = bitmap
        if (ownedByLibrary) {
            ownedBitmapKeys.add(key)
        } else {
            ownedBitmapKeys.remove(key)
        }
    }

    private fun clearBitmapForKey(key: String) {
        if (ownedBitmapKeys.remove(key)) {
            dynamicInImage[key]?.takeIf { !it.isRecycled }?.recycle()
            dynamicOutImage[key]?.takeIf { !it.isRecycled }?.recycle()
        }
        dynamicInImage.remove(key)
        dynamicOutImage.remove(key)
    }

    private fun clearAnimatedImageForKey(key: String) {
        dynamicInAnimatedImage.remove(key)?.clear()
        dynamicOutAnimatedImage.remove(key)?.clear()
    }

    private fun readDynamicImageBytes(inputStream: InputStream): ByteArray {
        val outputStream = com.opensource.svgaplayer.utils.MyByteArrayOutputStream(BUFFER_SIZE)
        outputStream.use {
            val buffer = ByteArray(BUFFER_SIZE)
            var totalBytes = 0
            while (true) {
                val count = inputStream.read(buffer)
                if (count == -1) {
                    break
                }
                totalBytes += count
                if (totalBytes > MAX_DYNAMIC_IMAGE_BYTES) {
                    throw IOException("Dynamic image exceeds $MAX_DYNAMIC_IMAGE_BYTES bytes.")
                }
                it.write(buffer, 0, count)
            }
            return it.toUnSafeByteArray()
        }
    }

    /**
     * @speed 我也不知道是什么单位，反正速度能统一，大家伙看着设吧
     */
    @Deprecated("Deprecated since 3.0.0. Set scrollPixelsPerSecond in SvgaBindings.Builder.text or use textScroll.")
    fun setDynamicTextScrollSpeed(forKey: String, speed: Float) {
        if (dynamicScrollTextSpeed.put(forKey, speed) != speed) {
            hasScrollingText = dynamicScrollTextSpeed.values.any { it.isFinite() && it > 0f }
            isTextDirty = true
        }
    }

    @Deprecated("Deprecated since 3.0.0. Use SvgaBindings.Builder.text(key, value, paint).")
    fun setDynamicText(text: String, textPaint: TextPaint, forKey: String) {
        this.isTextDirty = true
        this.dynamicText.put(forKey, text)
        this.dynamicTextPaint.put(forKey, textPaint)
    }

    @Deprecated("Deprecated since 3.0.0. Use SvgaBindings.Builder.text(key, layout).")
    fun setDynamicText(layoutText: StaticLayout, forKey: String) {
        this.isTextDirty = true
        this.dynamicStaticLayoutText.put(forKey, layoutText)
        this.dynamicStaticLayoutScrollText.remove(forKey)
    }

    /** Supplies the original text for scrolling when the layout already contains an ellipsis. */
    fun setDynamicText(layoutText: StaticLayout, forKey: String, scrollText: CharSequence) {
        setDynamicText(layoutText, forKey)
        dynamicStaticLayoutScrollText[forKey] = scrollText
    }

    @Deprecated("Deprecated since 3.0.0. Use SvgaBindings.Builder.text with text and paint, or a StaticLayout.")
    fun setDynamicText(layoutText: BoringLayout, forKey: String) {
        this.isTextDirty = true
        BoringLayout.isBoring(layoutText.text, layoutText.paint)?.let {
            this.dynamicBoringLayoutText.put(forKey, layoutText)
        }
    }

    @Deprecated("Deprecated since 3.0.0. Legacy custom drawing is retained for compatibility; SvgaBindings has no custom-drawer equivalent.")
    fun setDynamicDrawer(drawer: (canvas: Canvas, frameIndex: Int) -> Boolean, forKey: String) {
        this.dynamicDrawer.put(forKey, drawer)
    }

    @Deprecated("Deprecated since 3.0.0. Retained for legacy View click areas; Compose supports SvgaView.onLayerClick.")
    fun setClickArea(clickKey: List<String>) {
        clickKey.forEach { setClickArea(it) }
    }

    @Deprecated("Deprecated since 3.0.0. Retained for legacy View click areas; Compose supports SvgaView.onLayerClick.")
    fun setClickArea(clickKey: String) {
        dynamicIClickArea.put(clickKey, object : IClickAreaListener {
            override fun onResponseArea(key: String, x0: Int, y0: Int, x1: Int, y1: Int) {
                val previous = mClickMap[key]
                if (previous == null || previous[0] != x0 || previous[1] != y0 ||
                    previous[2] != x1 || previous[3] != y1) {
                    // Publish all coordinates together; touch handling may retain the old region.
                    mClickMap[key] = intArrayOf(x0, y0, x1, y1)
                }
            }
        })
    }

    @Deprecated("Deprecated since 3.0.0. Legacy custom drawing is retained for compatibility; SvgaBindings has no custom-drawer equivalent.")
    fun setDynamicDrawerSized(
        drawer: (canvas: Canvas, frameIndex: Int, width: Int, height: Int) -> Boolean,
        forKey: String,
    ) {
        this.dynamicDrawerSized.put(forKey, drawer)
    }

    @Synchronized fun clearDynamicObjects() {
        ++imageGeneration
        isLoad = false
        this.isClean = true
        this.isTextDirty = true
        this.dynamicHidden.clear()
        ownedBitmapKeys.toList().forEach {
            clearBitmapForKey(it)
        }
        ownedBitmapKeys.clear()
        this.dynamicInImage.clear()
        this.dynamicOutImage.clear()
        this.dynamicInAnimatedImage.values.forEach {
            it.clear()
        }
        this.dynamicOutAnimatedImage.values.forEach {
            it.clear()
        }
        this.dynamicInAnimatedImage.clear()
        this.dynamicOutAnimatedImage.clear()
        this.dynamicOutImageKeyUrl.clear()
        this.dynamicText.clear()
        this.dynamicScrollTextSpeed.clear()
        hasScrollingText = false
        this.dynamicTextPaint.clear()
        this.dynamicStaticLayoutText.clear()
        this.dynamicStaticLayoutScrollText.clear()
        this.dynamicBoringLayoutText.clear()
        this.dynamicDrawer.clear()
        this.dynamicIClickArea.clear()
        this.mClickMap.clear()
        this.dynamicDrawerSized.clear()
    }
}

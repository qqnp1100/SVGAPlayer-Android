package com.opensource.svgaplayer

/** Process-wide rendering settings shared by View, Compose and standalone renderers. */
object SvgaRenderOptions {
    /**
     * Use optimized oval and convex polygon bitmap masks on hardware canvases from API 28.
     * Each frame reads this once. Disabling it uses the original path even for cached resources.
     */
    @JvmStatic
    @Volatile
    var bitmapClipOptimizationEnabled: Boolean = true
}

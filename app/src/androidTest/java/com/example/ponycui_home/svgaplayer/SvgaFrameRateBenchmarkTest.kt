package com.example.ponycui_home.svgaplayer

import android.graphics.Canvas
import android.os.Build
import android.os.Debug
import android.os.Process
import android.os.SystemClock
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.opensource.svgaplayer.SVGADrawable
import com.opensource.svgaplayer.SVGAImageView
import com.opensource.svgaplayer.SvgaFrameScheduler
import com.opensource.svgaplayer.coil3.SvgaViewHandle
import com.opensource.svgaplayer.coil3.clearSvga
import com.opensource.svgaplayer.coil3.loadSvga
import com.opensource.svgaplayer.loader.SvgaSource
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Opt in with -e frameRateBenchmark <label>. No polling or extra vsync callbacks while measuring. */
class SvgaFrameRateBenchmarkTest {
    private class Probe(activity: ComponentActivity) : SVGAImageView(activity) {
        lateinit var handle: SvgaViewHandle
        var samples = 0
        var skipped = 0
        var maxGapNs = 0L
        private var previous = -1
        private var lastNs = 0L
        fun reset() {
            previous = -1
            samples = 0
            skipped = 0
            maxGapNs = 0L
        }
        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val item = drawable as? SVGADrawable ?: return
            val frame = item.currentFrame
            if (item.cleared || frame == previous) return
            val now = System.nanoTime()
            if (previous >= 0) {
                val frames = item.videoItem.frames
                skipped += (frame - previous + frames) % frames - 1
                maxGapNs = maxOf(maxGapNs, now - lastNs)
            }
            lastNs = now
            previous = frame
            samples++
        }
    }

    @Test fun playback() {
        val args = InstrumentationRegistry.getArguments()
        val label = args.getString("frameRateBenchmark")
        assumeTrue(label != null)
        val duration = args.getString("sampleMs", "10000").toLong()
        val rounds = args.getString("rounds", "3").toInt()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val output = File(context.cacheDir, "frame-rate.jsonl").apply { writeText("") }
        val scheduler = SvgaViewHandle::class.java.getDeclaredField("scheduler").apply { isAccessible = true }
        fun callbackCount(probe: Probe) = (scheduler.get(probe.handle) as SvgaFrameScheduler).callbackCount
        val cases = listOf(20 to 1, 30 to 10, 30 to 1, 20 to 10)
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            scenario.onActivity { it.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
            repeat(rounds) { round ->
                for ((fps, count) in if (round % 2 == 0) cases else cases.reversed()) {
                    val asset = if (fps == 20) "gradientBorder.svga" else "rose.svga"
                    val ready = CountDownLatch(count)
                    val probes = ArrayList<Probe>()
                    var failure: Throwable? = null
                    var hz = 0f
                    scenario.onActivity { activity ->
                        val root = FrameLayout(activity)
                        activity.setContentView(root)
                        repeat(count) { i ->
                            val view = Probe(activity)
                            probes.add(view)
                            root.addView(view, FrameLayout.LayoutParams(168, 168).apply {
                                leftMargin = i % 4 * 168
                                topMargin = i / 4 * 168
                            })
                            view.handle = view.loadSvga(SvgaSource.Asset(asset)) {
                                autoPlay = false
                                args.getString("matchSourceFrameRate")?.let { matchSourceFrameRate = it.toBooleanStrict() }
                                onReady = { ready.countDown() }
                                onError = { failure = it; ready.countDown() }
                            }
                        }
                    }
                    assertTrue(ready.await(30, TimeUnit.SECONDS))
                    assertNull(failure)
                    scenario.onActivity {
                        hz = probes.first().display.refreshRate
                        probes.forEach { view ->
                            assertEquals(fps, (view.drawable as SVGADrawable).videoItem.FPS)
                            view.handle.resume()
                        }
                    }
                    SystemClock.sleep(2500)
                    var cpu = 0L
                    var main = 0L
                    var time = 0L
                    var callbacks = 0L
                    scenario.onActivity {
                        probes.forEach { view ->
                            assertTrue(view.samples > 0)
                            view.reset()
                            callbacks += callbackCount(view)
                        }
                        cpu = Process.getElapsedCpuTime()
                        main = Debug.threadCpuTimeNanos()
                        time = SystemClock.elapsedRealtimeNanos()
                    }
                    SystemClock.sleep(duration)
                    scenario.onActivity {
                        time = SystemClock.elapsedRealtimeNanos() - time
                        main = Debug.threadCpuTimeNanos() - main
                        cpu = Process.getElapsedCpuTime() - cpu
                        callbacks = probes.sumOf { view -> callbackCount(view) } - callbacks
                        probes.forEach { view -> view.clearSvga() }
                    }
                    val row = JSONObject().put("label", label).put("model", Build.MODEL)
                        .put("hz", hz).put("round", round + 1).put("asset", asset)
                        .put("fps", fps).put("count", count).put("elapsedNs", time)
                        .put("cpuMs", cpu).put("mainNs", main).put("callbacks", callbacks)
                        .put("drawn", probes.sumOf { it.samples }).put("skipped", probes.sumOf { it.skipped })
                        .put("maxGapNs", probes.maxOf { it.maxGapNs })
                    output.appendText("$row\n")
                    assertTrue(row.toString(), probes.all { it.samples > 0 })
                }
            }
        }
    }
}

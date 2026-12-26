package com.example.ponycui_home.svgaplayer

import android.graphics.Canvas
import android.os.SystemClock
import android.view.View
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.test.core.app.ActivityScenario
import com.opensource.svgaplayer.SVGACallback
import com.opensource.svgaplayer.SVGADrawable
import com.opensource.svgaplayer.SVGAImageView
import com.opensource.svgaplayer.SvgaHiddenBehavior
import com.opensource.svgaplayer.coil3.*
import com.opensource.svgaplayer.loader.SvgaSource
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class SvgaFrameRateTest {
    private val asset = SvgaSource.Asset("alarm.svga") // 20 fps

    @Test fun stopSurvivesABriefParentHideBetweenSourceFrames() {
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            val hidden = CountDownLatch(1)
            val finished = CountDownLatch(1)
            lateinit var handle: SvgaViewHandle
            scenario.onActivity { activity ->
                val parent = FrameLayout(activity)
                val view = SVGAImageView(activity)
                parent.addView(view, FrameLayout.LayoutParams(160, 160))
                activity.setContentView(parent)
                handle = view.loadSvga(asset) {
                    hiddenBehavior = SvgaHiddenBehavior.STOP
                    speed = .25f
                    iterations = 1
                    endFrame = 1
                    onReady = {
                        // The first tick schedules the next source frame about 200 ms later.
                        view.postOnAnimation {
                            view.postOnAnimation {
                                parent.visibility = View.INVISIBLE
                                parent.postOnAnimation {
                                    parent.visibility = View.VISIBLE
                                    hidden.countDown()
                                }
                            }
                        }
                    }
                    onFinished = { finished.countDown() }
                }
            }
            assertTrue(hidden.await(15, TimeUnit.SECONDS))
            assertFalse("STOP must wait for resume", finished.await(1, TimeUnit.SECONDS))
            scenario.onActivity { handle.resume() }
            assertTrue(finished.await(5, TimeUnit.SECONDS))
            scenario.onActivity { handle.close() }
        }
    }

    @Test fun switchingCadenceChangesRebindIdentityAndPreservesLegacyCallbackOptOut() {
        assertTrue(SvgaViewOptions().matchSourceFrameRate)
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            val ready = CountDownLatch(2)
            val events = List(2) { ArrayList<Int>() }
            val views = ArrayList<SVGAImageView>()
            scenario.onActivity { activity ->
                val root = FrameLayout(activity)
                activity.setContentView(root)
                repeat(2) { index ->
                    val view = SVGAImageView(activity)
                    root.addView(view, FrameLayout.LayoutParams(160, 160).apply { leftMargin = index * 160 })
                    views.add(view)
                    view.callback = object : SVGACallback {
                        override fun onStep(frame: Int, percentage: Double) { events[index].add(frame) }
                        override fun onFinished() {}
                        override fun onPause() {}
                        override fun onRepeat() {}
                    }
                    val handle = view.loadSvga(asset) {
                        useViewControls = true
                        matchSourceFrameRate = index == 0
                        onReady = { ready.countDown() }
                    }
                    assertSame(handle, view.loadSvga(asset) {
                        useViewControls = true
                        matchSourceFrameRate = index == 0
                        onReady = { ready.countDown() }
                    })
                }
            }
            assertTrue(ready.await(15, TimeUnit.SECONDS))
            SystemClock.sleep(1200)
            scenario.onActivity {
                assertTrue(events[0].size >= 10)
                assertFalse(events[0].zipWithNext().any { pair -> pair.first == pair.second })
                assertTrue(events[1].zipWithNext().any { pair -> pair.first == pair.second })
                val first = views[0].loadSvga(asset) { useViewControls = true }
                assertNotSame(first, views[0].loadSvga(asset) { useViewControls = true; matchSourceFrameRate = false })
                views.forEach { view -> view.clearSvga() }
            }
        }
    }

    @Test fun textRedrawsBetweenVideoFramesAndResumesAfterPause() {
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            val ready = CountDownLatch(1)
            var draws = 0
            var changes = 0
            var last = -1
            lateinit var view: SVGAImageView
            lateinit var handle: SvgaViewHandle
            scenario.onActivity { activity ->
                view = object : SVGAImageView(activity) {
                    override fun onDraw(canvas: Canvas) {
                        super.onDraw(canvas)
                        val item = drawable as? SVGADrawable ?: return
                        if (item.cleared) return
                        draws++
                        if (item.currentFrame != last) { last = item.currentFrame; changes++ }
                    }
                }
                activity.setContentView(view, FrameLayout.LayoutParams(192, 192))
                handle = view.loadSvga(asset) {
                    bindings = svgaBindings {
                        text("Bitmap1", "Scrolling text wider than the bitmap layer", scrollPixelsPerSecond = 60f)
                    }
                    onReady = { ready.countDown() }
                }
            }
            assertTrue(ready.await(15, TimeUnit.SECONDS))
            repeat(2) { pass ->
                SystemClock.sleep(250)
                scenario.onActivity { draws = 0; changes = 0 }
                SystemClock.sleep(1000)
                scenario.onActivity {
                    android.util.Log.i("SvgaFrameRateTest", "pass=$pass draws=$draws changes=$changes")
                    assertTrue("pass=$pass changes=$changes", changes >= 12)
                    assertTrue("pass=$pass draws=$draws changes=$changes", draws > changes * 1.5)
                    handle.pause()
                }
                SystemClock.sleep(100)
                var frozen = 0
                scenario.onActivity { frozen = draws }
                SystemClock.sleep(150)
                scenario.onActivity {
                    assertEquals(frozen, draws)
                    if (pass == 0) handle.resume() else view.clearSvga()
                }
            }
        }
    }
}

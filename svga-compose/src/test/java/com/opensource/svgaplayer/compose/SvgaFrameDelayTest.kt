package com.opensource.svgaplayer.compose

import androidx.compose.runtime.MonotonicFrameClock
import com.opensource.svgaplayer.SvgaPlayback
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class SvgaFrameDelayTest {
    @Test fun callbackAndDispatchTimeConsumeTheWaitEvenWithAVirtualFrameClock() {
        var monotonicNanos = 8_000_000_000L
        val frames = object : MonotonicFrameClock {
            override suspend fun <R> withFrameNanos(onFrame: (Long) -> R): R {
                val result = onFrame(0L)
                monotonicNanos += 2_000_000L // The continuation resumes later.
                return result
            }
        }
        runBlocking(frames) {
            val playback = SvgaPlayback(96, 48)
            val wait = withFrameDelayMillis(nanoTime = { monotonicNanos }) { frameTime ->
                playback.tick(frameTime)
                monotonicNanos += 10_000_000L
                playback.nextFrameDelayMillis(frameTime, 1f, 60f)
            }
            assertEquals(13L, wait)
            assertEquals(0L, playback.positionNanos)
            assertEquals(0L, withFrameDelayMillis(nanoTime = { monotonicNanos }) {
                monotonicNanos += 30_000_000L
                25L
            })
        }
    }
}

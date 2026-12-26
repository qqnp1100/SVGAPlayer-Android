package com.opensource.svgaplayer

import org.junit.Assert.*
import org.junit.Test

class SvgaPlaybackTest {
    @Test fun pacingUsesTheNextBoundaryAndSubtractsCallbackWork() {
        val clock = SvgaPlayback(20, 20)
        assertEquals(0L, clock.nextFrameDelayMillis(0, 1f, 60f))
        clock.tick(0)
        assertEquals(41L, clock.nextFrameDelayMillis(0, 1f, 60f))
        assertEquals(36L, clock.nextFrameDelayMillis(5_000_000, 1f, 60f))
        assertEquals(0L, clock.nextFrameDelayMillis(51_000_000, 1f, 60f))
        clock.tick(65_000_000)
        assertEquals(41L, clock.nextFrameDelayMillis(65_000_000, 1f, 60f))
        clock.pause()
        assertEquals(0L, clock.nextFrameDelayMillis(65_000_000, 1f, 60f))
        clock.resumeAfterBuffering(120_000_000)
        assertEquals(0L, clock.nextFrameDelayMillis(120_000_000, 1f, 60f))
        clock.tick(133_333_334)
        assertEquals(25L, clock.nextFrameDelayMillis(133_333_334, 1f, 60f))
        assertEquals(0L, clock.nextFrameDelayMillis(133_333_334, 3f, 60f))
        assertEquals(200L, clock.nextFrameDelayMillis(133_333_334, .01f, 60f))
    }

    @Test fun offVsyncDecodeCompletionDoesNotSkipTheNextPresentableFrame() {
        val clock = SvgaPlayback(110, 55)
        clock.tick(0)
        clock.tick(1_000_000_000)
        assertEquals(55, clock.frame)
        clock.pause()
        clock.resumeAfterBuffering(1_012_000_000)
        // A 25 ms delay from decode completion misses the only vsync for frame 56.
        assertEquals(0L, clock.nextFrameDelayMillis(1_012_000_000, 1f, 60f))
        clock.tick(1_016_666_667)
        assertFalse(clock.presentationChanged)
        assertEquals(0L, clock.nextFrameDelayMillis(1_016_666_667, 1f, 60f))
        clock.tick(1_033_333_334)
        assertEquals(56, clock.frame)
        assertTrue(clock.presentationChanged)
    }

    @Test fun pacingNeverSkipsAnAvailableDisplayFrameOrAccumulatesRoundingError() {
        for (hz in listOf(60, 90, 120)) for (fps in listOf(20, 24, 29, 30)) {
            for (speed in listOf(1f, 2f)) {
                val clock = SvgaPlayback(50, fps, 2, 38, reverse = true)
                val reference = SvgaPlayback(50, fps, 2, 38, reverse = true)
                var earliest = 0L
                var count = 0
                for (vsync in 0..hz * 10) {
                    val time = (vsync * 1_000_000_000L + hz - 1) / hz
                    val done = reference.tick(time, 5, speed)
                    if (time >= earliest) {
                        assertEquals(done, clock.tick(time, 5, speed))
                        earliest = time + clock.nextFrameDelayMillis(time, speed, hz.toFloat()) * 1_000_000
                        count++
                    }
                    assertEquals("hz=$hz fps=$fps speed=$speed vsync=$vsync", reference.frame, clock.frame)
                    assertEquals(reference.completedIterations, clock.completedIterations)
                    if (done) break
                }
                assertTrue(clock.finished)
                if (speed == 1f && fps in listOf(20, 30)) assertTrue(count < 5 * 37 * 2)
            }
        }
    }

    @Test fun repeatedFrameSuppressionPreservesSeekResumeLoopAndCompletion() {
        val clock = SvgaPlayback(10, 30, 4, 4)
        clock.tick(0, 2)
        assertTrue(clock.presentationChanged)
        clock.tick(1_000_000, 2)
        assertFalse(clock.presentationChanged)
        clock.seekFrame(4)
        clock.tick(10_000_000, 2)
        assertTrue(clock.presentationChanged)
        clock.pause()
        clock.tick(100_000_000, 2)
        assertTrue(clock.presentationChanged)
        assertFalse(clock.tick(133_333_333, 2))
        assertTrue(clock.presentationChanged)
        assertEquals(1, clock.completedIterations)
        assertTrue(clock.tick(166_666_666, 2))
        assertTrue(clock.presentationChanged)
        assertEquals(0L, clock.nextFrameDelayMillis(166_666_666, 1f, 60f))
        assertFalse(clock.tick(200_000_000, 2))
        assertFalse(clock.presentationChanged)
    }

    @Test fun bufferingResumesAtDecodeCompletionWithoutLosingTheNextVsync() {
        val clock = SvgaPlayback(90, 30)
        clock.tick(0, 1)
        clock.tick(33_333_334, 1)
        clock.pause()
        clock.resumeAfterBuffering(38_333_334)
        clock.tick(50_000_000, 1)
        assertEquals(45_000_000L, clock.positionNanos)
        // A duplicate completion must not reset an already running clock.
        clock.resumeAfterBuffering(60_000_000)
        clock.tick(66_666_667, 1)
        assertEquals(61_666_667L, clock.positionNanos)
    }

    @Test fun queuedVsyncCannotCountBufferedTimeAfterResuming() {
        val clock = SvgaPlayback(90, 30)
        clock.tick(0, 1); clock.tick(33_333_334, 1)
        clock.pause(); clock.resumeAfterBuffering(55_000_000)
        clock.tick(50_000_000, 1)
        assertEquals(33_333_334L, clock.positionNanos)
        clock.tick(66_666_667, 1)
        assertEquals(45_000_001L, clock.positionNanos)
        clock.pause(); clock.seekFrame(0); clock.tick(0, 1)
        assertEquals(0L, clock.positionNanos)
    }

    @Test fun seekFrameIsExactAtFractionalFrameDurations() {
        for (fps in listOf(12, 24, 29, 30, 60)) {
            for (reverse in listOf(false, true)) {
                val clock = SvgaPlayback(100, fps, 3, 97, reverse)
                for (frame in 3..97) {
                    clock.seekFrame(frame)
                    assertEquals("fps=$fps reverse=$reverse", frame, clock.frame)
                    clock.tick(123L)
                    assertEquals(frame, clock.frame)
                }
            }
        }
    }

    @Test fun sixtyFpsHasExactSecondAndFinishesOnce() {
        val clock = SvgaPlayback(60, 60)
        clock.tick(0, 1)
        assertFalse(clock.tick(999_999_999, 1))
        assertEquals(59, clock.frame)
        assertTrue(clock.tick(1_000_000_000, 1))
        assertFalse(clock.tick(2_000_000_000, 1))
        assertEquals(1, clock.completedIterations)
    }
    @Test fun pauseExcludesWallTimeAndSeekDoesNotReload() {
        val clock = SvgaPlayback(60, 60)
        clock.tick(0); clock.tick(500_000_000)
        clock.pause(); clock.tick(20_000_000_000)
        assertEquals(30, clock.frame)
        clock.seek(.25f)
        assertEquals(15, clock.frame)
        clock.tick(30_000_000_000); clock.tick(30_100_000_000)
        assertEquals(21, clock.frame)
    }
    @Test fun droppedFramesSkipToCorrectLoop() {
        val clock = SvgaPlayback(30, 30)
        clock.tick(0); clock.tick(3_500_000_000)
        assertEquals(3, clock.completedIterations)
        assertEquals(15, clock.frame)
    }
    @Test fun reverseRangeAndSpeedUseRequestedFrames() {
        val clock = SvgaPlayback(100, 20, 10, 29, true)
        clock.tick(0, 1, 2f)
        assertEquals(29, clock.frame)
        clock.tick(250_000_000, 1, 2f)
        assertEquals(19, clock.frame)
        assertTrue(clock.tick(500_000_000, 1, 2f))
        assertEquals(10, clock.frame)
    }
}

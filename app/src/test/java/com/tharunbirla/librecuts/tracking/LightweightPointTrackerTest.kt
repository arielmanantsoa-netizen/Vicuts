package com.tharunbirla.librecuts.tracking

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LightweightPointTrackerTest {
    @Test
    fun followsSmallTexturedTranslationAndEmitsNormalizedKeyframes() {
        val tracker = LightweightPointTracker(
            PointTrackerConfig(patchRadiusPx = 3, searchRadiusPx = 8, smoothing = 1f, minimumConfidence = 0.1f)
        )
        val first = frame(timeMs = 1_000L, centerX = 24, centerY = 20)
        val second = frame(timeMs = 1_200L, centerX = 29, centerY = 20)

        tracker.start(first, 24f / (first.width - 1), 20f / (first.height - 1))
        val tracked = tracker.track(second)

        assertNotNull(tracked)
        assertTrue(tracked!!.x > 24f / (first.width - 1))
        assertTrue(tracker.toPositionKeyframes(1_000L).last().timeMs == 200L)
    }

    @Test
    fun resumeAtPreservesHistoryAndRdpDropsCollinearSamples() {
        val tracker = LightweightPointTracker(
            PointTrackerConfig(patchRadiusPx = 3, searchRadiusPx = 8, smoothing = 1f)
        )
        val first = frame(1_000L, 20, 20)
        val middle = frame(1_120L, 28, 20)
        val last = frame(1_240L, 36, 20)

        tracker.start(first, 20f / (first.width - 1), 20f / (first.height - 1))
        tracker.resumeAt(middle, 28f / (middle.width - 1), 20f / (middle.height - 1))
        tracker.resumeAt(last, 36f / (last.width - 1), 20f / (last.height - 1))

        assertEquals(3, tracker.samples().size)
        val keyframes = tracker.toPositionKeyframes(clipStartMs = 1_000L, spatialEpsilon = 0.001f)
        assertEquals(2, keyframes.size)
        assertEquals(240L, keyframes.last().timeMs)
    }

    @Test
    fun rdpPreservesSpeedChangesAlongStraightPath() {
        val tracker = LightweightPointTracker(
            PointTrackerConfig(patchRadiusPx = 3, searchRadiusPx = 8, smoothing = 1f)
        )
        val first = frame(1_000L, 20, 20)
        val fastMiddle = frame(1_120L, 35, 20)
        val last = frame(1_240L, 36, 20)

        tracker.start(first, 20f / (first.width - 1), 20f / (first.height - 1))
        tracker.resumeAt(fastMiddle, 35f / (fastMiddle.width - 1), 20f / (fastMiddle.height - 1))
        tracker.resumeAt(last, 36f / (last.width - 1), 20f / (last.height - 1))

        val keyframes = tracker.toPositionKeyframes(clipStartMs = 1_000L, spatialEpsilon = 0.008f)
        assertEquals(3, keyframes.size)
        assertEquals(120L, keyframes[1].timeMs)
    }

    private fun frame(timeMs: Long, centerX: Int, centerY: Int): GrayFrame {
        val width = 64
        val height = 48
        val pixels = ByteArray(width * height) { 20.toByte() }
        for (dy in -3..3) {
            for (dx in -3..3) {
                val value = if ((dx + dy) % 2 == 0) 220 else 80
                pixels[(centerY + dy) * width + centerX + dx] = value.toByte()
            }
        }
        return GrayFrame(timeMs, width, height, pixels)
    }
}

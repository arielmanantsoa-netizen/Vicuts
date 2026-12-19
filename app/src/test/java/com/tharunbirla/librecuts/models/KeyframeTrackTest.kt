package com.tharunbirla.librecuts.models

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class KeyframeTrackTest {
    @Test
    fun evaluatesLinearAndEasedPositionInNormalizedSpace() {
        val points = listOf(
            EditOperation.KeyframePoint(0L, 0.2f, 0.3f, "ease-in"),
            EditOperation.KeyframePoint(1_000L, 0.8f, 0.9f)
        )

        val quarter = KeyframeTrack.evaluatePosition(points, 250L, 0.5f, 0.5f)
        assertEquals(0.2375f, quarter.first, 0.0001f)
        assertEquals(0.3375f, quarter.second, 0.0001f)
        assertEquals(0.8f, KeyframeTrack.evaluatePosition(points, 1_500L, 0f, 0f).first, 0.0001f)
    }

    @Test
    fun canonicalizeUsesLastDuplicateAndDropsInvalidTimes() {
        val points = listOf(
            EditOperation.KeyframePoint(100L, 0.1f, 0.2f),
            EditOperation.KeyframePoint(100L, 0.7f, 0.8f),
            EditOperation.KeyframePoint(-1L, 0.9f, 0.9f)
        )

        val canonical = KeyframeTrack.canonicalize(points)
        assertEquals(1, canonical.size)
        assertEquals(0.7f, canonical.single().valueX, 0.0001f)
        assertEquals(0.8f, canonical.single().valueY, 0.0001f)
    }

    @Test
    fun upsertKeepsTimestampOfNearestExistingPoint() {
        val result = KeyframeTrack.upsert(
            listOf(EditOperation.KeyframePoint(1_000L, 0.25f, 0.5f)),
            EditOperation.KeyframePoint(1_050L, 0.75f, 0.5f)
        )

        assertEquals(1, result.size)
        assertEquals(1_000L, result.single().timeMs)
        assertEquals(0.75f, result.single().valueX, 0.0001f)
    }

    @Test
    fun ffmpegExpressionContainsSegmentAndEasingFormula() {
        val expression = KeyframeTrack.ffmpegExpression(
            points = listOf(
                EditOperation.KeyframePoint(0L, 0.2f, 0f, "ease-in-out"),
                EditOperation.KeyframePoint(1_000L, 0.8f, 0f)
            ),
            useValueY = false,
            defaultValue = 0.5f,
            startTimeMs = 2_000L
        )

        assertTrue(expression.contains("t-2.0"))
        assertTrue(expression.contains("if(lt("))
        assertTrue(expression.contains("0.5"))
        assertTrue(expression.contains("0.8"))
    }

    @Test
    fun ffmpegPositionExpressionClampsCoordinatesLikePreview() {
        val expression = KeyframeTrack.ffmpegExpression(
            points = listOf(
                EditOperation.KeyframePoint(0L, -0.4f, 1.3f),
                EditOperation.KeyframePoint(1_000L, 1.4f, -0.2f)
            ),
            useValueY = false,
            defaultValue = 0.5f,
            startTimeMs = 0L,
            normalizedPosition = true
        )

        assertTrue(expression.contains("0.0"))
        assertTrue(expression.contains("1.0"))
        assertTrue(!expression.contains("-0.4"))
        assertTrue(!expression.contains("1.4"))
    }
}

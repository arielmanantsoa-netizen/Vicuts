package com.tharunbirla.librecuts.tracking

import android.graphics.Bitmap
import com.tharunbirla.librecuts.models.EditOperation
import com.tharunbirla.librecuts.models.KeyframeTrack
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** A caller-provided, downsampled luma frame; expected dimensions are typically <= 320x180. */
data class GrayFrame(
    val timeMs: Long,
    val width: Int,
    val height: Int,
    val luma: ByteArray
) {
    init {
        require(width > 0 && height > 0 && luma.size == width * height) {
            "GrayFrame must contain exactly width*height luma samples"
        }
    }

    operator fun get(x: Int, y: Int): Int = luma[y * width + x].toInt() and 0xFF
}

data class PointTrackSample(
    val timeMs: Long,
    val x: Float,
    val y: Float,
    val confidence: Float
)

data class PointTrackerConfig(
    val patchRadiusPx: Int = 5,
    val searchRadiusPx: Int = 18,
    val smoothing: Float = 0.65f,
    val templateUpdate: Float = 0.08f,
    val minimumConfidence: Float = 0.35f
) {
    init {
        require(patchRadiusPx in 2..16)
        require(searchRadiusPx in 2..64)
        require(smoothing in 0f..1f)
        require(templateUpdate in 0f..1f)
        require(minimumConfidence in 0f..1f)
    }
}

/**
 * Small-memory single-point tracker using exhaustive SAD block matching.
 *
 * The caller decodes/subsamples frames (for example 160-320px wide, 5-10 samples/s)
 * and feeds them sequentially. This class stores only a small patch and track points;
 * it does not retain source frames or require OpenCV/TFLite/ML models.
 */
class LightweightPointTracker(
    private val config: PointTrackerConfig = PointTrackerConfig()
) {
    private var template: IntArray? = null
    private var lastWidth = 0
    private var lastHeight = 0
    private var lastX = 0f
    private var lastY = 0f
    private var initialized = false
    private val samples = ArrayList<PointTrackSample>()

    fun reset() {
        template = null
        lastWidth = 0
        lastHeight = 0
        lastX = 0f
        lastY = 0f
        initialized = false
        samples.clear()
    }

    /** Starts tracking at a normalized point in the first frame. */
    fun start(frame: GrayFrame, x: Float, y: Float): PointTrackSample {
        reset()
        return setAnchor(frame, x, y)
    }

    /**
     * Re-anchors the tracking patch at a new normalized position without clearing
     * previously recorded samples (useful after temporary occlusion or low-confidence stop).
     */
    fun resumeAt(frame: GrayFrame, x: Float, y: Float): PointTrackSample {
        return setAnchor(frame, x, y)
    }

    private fun setAnchor(frame: GrayFrame, x: Float, y: Float): PointTrackSample {
        val radius = config.patchRadiusPx
        require(frame.width > radius * 2 && frame.height > radius * 2) {
            "Downsampled frame is too small for the configured tracking patch"
        }
        val centerX = (x.coerceIn(0f, 1f) * (frame.width - 1))
            .toInt()
            .coerceIn(radius, frame.width - radius - 1)
        val centerY = (y.coerceIn(0f, 1f) * (frame.height - 1))
            .toInt()
            .coerceIn(radius, frame.height - radius - 1)
        val nx = centerX.toFloat() / (frame.width - 1).coerceAtLeast(1)
        val ny = centerY.toFloat() / (frame.height - 1).coerceAtLeast(1)
        template = extractPatch(frame, centerX, centerY)
        lastWidth = frame.width
        lastHeight = frame.height
        lastX = nx
        lastY = ny
        initialized = true
        return PointTrackSample(frame.timeMs, nx, ny, 1f).also(samples::add)
    }

    /** Returns null when the best match is below minimumConfidence. */
    fun track(frame: GrayFrame): PointTrackSample? {
        check(initialized) { "Call start(frame, x, y) before track(frame)" }
        require(frame.width == lastWidth && frame.height == lastHeight) {
            "All frames in a track must use the same downsampled dimensions"
        }
        val reference = template ?: return null
        val radius = config.patchRadiusPx
        val expectedX = (lastX * (frame.width - 1)).toInt()
        val expectedY = (lastY * (frame.height - 1)).toInt()
        val minX = max(radius, expectedX - config.searchRadiusPx)
        val maxX = min(frame.width - radius - 1, expectedX + config.searchRadiusPx)
        val minY = max(radius, expectedY - config.searchRadiusPx)
        val maxY = min(frame.height - radius - 1, expectedY + config.searchRadiusPx)
        if (minX > maxX || minY > maxY) return null

        var bestX = expectedX
        var bestY = expectedY
        var bestSad = Long.MAX_VALUE
        val patchSamples = reference.size
        val maxPossibleSad = patchSamples * 255L

        for (cy in minY..maxY) {
            for (cx in minX..maxX) {
                var sad = 0L
                var index = 0
                for (dy in -radius..radius) {
                    val row = (cy + dy) * frame.width
                    for (dx in -radius..radius) {
                        sad += abs(reference[index] - (frame.luma[row + cx + dx].toInt() and 0xFF))
                        index++
                    }
                }
                if (sad < bestSad) {
                    bestSad = sad
                    bestX = cx
                    bestY = cy
                }
            }
        }
        val bestNorm = 1f - (bestSad.toFloat() / maxPossibleSad).coerceIn(0f, 1f)
        if (bestNorm < config.minimumConfidence) return null

        val rawX = bestX.toFloat() / (frame.width - 1).coerceAtLeast(1)
        val rawY = bestY.toFloat() / (frame.height - 1).coerceAtLeast(1)
        val smoothedX = (lastX + config.smoothing * (rawX - lastX)).coerceIn(0f, 1f)
        val smoothedY = (lastY + config.smoothing * (rawY - lastY)).coerceIn(0f, 1f)

        // Slowly adapt to lighting/appearance changes while avoiding template drift.
        if (config.templateUpdate > 0f) {
            val currentPatch = extractPatch(frame, bestX, bestY)
            val alpha = config.templateUpdate
            for (i in reference.indices) {
                reference[i] = (reference[i] + alpha * (currentPatch[i] - reference[i]))
                    .toInt().coerceIn(0, 255)
            }
        }

        lastX = smoothedX
        lastY = smoothedY
        return PointTrackSample(frame.timeMs, smoothedX, smoothedY, bestNorm).also(samples::add)
    }

    fun samples(): List<PointTrackSample> = samples.toList()

    /**
     * Converts tracked samples into simplified clip-local position keyframes
     * so FFmpeg filter expressions stay compact while preserving motion turns.
     */
    fun toPositionKeyframes(
        clipStartMs: Long = samples.firstOrNull()?.timeMs ?: 0L,
        spatialEpsilon: Float = 0.008f
    ): List<EditOperation.KeyframePoint> {
        if (samples.isEmpty()) return emptyList()
        val simplified = decimateSamples(samples, spatialEpsilon)
        return KeyframeTrack.normalizedPositions(
            simplified.map { sample ->
                EditOperation.KeyframePoint(
                    timeMs = (sample.timeMs - clipStartMs).coerceAtLeast(0L),
                    valueX = sample.x,
                    valueY = sample.y,
                    interpolationType = "linear"
                )
            }
        )
    }

    private fun decimateSamples(
        pts: List<PointTrackSample>,
        epsilon: Float
    ): List<PointTrackSample> {
        if (pts.size <= 2) return pts
        val keep = BooleanArray(pts.size)
        keep[0] = true
        keep[pts.lastIndex] = true
        val ranges = ArrayList<Pair<Int, Int>>()
        ranges.add(0 to pts.lastIndex)

        while (ranges.isNotEmpty()) {
            val (startIndex, endIndex) = ranges.removeAt(ranges.lastIndex)
            val start = pts[startIndex]
            val end = pts[endIndex]
            var maxDist = 0f
            var maxIndex = -1
            for (i in (startIndex + 1) until endIndex) {
                val dist = interpolationError(pts[i], start, end)
                if (dist > maxDist) {
                    maxDist = dist
                    maxIndex = i
                }
            }
            if (maxIndex >= 0 && maxDist > epsilon) {
                keep[maxIndex] = true
                ranges.add(startIndex to maxIndex)
                ranges.add(maxIndex to endIndex)
            }
        }

        return pts.filterIndexed { index, _ -> keep[index] }
    }

    private fun interpolationError(
        p: PointTrackSample,
        a: PointTrackSample,
        b: PointTrackSample
    ): Float {
        val durationMs = b.timeMs - a.timeMs
        if (durationMs <= 0L) {
            return hypot(p.x - a.x, p.y - a.y)
        }
        // Compare against the position the output's linear keyframe segment would
        // produce at this timestamp. A spatial-only projection would erase speed
        // changes along an otherwise straight path.
        val t = ((p.timeMs - a.timeMs).toDouble() / durationMs.toDouble())
            .toFloat().coerceIn(0f, 1f)
        val interpolatedX = a.x + t * (b.x - a.x)
        val interpolatedY = a.y + t * (b.y - a.y)
        return hypot(p.x - interpolatedX, p.y - interpolatedY)
    }

    private fun extractPatch(frame: GrayFrame, centerX: Int, centerY: Int): IntArray {
        val radius = config.patchRadiusPx
        val result = IntArray((radius * 2 + 1) * (radius * 2 + 1))
        var index = 0
        for (dy in -radius..radius) {
            val row = (centerY + dy) * frame.width
            for (dx in -radius..radius) {
                result[index++] = frame.luma[row + centerX + dx].toInt() and 0xFF
            }
        }
        return result
    }
}

/** Convert one decoded frame to bounded-resolution luma for the lightweight tracker. */
fun Bitmap.toGrayFrame(timeMs: Long, maxDimension: Int = 320): GrayFrame {
    require(maxDimension >= 64) { "maxDimension must be at least 64 pixels" }
    val scale = min(1f, maxDimension.toFloat() / max(width, height).toFloat())
    val targetWidth = (width * scale).roundToInt().coerceAtLeast(1)
    val targetHeight = (height * scale).roundToInt().coerceAtLeast(1)
    val sampled = if (targetWidth == width && targetHeight == height) {
        this
    } else {
        Bitmap.createScaledBitmap(this, targetWidth, targetHeight, true)
    }
    val argb = IntArray(targetWidth * targetHeight)
    val luma = ByteArray(targetWidth * targetHeight)
    try {
        sampled.getPixels(argb, 0, targetWidth, 0, 0, targetWidth, targetHeight)
        for (i in argb.indices) {
            val pixel = argb[i]
            val red = (pixel shr 16) and 0xFF
            val green = (pixel shr 8) and 0xFF
            val blue = pixel and 0xFF
            luma[i] = ((77 * red + 150 * green + 29 * blue) shr 8).toByte()
        }
    } finally {
        if (sampled !== this && !sampled.isRecycled) sampled.recycle()
    }
    return GrayFrame(timeMs, targetWidth, targetHeight, luma)
}

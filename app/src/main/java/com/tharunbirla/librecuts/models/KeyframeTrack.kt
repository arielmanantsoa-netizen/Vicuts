package com.tharunbirla.librecuts.models

import kotlin.math.abs

/**
 * Shared, deterministic evaluation for preview and FFmpeg keyframe tracks.
 *
 * Times in KeyframePoint are clip-local milliseconds. For a segment, the
 * interpolationType stored on its left point controls the outgoing segment.
 * Coordinates used by position tracks are normalized to the visible video
 * rectangle (0..1), where (0.5, 0.5) is the center.
 */
object KeyframeTrack {
    const val POSITION_TOLERANCE_MS: Long = 80L

    enum class Easing { LINEAR, EASE_IN, EASE_OUT, EASE_IN_OUT }

    fun easingOf(value: String?): Easing = when (value?.trim()?.lowercase()) {
        "ease-in", "ease_in", "easein" -> Easing.EASE_IN
        "ease-out", "ease_out", "easeout" -> Easing.EASE_OUT
        "ease-in-out", "ease_in_out", "easeinout" -> Easing.EASE_IN_OUT
        else -> Easing.LINEAR
    }

    /** Sorts points and makes duplicate timestamps deterministic (last point wins). */
    fun canonicalize(points: List<EditOperation.KeyframePoint>): List<EditOperation.KeyframePoint> {
        if (points.isEmpty()) return emptyList()
        val sorted = points.withIndex()
            .filter { it.value.timeMs >= 0L && it.value.valueX.isFinite() && it.value.valueY.isFinite() }
            .sortedWith(compareBy<IndexedValue<EditOperation.KeyframePoint>> { it.value.timeMs }.thenBy { it.index })
        if (sorted.isEmpty()) return emptyList()
        val unique = ArrayList<EditOperation.KeyframePoint>(sorted.size)
        for ((_, point) in sorted) {
            if (unique.isNotEmpty() && unique.last().timeMs == point.timeMs) {
                unique[unique.lastIndex] = point
            } else {
                unique += point
            }
        }
        return unique
    }

    fun normalizedPositions(points: List<EditOperation.KeyframePoint>): List<EditOperation.KeyframePoint> =
        canonicalize(points).map { point ->
            point.copy(valueX = point.valueX.coerceIn(0f, 1f), valueY = point.valueY.coerceIn(0f, 1f))
        }

    /** Upserts a keyframe, preserving the existing timestamp when editing near a point. */
    fun upsert(
        points: List<EditOperation.KeyframePoint>,
        point: EditOperation.KeyframePoint,
        toleranceMs: Long = POSITION_TOLERANCE_MS
    ): List<EditOperation.KeyframePoint> {
        val canonical = canonicalize(points).toMutableList()
        val nearestIndex = canonical.indices
            .filter { abs(canonical[it].timeMs - point.timeMs) <= toleranceMs }
            .minByOrNull { abs(canonical[it].timeMs - point.timeMs) }
        if (nearestIndex != null) {
            canonical[nearestIndex] = point.copy(timeMs = canonical[nearestIndex].timeMs)
        } else {
            canonical += point
        }
        return canonicalize(canonical)
    }

    fun nearestIndex(
        points: List<EditOperation.KeyframePoint>,
        timeMs: Long,
        toleranceMs: Long = POSITION_TOLERANCE_MS
    ): Int? {
        val canonical = canonicalize(points)
        return canonical.indices
            .filter { abs(canonical[it].timeMs - timeMs) <= toleranceMs }
            .minByOrNull { abs(canonical[it].timeMs - timeMs) }
    }

    fun removeNearest(
        points: List<EditOperation.KeyframePoint>,
        timeMs: Long,
        toleranceMs: Long = POSITION_TOLERANCE_MS
    ): List<EditOperation.KeyframePoint> {
        val canonical = canonicalize(points).toMutableList()
        val index = nearestIndex(canonical, timeMs, toleranceMs) ?: return canonical
        canonical.removeAt(index)
        return canonical
    }

    fun evaluateScalar(
        points: List<EditOperation.KeyframePoint>,
        timeMs: Long,
        defaultValue: Float
    ): Float {
        val track = canonicalize(points)
        if (track.isEmpty()) return defaultValue
        if (timeMs <= track.first().timeMs) return track.first().valueX
        if (timeMs >= track.last().timeMs) return track.last().valueX
        val i = track.indexOfLast { it.timeMs <= timeMs }.coerceAtLeast(0)
        val left = track[i]
        val right = track[i + 1]
        val progress = (timeMs - left.timeMs).toFloat() / (right.timeMs - left.timeMs).toFloat()
        val eased = ease(progress, easingOf(left.interpolationType))
        return left.valueX + eased * (right.valueX - left.valueX)
    }

    fun evaluatePosition(
        points: List<EditOperation.KeyframePoint>,
        timeMs: Long,
        defaultX: Float,
        defaultY: Float
    ): Pair<Float, Float> {
        val track = canonicalize(points)
        if (track.isEmpty()) return defaultX.coerceIn(0f, 1f) to defaultY.coerceIn(0f, 1f)
        if (timeMs <= track.first().timeMs) return normalized(track.first())
        if (timeMs >= track.last().timeMs) return normalized(track.last())
        val i = track.indexOfLast { it.timeMs <= timeMs }.coerceAtLeast(0)
        val left = track[i]
        val right = track[i + 1]
        val progress = (timeMs - left.timeMs).toFloat() / (right.timeMs - left.timeMs).toFloat()
        val eased = ease(progress, easingOf(left.interpolationType))
        return (left.valueX + eased * (right.valueX - left.valueX)).coerceIn(0f, 1f) to
            (left.valueY + eased * (right.valueY - left.valueY)).coerceIn(0f, 1f)
    }

    fun ffmpegExpression(
        points: List<EditOperation.KeyframePoint>,
        useValueY: Boolean,
        defaultValue: Float,
        startTimeMs: Long,
        timeVar: String = "t",
        normalizedPosition: Boolean = false
    ): String {
        val track = if (normalizedPosition) normalizedPositions(points) else canonicalize(points)
        if (track.isEmpty()) {
            return if (normalizedPosition) defaultValue.coerceIn(0f, 1f).toString() else defaultValue.toString()
        }
        fun value(point: EditOperation.KeyframePoint) = if (useValueY) point.valueY else point.valueX
        if (track.size == 1) return value(track.first()).toString()

        // FFmpeg overlay's t is on the project timeline; keyframe times are clip-local.
        val tRel = "($timeVar-${startTimeMs / 1000.0})"
        var expression = value(track.last()).toString()
        for (i in track.size - 2 downTo 0) {
            val left = track[i]
            val right = track[i + 1]
            val t1 = left.timeMs / 1000.0
            val t2 = right.timeMs / 1000.0
            val duration = t2 - t1
            val u = "(($tRel-$t1)/$duration)"
            val eased = ffmpegEase(u, easingOf(left.interpolationType))
            val segment = "${value(left)}+(${value(right) - value(left)})*($eased)"
            expression = "if(lt($tRel\\, $t2)\\, $segment\\, $expression)"
        }
        return "if(lt($tRel\\, ${track.first().timeMs / 1000.0})\\, ${value(track.first())}\\, $expression)"
    }

    private fun normalized(point: EditOperation.KeyframePoint): Pair<Float, Float> =
        point.valueX.coerceIn(0f, 1f) to point.valueY.coerceIn(0f, 1f)

    private fun ease(progress: Float, easing: Easing): Float {
        val t = progress.coerceIn(0f, 1f)
        return when (easing) {
            Easing.LINEAR -> t
            Easing.EASE_IN -> t * t
            Easing.EASE_OUT -> 1f - (1f - t) * (1f - t)
            Easing.EASE_IN_OUT -> if (t < 0.5f) 2f * t * t else 1f - 2f * (1f - t) * (1f - t)
        }
    }

    private fun ffmpegEase(u: String, easing: Easing): String = when (easing) {
        Easing.LINEAR -> u
        Easing.EASE_IN -> "($u)*($u)"
        Easing.EASE_OUT -> "1-(1-($u))*(1-($u))"
        Easing.EASE_IN_OUT -> "if(lt($u\\,0.5)\\,2*($u)*($u)\\,1-2*(1-($u))*(1-($u)))"
    }
}

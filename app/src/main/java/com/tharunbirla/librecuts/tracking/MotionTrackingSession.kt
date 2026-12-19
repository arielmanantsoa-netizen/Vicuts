package com.tharunbirla.librecuts.tracking

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.media.MediaMetadataRetriever
import android.net.Uri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.math.min

/** Samples one source-video segment and returns clip-local position keyframes. */
class MotionTrackingSession(
    context: Context,
    private val maxFrameDimension: Int = 256,
    private val sampleIntervalMs: Long = 120L,
    private val tracker: LightweightPointTracker = LightweightPointTracker()
) {
    private val appContext = context.applicationContext

    init {
        require(maxFrameDimension >= 64)
        require(sampleIntervalMs > 0L)
    }

    data class Request(
        val sourceUri: Uri,
        val timelineStartMs: Long,
        val timelineEndMs: Long,
        val clipStartMs: Long,
        /** Source time at timelineStartMs, in milliseconds. */
        val sourceStartMs: Long,
        /** Absolute source-time change per timeline millisecond. */
        val sourceMsPerTimelineMs: Float = 1f,
        val reverseSource: Boolean = false,
        val sourceMinMs: Long = 0L,
        val sourceMaxMs: Long = Long.MAX_VALUE,
        val anchorX: Float,
        val anchorY: Float
    ) {
        init {
            require(timelineStartMs >= clipStartMs) { "Tracking must start at or after the overlay start" }
            require(timelineEndMs >= timelineStartMs) { "Tracking end must follow its start" }
            require(sourceMsPerTimelineMs.isFinite() && sourceMsPerTimelineMs > 0f)
            require(sourceMinMs >= 0L && sourceMaxMs >= sourceMinMs)
            require(anchorX.isFinite() && anchorY.isFinite())
        }
    }

    sealed interface Result {
        data class Completed(
            val keyframes: List<com.tharunbirla.librecuts.models.EditOperation.KeyframePoint>,
            val sampleCount: Int
        ) : Result

        data class LostTarget(
            val lastTrackedTimeMs: Long,
            val keyframes: List<com.tharunbirla.librecuts.models.EditOperation.KeyframePoint>
        ) : Result

        data class Error(val message: String, val cause: Throwable? = null) : Result
    }

    /**
     * Decodes one frame at a time on Dispatchers.IO. The temporary frame bitmap is
     * recycled immediately after its luma plane has been copied.
     */
    suspend fun run(
        request: Request,
        onProgress: (timelineTimeMs: Long, timelineEndMs: Long) -> Unit = { _, _ -> }
    ): Result = withContext(Dispatchers.IO) {
        tracker.reset()
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(appContext, request.sourceUri)
            val rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                ?.toIntOrNull()?.let { ((it % 360) + 360) % 360 } ?: 0
            val encodedWidth = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                ?.toIntOrNull() ?: 0
            val encodedHeight = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                ?.toIntOrNull() ?: 0

            var timelineTimeMs = request.timelineStartMs
            var hasAnchor = false
            var lastTrackedTimeMs = timelineTimeMs
            val lastValidSourceMs = if (request.sourceMaxMs > request.sourceMinMs) {
                request.sourceMaxMs - 1L
            } else request.sourceMaxMs

            while (true) {
                currentCoroutineContext().ensureActive()
                val relativeMs = timelineTimeMs - request.timelineStartMs
                val direction = if (request.reverseSource) -1.0 else 1.0
                val sourceOffsetMs = (
                    relativeMs.toDouble() * request.sourceMsPerTimelineMs.toDouble() * direction
                    ).toLong()
                val sourceTime = (request.sourceStartMs + sourceOffsetMs)
                    .coerceIn(request.sourceMinMs, lastValidSourceMs)
                val safeSourceTimeUs = sourceTime.coerceAtMost(Long.MAX_VALUE / 1_000L) * 1_000L
                val decoded = retriever.getFrameAtTime(
                    safeSourceTimeUs,
                    MediaMetadataRetriever.OPTION_CLOSEST
                ) ?: return@withContext Result.Error("Impossible de décoder une frame à ${sourceTime} ms")

                val upright = makeUpright(decoded, rotation, encodedWidth, encodedHeight)
                val grayFrame = try {
                    upright.toGrayFrame(
                        timeMs = (timelineTimeMs - request.clipStartMs).coerceAtLeast(0L),
                        maxDimension = maxFrameDimension
                    )
                } finally {
                    if (upright !== decoded && !upright.isRecycled) upright.recycle()
                    if (!decoded.isRecycled) decoded.recycle()
                }

                if (!hasAnchor) {
                    tracker.start(grayFrame, request.anchorX, request.anchorY)
                    hasAnchor = true
                } else if (tracker.track(grayFrame) == null) {
                    val partial = tracker.toPositionKeyframes(clipStartMs = 0L)
                    return@withContext Result.LostTarget(lastTrackedTimeMs, partial)
                } else {
                    lastTrackedTimeMs = timelineTimeMs
                }
                onProgress(timelineTimeMs, request.timelineEndMs)

                if (timelineTimeMs >= request.timelineEndMs) break
                val nextTimeMs = min(
                    request.timelineEndMs,
                    timelineTimeMs + sampleIntervalMs
                )
                if (nextTimeMs <= timelineTimeMs) break
                timelineTimeMs = nextTimeMs
            }

            Result.Completed(
                keyframes = tracker.toPositionKeyframes(clipStartMs = 0L),
                sampleCount = tracker.samples().size
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Result.Error(error.message ?: "Erreur pendant le suivi du mouvement", error)
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun makeUpright(
        source: Bitmap,
        rotationDegrees: Int,
        encodedWidth: Int,
        encodedHeight: Int
    ): Bitmap {
        if (rotationDegrees == 0) return source
        val expectedUprightWidth = if (rotationDegrees == 90 || rotationDegrees == 270) encodedHeight else encodedWidth
        val expectedUprightHeight = if (rotationDegrees == 90 || rotationDegrees == 270) encodedWidth else encodedHeight
        // Some Android decoders already apply 90/270-degree metadata rotation.
        // Compare dimensions to avoid rotating those frames twice.
        if (expectedUprightWidth > 0 && expectedUprightHeight > 0 &&
            source.width == expectedUprightWidth && source.height == expectedUprightHeight &&
            (rotationDegrees == 90 || rotationDegrees == 270)
        ) return source

        val matrix = Matrix().apply { postRotate(rotationDegrees.toFloat()) }
        return Bitmap.createBitmap(source, 0, 0, source.width, source.height, matrix, true)
    }
}

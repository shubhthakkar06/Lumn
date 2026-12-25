package com.example.musicapp.audio.hrtf

import com.example.musicapp.audio.director.SpatialRenderMode
import com.example.musicapp.audio.director.StageKeyframe
import com.example.musicapp.audio.director.StageScore
import com.example.musicapp.audio.director.TransitionType
import com.example.musicapp.audio.stems.StemRole
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

data class LiveStageTelemetry(
    val usingStems: Boolean = false,
    val activeSectionLabel: String = "",
    val movingCount: Int = 0,
    val movingBudgetMax: Int = 2,
    val confidence: Float = 0f,
    val lowConfidenceReason: String? = null,
    val crossfadeProgress: Float = 0f,
    val keyframes: Map<StemRole, StageKeyframe> = emptyMap(),
    val averageBlockCpuMs: Float = 0f
)

/**
 * Wraps [StageBinauralRenderer] to process arbitrary ExoPlayer buffer sizes cleanly on the audio
 * thread while guaranteeing exact `BLOCK = 256`-frame overlap-save framing and sample-locked
 * equal-power crossfading from live stereo mix -> stem HRTF render at section boundaries.
 */
class BinauralStreamAdapter(
    val sampleRate: Int,
    hrtfProvider: HrtfProvider = BundledResourceHrtfProvider,
    packId: String = BundledResourceHrtfProvider.PACK_MIT_KEMAR
) {
    val renderer = StageBinauralRenderer(sampleRate, hrtfProvider, packId)
    private val block = StageBinauralRenderer.BLOCK

    private val dryFifoL = FloatArray(block * 2)
    private val dryFifoR = FloatArray(block * 2)
    private val dryBlockInterleaved = FloatArray(block * 2)
    private val outFifo = FloatArray(block * 8) // up to 4 blocks ring
    private val stemBlockScratch = HashMap<StemRole, FloatArray>()
    private val stemAccum = HashMap<StemRole, FloatArray>()

    private var accumCount = 0
    private var outReadPos = 0
    private var outCount = 0

    private var xfadeWeight = 0f // 0 = dry stereo mix, 1 = spatial stem render
    private var targetUseStems = false
    private var scheduledXfadeAtMs = -1L

    private var emaCpuMs = 0f

    fun reset(clearCrossfade: Boolean = false) {
        renderer.reset()
        accumCount = 0
        outReadPos = 0
        outCount = 0
        if (clearCrossfade) {
            xfadeWeight = 0f
            targetUseStems = false
            scheduledXfadeAtMs = -1L
        }
    }

    /** Schedules smooth section-boundary transition from stereo mix to neural stems. */
    fun scheduleStemActivation(enable: Boolean, boundaryMs: Long) {
        targetUseStems = enable
        scheduledXfadeAtMs = if (enable) boundaryMs else -1L
    }

    /**
     * Processes [frames] interleaved stereo frames of [dryStereoIn] and aligned [stemsIn] chunk,
     * writing processed stereo in-place into [dryStereoIn] and returning live telemetry.
     */
    fun processChunk(
        dryStereoIn: FloatArray,
        stemsIn: Map<StemRole, FloatArray>,
        frames: Int,
        score: StageScore,
        startSamplePos: Long,
        bypass: Boolean
    ): LiveStageTelemetry {
        val xfadeStepPerSample = 1f / (0.45f * sampleRate).coerceAtLeast(1f)
        val tMsNow = (startSamplePos * 1000L) / sampleRate

        for (role in stemsIn.keys) {
            if (role !in stemAccum) stemAccum[role] = FloatArray(block * 2)
            if (role !in stemBlockScratch) stemBlockScratch[role] = FloatArray(block * 2)
        }

        // Prime initial output FIFO latency = BLOCK samples so 1:1 frame count is returned cleanly
        var writtenOut = 0
        var inOffset = 0
        while (inOffset < frames) {
            val need = block - accumCount
            val take = min(need, frames - inOffset)
            for (i in 0 until take) {
                val srcIdx = (inOffset + i) * 2
                dryFifoL[accumCount + i] = dryStereoIn[srcIdx]
                dryFifoR[accumCount + i] = dryStereoIn[srcIdx + 1]
            }
            for ((role, src) in stemsIn) {
                val dst = stemAccum[role]!!
                System.arraycopy(src, inOffset * 2, dst, accumCount * 2, take * 2)
            }
            accumCount += take

            if (accumCount == block) {
                val blockStartMs = ((startSamplePos + inOffset + take - block) * 1000L) / sampleRate
                val t0 = System.nanoTime()
                for ((role, buf) in stemAccum) {
                    System.arraycopy(buf, 0, stemBlockScratch[role]!!, 0, block * 2)
                }
                val isDelta = renderer.renderMode == SpatialRenderMode.MIX_PRESERVING_DELTA
                val spatialBlock = if (isDelta) {
                    for (i in 0 until block) {
                        dryBlockInterleaved[i * 2] = dryFifoL[i]
                        dryBlockInterleaved[i * 2 + 1] = dryFifoR[i]
                    }
                    if (bypass) {
                        dryBlockInterleaved
                    } else {
                        renderer.renderDelta(
                            origStereo = dryBlockInterleaved,
                            stems = stemBlockScratch,
                            totalFrames = block,
                            score = score,
                            startTimeMs = blockStartMs,
                            alpha = renderer.effectiveDeltaAlpha()
                        )
                    }
                } else {
                    renderer.render(
                        stems = stemBlockScratch,
                        totalFrames = block,
                        score = score,
                        startTimeMs = blockStartMs,
                        bypass = bypass
                    )
                }
                val dtMs = (System.nanoTime() - t0) / 1_000_000f
                emaCpuMs = if (emaCpuMs == 0f) dtMs else emaCpuMs * 0.9f + dtMs * 0.1f

                val readyNow = targetUseStems && (scheduledXfadeAtMs < 0L || blockStartMs >= scheduledXfadeAtMs)
                for (i in 0 until block) {
                    xfadeWeight = if (readyNow) {
                        (xfadeWeight + xfadeStepPerSample).coerceAtMost(1f)
                    } else {
                        (xfadeWeight - xfadeStepPerSample).coerceAtLeast(0f)
                    }
                    val outL: Float
                    val outR: Float
                    if (isDelta) {
                        // Linear crossfade: (1 - w)*x_orig + w*(x_orig + delta) = x_orig + w*delta (zero +3dB bump)
                        outL = dryFifoL[i] + xfadeWeight * (spatialBlock[i * 2] - dryFifoL[i])
                        outR = dryFifoR[i] + xfadeWeight * (spatialBlock[i * 2 + 1] - dryFifoR[i])
                    } else {
                        val angle = xfadeWeight * (PI * 0.5)
                        val gDry = cos(angle).toFloat()
                        val gStem = sin(angle).toFloat()
                        outL = dryFifoL[i] * gDry + spatialBlock[i * 2] * gStem
                        outR = dryFifoR[i] * gDry + spatialBlock[i * 2 + 1] * gStem
                    }

                    val wPos = (outReadPos + outCount) % (outFifo.size / 2)
                    outFifo[wPos * 2] = outL
                    outFifo[wPos * 2 + 1] = outR
                    outCount++
                }
                accumCount = 0
            }

            while (writtenOut < inOffset + take && outCount > 0) {
                dryStereoIn[writtenOut * 2] = outFifo[outReadPos * 2]
                dryStereoIn[writtenOut * 2 + 1] = outFifo[outReadPos * 2 + 1]
                outReadPos = (outReadPos + 1) % (outFifo.size / 2)
                outCount--
                writtenOut++
            }
            while (writtenOut < inOffset + take) {
                // During first <= 5.8 ms priming block, pass dry sample transparently
                writtenOut++
            }
            inOffset += take
        }

        val activeSec = score.sections.lastOrNull { it.startMs <= tMsNow }?.label.orEmpty()
        var moving = 0
        val kfMap = LinkedHashMap<StemRole, StageKeyframe>(score.stemRoles.size)
        for (role in score.stemRoles) {
            score.sampleStem(role, tMsNow)?.let { kfMap[role] = it }
            val list = score.stems[role].orEmpty()
            val seg = list.lastOrNull { it.tMs <= tMsNow }
            val next = list.firstOrNull { it.tMs > tMsNow }
            if (next != null && seg != null && next.transition.type != TransitionType.HOLD) {
                val moved = abs(StageScore.wrapAngleDeg(next.azimuthDeg - seg.azimuthDeg)) > 1f ||
                    abs(next.elevationDeg - seg.elevationDeg) > 1f
                if (moved && tMsNow < seg.tMs + next.transition.durationMs) moving++
            }
        }

        return LiveStageTelemetry(
            usingStems = xfadeWeight > 0.05f,
            activeSectionLabel = activeSec,
            movingCount = moving,
            movingBudgetMax = com.example.musicapp.audio.director.PerceptualConfig.MAX_SIMULTANEOUS_MOVERS,
            confidence = score.confidence,
            lowConfidenceReason = score.lowConfidenceReason,
            crossfadeProgress = xfadeWeight,
            keyframes = kfMap,
            averageBlockCpuMs = emaCpuMs
        )
    }
}

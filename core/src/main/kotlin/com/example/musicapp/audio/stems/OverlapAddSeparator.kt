package com.example.musicapp.audio.stems

import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

data class StreamingSeparationSummary(
    val totalFrames: Int,
    val sampleRate: Int,
    val rawResidualRmsRatio: Float,
    val residualFoldedToOther: Boolean
)

/** Runs stem separation on one fixed-size interleaved stereo PCM segment (`frames * 2` floats). */
fun interface StemSegmentRunner {
    /** Returns `stemRoles.size` interleaved stereo float buffers, each of length `frames * 2`. */
    fun separateSegment(interleavedStereo: FloatArray, frames: Int, sampleRate: Int): Array<FloatArray>
}

data class SeparationOutput(
    val stemRoles: List<StemRole>,
    /** Planar-per-stem interleaved stereo PCM buffers (`FloatArray(totalFrames * 2)` each). */
    val stems: Array<FloatArray>,
    val sampleRate: Int,
    val totalFrames: Int,
    val rawResidualRmsRatio: Float,
    val residualFoldedToOther: Boolean
)

/**
 * Overlap-add segmented waveform stem separator with strict null-sum residual verification.
 *
 * Splits full tracks into overlapping segments of [segmentFrames] samples, crossfades adjacent
 * segments with power-weighted triangular windows matching Meta Demucs' `apply_model`, and verifies
 * that all separated stems sum back to the original mix within [maxResidualRmsRatio] (folding any
 * excess residual into [StemRole.OTHER]).
 */
class OverlapAddSeparator(
    private val roles: List<StemRole>,
    private val sampleRate: Int = SeparationConfig.DEFAULT_SAMPLE_RATE,
    private val segmentFrames: Int = (sampleRate * SeparationConfig.SEGMENT_SECONDS).toInt(),
    private val overlapRatio: Float = SeparationConfig.OVERLAP_RATIO,
    private val transitionPower: Float = SeparationConfig.TRANSITION_POWER,
    private val maxResidualRmsRatio: Float = SeparationConfig.MAX_RESIDUAL_RMS_RATIO
) {
    init {
        require(roles.isNotEmpty()) { "Stem roles must not be empty." }
        require(roles.contains(StemRole.OTHER)) { "Stem roles must include OTHER to absorb residuals." }
        require(segmentFrames >= 256) { "segmentFrames must be >= 256." }
    }

    fun separate(
        interleavedMix: FloatArray,
        totalFrames: Int,
        runner: StemSegmentRunner,
        onProgress: (completedSegments: Int, totalSegments: Int) -> Unit = { _, _ -> }
    ): SeparationOutput {
        if (totalFrames <= 0) {
            return SeparationOutput(
                stemRoles = roles,
                stems = Array(roles.size) { FloatArray(0) },
                sampleRate = sampleRate,
                totalFrames = 0,
                rawResidualRmsRatio = 0f,
                residualFoldedToOther = false
            )
        }

        val overlapFrames = (segmentFrames * overlapRatio).toInt().coerceIn(64, segmentFrames / 2)
        val stride = (segmentFrames - overlapFrames).coerceAtLeast(1)
        val stemCount = roles.size

        // Triangular OLA weight shaped by transitionPower (1.0f = linear Demucs weight)
        val half = segmentFrames / 2
        val weight = FloatArray(segmentFrames) { n ->
            val tri = if (n < half) (n + 1).toFloat() / half else (segmentFrames - n).toFloat() / (segmentFrames - half)
            tri.coerceAtLeast(1e-4f).pow(transitionPower)
        }

        val outStems = Array(stemCount) { FloatArray(totalFrames * 2) }
        val sumWeight = FloatArray(totalFrames)
        val chunkIn = FloatArray(segmentFrames * 2)

        val segmentStarts = mutableListOf<Int>()
        var offset = 0
        while (offset < totalFrames) {
            segmentStarts += offset
            offset += stride
        }

        for ((segIdx, start) in segmentStarts.withIndex()) {
            val validFrames = min(segmentFrames, totalFrames - start)
            // Match Meta Demucs TensorChunk.padded + center_trim so short tail chunks keep exact mean/std balance
            val padLeft = (segmentFrames - validFrames) / 2
            chunkIn.fill(0f)
            System.arraycopy(interleavedMix, start * 2, chunkIn, padLeft * 2, validFrames * 2)

            val segOut = runner.separateSegment(chunkIn, segmentFrames, sampleRate)
            require(segOut.size == stemCount) {
                "Runner returned ${segOut.size} stems, expected $stemCount."
            }

            for (f in 0 until validFrames) {
                val w = weight[f]
                val dstIdx = (start + f) * 2
                val srcIdx = (padLeft + f) * 2
                for (s in 0 until stemCount) {
                    val stemBuf = segOut[s]
                    outStems[s][dstIdx] += stemBuf[srcIdx] * w
                    outStems[s][dstIdx + 1] += stemBuf[srcIdx + 1] * w
                }
                sumWeight[start + f] += w
            }
            onProgress(segIdx + 1, segmentStarts.size)
        }

        // Normalize OLA accumulators
        val totalSamples = totalFrames * 2
        for (f in 0 until totalFrames) {
            val invW = 1f / max(sumWeight[f], 1e-6f)
            val idx = f * 2
            for (s in 0 until stemCount) {
                outStems[s][idx] *= invW
                outStems[s][idx + 1] *= invW
            }
        }

        // Null-sum residual verification
        var origEnergy = 0.0
        var residualEnergy = 0.0
        val residual = FloatArray(totalSamples)
        for (i in 0 until totalSamples) {
            var stemSum = 0f
            for (s in 0 until stemCount) stemSum += outStems[s][i]
            val orig = interleavedMix[i]
            val res = orig - stemSum
            residual[i] = res
            origEnergy += orig.toDouble() * orig.toDouble()
            residualEnergy += res.toDouble() * res.toDouble()
        }

        val rmsOrig = sqrt(origEnergy / totalSamples).toFloat()
        val rmsRes = sqrt(residualEnergy / totalSamples).toFloat()
        val residualRatio = if (rmsOrig > 1e-6f) rmsRes / rmsOrig else 0f

        val folded = residualRatio > maxResidualRmsRatio
        if (folded) {
            val otherIdx = roles.indexOf(StemRole.OTHER)
            val otherBuf = outStems[otherIdx]
            for (i in 0 until totalSamples) {
                otherBuf[i] += residual[i]
            }
        }

        return SeparationOutput(
            stemRoles = roles,
            stems = outStems,
            sampleRate = sampleRate,
            totalFrames = totalFrames,
            rawResidualRmsRatio = residualRatio,
            residualFoldedToOther = folded
        )
    }

    /**
     * Low-RAM streaming overlap-add separation reading [mixWavFile] one segment at a time and
     * writing finalized 16-bit WAV frames directly into [outputStemFiles]. Keeps only one
     * `segmentFrames` ring window in JVM heap (~16 MB vs >600 MB for full-track buffers).
     */
    fun separateFromWavToFiles(
        mixWavFile: File,
        totalFrames: Int,
        outputStemFiles: Map<StemRole, File>,
        runner: StemSegmentRunner,
        onProgress: (completedSegments: Int, totalSegments: Int) -> Unit = { _, _ -> }
    ): StreamingSeparationSummary {
        if (totalFrames <= 0) {
            roles.forEach { role ->
                val target = requireNotNull(outputStemFiles[role]) { "Missing output file for $role" }
                WavStemIo.writeStereoWav(target, FloatArray(0), 0, sampleRate)
            }
            return StreamingSeparationSummary(0, sampleRate, 0f, false)
        }

        val overlapFrames = (segmentFrames * overlapRatio).toInt().coerceIn(64, segmentFrames / 2)
        val stride = (segmentFrames - overlapFrames).coerceAtLeast(1)
        val stemCount = roles.size
        val half = segmentFrames / 2
        val weight = FloatArray(segmentFrames) { n ->
            val tri = if (n < half) (n + 1).toFloat() / half else (segmentFrames - n).toFloat() / (segmentFrames - half)
            tri.coerceAtLeast(1e-4f).pow(transitionPower)
        }

        // Fixed O(segmentFrames) rolling OLA accumulators — never grows with track duration.
        val ringCap = segmentFrames
        val ringStems = Array(stemCount) { FloatArray(ringCap * 2) }
        val ringWeight = FloatArray(ringCap)
        val chunkIn = FloatArray(segmentFrames * 2)
        val mixReadScratch = FloatArray(segmentFrames * 2)
        val mixFlushScratch = FloatArray(segmentFrames * 2)
        val pcmChunkBytes = Array(stemCount) { ByteArray(4096 * 4) }

        val tempFiles = roles.associateWith { role ->
            val dst = requireNotNull(outputStemFiles[role]) { "Missing output file for $role" }
            dst.parentFile?.mkdirs()
            File(dst.parentFile, "${dst.name}.tmp")
        }
        val outs = roles.map { role ->
            val f = tempFiles.getValue(role)
            BufferedOutputStream(FileOutputStream(f), 32_768).also {
                it.write(WavStemIo.buildHeader(0, sampleRate))
            }
        }

        val segmentStarts = mutableListOf<Int>()
        var offset = 0
        while (offset < totalFrames) {
            segmentStarts += offset
            offset += stride
        }

        var origEnergy = 0.0
        var residualEnergy = 0.0
        var flushedUpTo = 0
        val bb = ByteBuffer.allocate(4096 * 4).order(ByteOrder.LITTLE_ENDIAN)

        try {
            RandomAccessFile(mixWavFile, "r").use { mixRaf ->
                for ((segIdx, start) in segmentStarts.withIndex()) {
                    val validFrames = min(segmentFrames, totalFrames - start)
                    val padLeft = (segmentFrames - validFrames) / 2
                    chunkIn.fill(0f)
                    val readFrames = WavStemIo.readFrames(mixRaf, start, validFrames, mixReadScratch)
                    val copyFrames = min(validFrames, readFrames)
                    if (copyFrames > 0) {
                        System.arraycopy(mixReadScratch, 0, chunkIn, padLeft * 2, copyFrames * 2)
                    }

                    val segOut = runner.separateSegment(chunkIn, segmentFrames, sampleRate)
                    require(segOut.size == stemCount) {
                        "Runner returned ${segOut.size} stems, expected $stemCount."
                    }

                    for (f in 0 until validFrames) {
                        val w = weight[f]
                        val slot = (start + f) % ringCap
                        val dstIdx = slot * 2
                        val srcIdx = (padLeft + f) * 2
                        for (s in 0 until stemCount) {
                            val stemBuf = segOut[s]
                            ringStems[s][dstIdx] += stemBuf[srcIdx] * w
                            ringStems[s][dstIdx + 1] += stemBuf[srcIdx + 1] * w
                        }
                        ringWeight[slot] += w
                    }

                    val flushEnd = if (segIdx + 1 < segmentStarts.size) {
                        min(segmentStarts[segIdx + 1], totalFrames)
                    } else {
                        totalFrames
                    }
                    var cursor = flushedUpTo
                    while (cursor < flushEnd) {
                        val batch = min(4096, flushEnd - cursor)
                        val gotMix = WavStemIo.readFrames(mixRaf, cursor, batch, mixFlushScratch)
                        for (s in 0 until stemCount) {
                            bb.clear()
                            val rBuf = ringStems[s]
                            for (b in 0 until batch) {
                                val slot = (cursor + b) % ringCap
                                val invW = 1f / max(ringWeight[slot], 1e-6f)
                                val idx = slot * 2
                                val l = (rBuf[idx] * invW).coerceIn(-1f, 1f)
                                val r = (rBuf[idx + 1] * invW).coerceIn(-1f, 1f)
                                bb.putShort((l * 32767f).roundToInt().toShort())
                                bb.putShort((r * 32767f).roundToInt().toShort())
                            }
                            outs[s].write(bb.array(), 0, batch * 4)
                        }
                        for (b in 0 until batch) {
                            val slot = (cursor + b) % ringCap
                            val invW = 1f / max(ringWeight[slot], 1e-6f)
                            val idx = slot * 2
                            var sumL = 0f
                            var sumR = 0f
                            for (s in 0 until stemCount) {
                                sumL += ringStems[s][idx] * invW
                                sumR += ringStems[s][idx + 1] * invW
                                ringStems[s][idx] = 0f
                                ringStems[s][idx + 1] = 0f
                            }
                            ringWeight[slot] = 0f
                            if (b < gotMix) {
                                val oL = mixFlushScratch[b * 2]
                                val oR = mixFlushScratch[b * 2 + 1]
                                val rL = oL - sumL
                                val rR = oR - sumR
                                origEnergy += oL.toDouble() * oL.toDouble() + oR.toDouble() * oR.toDouble()
                                residualEnergy += rL.toDouble() * rL.toDouble() + rR.toDouble() * rR.toDouble()
                            }
                        }
                        cursor += batch
                    }
                    flushedUpTo = flushEnd
                    onProgress(segIdx + 1, segmentStarts.size)
                }
            }
        } finally {
            outs.forEach { runCatching { it.close() } }
        }

        roles.forEach { role ->
            val tmp = tempFiles.getValue(role)
            WavStemIo.writeHeaderToFileEnd(tmp, totalFrames, sampleRate)
            val dst = outputStemFiles.getValue(role)
            if (dst.exists()) dst.delete()
            if (!tmp.renameTo(dst)) tmp.copyTo(dst, overwrite = true).also { tmp.delete() }
        }

        val totalSamples = totalFrames * 2
        val rmsOrig = if (totalSamples > 0) sqrt(origEnergy / totalSamples).toFloat() else 0f
        val rmsRes = if (totalSamples > 0) sqrt(residualEnergy / totalSamples).toFloat() else 0f
        val residualRatio = if (rmsOrig > 1e-6f) rmsRes / rmsOrig else 0f

        val folded = residualRatio > maxResidualRmsRatio
        if (folded) {
            foldResidualToOtherStreaming(mixWavFile, outputStemFiles, totalFrames)
        }

        return StreamingSeparationSummary(
            totalFrames = totalFrames,
            sampleRate = sampleRate,
            rawResidualRmsRatio = residualRatio,
            residualFoldedToOther = folded
        )
    }

    private fun foldResidualToOtherStreaming(
        mixWavFile: File,
        stemFiles: Map<StemRole, File>,
        totalFrames: Int
    ) {
        val otherFile = stemFiles.getValue(StemRole.OTHER)
        val tmpOther = File(otherFile.parentFile, "${otherFile.name}.fold.tmp")
        val batchFrames = 4096
        val mixBuf = FloatArray(batchFrames * 2)
        val stemBufs = roles.associateWith { FloatArray(batchFrames * 2) }
        val bb = ByteBuffer.allocate(batchFrames * 4).order(ByteOrder.LITTLE_ENDIAN)

        RandomAccessFile(mixWavFile, "r").use { mixRaf ->
            val stemRafs = roles.associateWith { RandomAccessFile(stemFiles.getValue(it), "r") }
            try {
                BufferedOutputStream(FileOutputStream(tmpOther), 32_768).use { out ->
                    out.write(WavStemIo.buildHeader(totalFrames, sampleRate))
                    var pos = 0
                    while (pos < totalFrames) {
                        val batch = min(batchFrames, totalFrames - pos)
                        WavStemIo.readFrames(mixRaf, pos, batch, mixBuf)
                        for (role in roles) {
                            WavStemIo.readFrames(stemRafs.getValue(role), pos, batch, stemBufs.getValue(role))
                        }
                        val otherBuf = stemBufs.getValue(StemRole.OTHER)
                        bb.clear()
                        val samples = batch * 2
                        for (i in 0 until samples) {
                            var stemSum = 0f
                            for (role in roles) {
                                stemSum += stemBufs.getValue(role)[i]
                            }
                            val res = mixBuf[i] - stemSum
                            val adjusted = (otherBuf[i] + res).coerceIn(-1f, 1f)
                            bb.putShort((adjusted * 32767f).roundToInt().toShort())
                        }
                        out.write(bb.array(), 0, batch * 4)
                        pos += batch
                    }
                }
            } finally {
                stemRafs.values.forEach { runCatching { it.close() } }
            }
        }
        if (otherFile.exists()) otherFile.delete()
        if (!tmpOther.renameTo(otherFile)) tmpOther.copyTo(otherFile, overwrite = true).also { tmpOther.delete() }
    }
}

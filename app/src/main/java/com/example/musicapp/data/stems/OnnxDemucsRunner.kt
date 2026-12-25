package com.example.musicapp.data.stems

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import com.example.musicapp.audio.stems.DemucsSpectrogram
import com.example.musicapp.audio.stems.StemSegmentRunner
import java.io.Closeable
import java.io.File
import java.nio.FloatBuffer
import kotlin.math.max
import kotlin.math.min

/**
 * ONNX Runtime inference runner matching Rivara's exported external-STFT HT-Demucs contract:
 *   Inputs:  `mix` float32[1, 2, 343980], `spec` float32[1, 4, 2048, 336]
 *   Outputs: `out_spec` float32[1, S, 4, 2048, 336], `out_time` float32[1, S, 2, 343980]
 *
 * Uses XNNPACK (or NNAPI when supported by all ops) and closes native tensors after every segment.
 */
class OnnxDemucsRunner(
    modelFile: File,
    private val expectedStemCount: Int,
    preferNnapi: Boolean = false
) : StemSegmentRunner, Closeable {

    private val env: OrtEnvironment = OrtEnvironment.getEnvironment()
    private val session: OrtSession
    val executionProviderLabel: String

    init {
        require(modelFile.exists()) { "ONNX model missing: ${modelFile.absolutePath}" }
        val threads = max(2, min(4, Runtime.getRuntime().availableProcessors() / 2))
        var chosenEp = "XNNPACK"

        val built = run {
            if (preferNnapi) {
                val attempt = runCatching {
                    val opts = OrtSession.SessionOptions().apply {
                        setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                        setIntraOpNumThreads(threads)
                        addConfigEntry("session.intra_op.allow_spinning", "0")
                        addNnapi()
                    }
                    chosenEp = "NNAPI"
                    env.createSession(modelFile.absolutePath, opts)
                }.getOrNull()
                if (attempt != null) return@run attempt
            }
            chosenEp = "XNNPACK"
            val opts = OrtSession.SessionOptions().apply {
                setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                setCPUArenaAllocator(false)
                setMemoryPatternOptimization(false)
                setIntraOpNumThreads(threads)
                addConfigEntry("session.intra_op.allow_spinning", "0")
                addConfigEntry("session.set_denormal_as_zero", "1")
                runCatching { addXnnpack(mapOf("intra_op_num_threads" to threads.toString())) }
            }
            env.createSession(modelFile.absolutePath, opts)
        }

        session = built
        executionProviderLabel = chosenEp
    }

    override fun separateSegment(
        interleavedStereo: FloatArray,
        frames: Int,
        sampleRate: Int
    ): Array<FloatArray> {
        val segFrames = DemucsSpectrogram.SEGMENT_FRAMES
        val copyFrames = min(frames, segFrames)
        val mixL = FloatArray(segFrames)
        val mixR = FloatArray(segFrames)
        val planarMix = FloatArray(segFrames * 2)
        for (f in 0 until copyFrames) {
            val l = interleavedStereo[f * 2]
            val r = interleavedStereo[f * 2 + 1]
            mixL[f] = l
            mixR[f] = r
            planarMix[f] = l
            planarMix[segFrames + f] = r
        }

        val specInput = DemucsSpectrogram.computeStft(mixL, mixR, copyFrames)
        val mixShape = longArrayOf(1L, 2L, segFrames.toLong())
        val specShape = longArrayOf(1L, 4L, DemucsSpectrogram.SPEC_BINS.toLong(), DemucsSpectrogram.SPEC_FRAMES.toLong())

        val outStems = Array(expectedStemCount) { FloatArray(frames * 2) }

        OnnxTensor.createTensor(env, FloatBuffer.wrap(planarMix), mixShape).use { mixTensor ->
            OnnxTensor.createTensor(env, FloatBuffer.wrap(specInput), specShape).use { specTensor ->
                val inputs = mapOf("mix" to mixTensor, "spec" to specTensor)
                session.run(inputs, setOf("out_spec", "out_time")).use { results ->
                    val specBuf = results.get("out_spec").orElseThrow().let { (it as OnnxTensor).floatBuffer }
                    val timeBuf = results.get("out_time").orElseThrow().let { (it as OnnxTensor).floatBuffer }

                    val stemSpecStride = 4 * DemucsSpectrogram.SPEC_BINS * DemucsSpectrogram.SPEC_FRAMES
                    val oneStemSpec = FloatArray(stemSpecStride)
                    val outL = FloatArray(segFrames)
                    val outR = FloatArray(segFrames)

                    for (s in 0 until expectedStemCount) {
                        outL.fill(0f)
                        outR.fill(0f)
                        specBuf.position(s * stemSpecStride)
                        specBuf.get(oneStemSpec, 0, stemSpecStride)

                        // Accumulate iSTFT frequency branch onto outL / outR
                        DemucsSpectrogram.accumulateIstft(oneStemSpec, 0, outL, outR, segFrames)

                        // Add time branch output
                        val timeBaseL = s * 2 * segFrames
                        val timeBaseR = timeBaseL + segFrames
                        val dst = outStems[s]
                        for (f in 0 until copyFrames) {
                            dst[f * 2] = outL[f] + timeBuf.get(timeBaseL + f)
                            dst[f * 2 + 1] = outR[f] + timeBuf.get(timeBaseR + f)
                        }
                    }
                }
            }
        }
        return outStems
    }

    override fun close() {
        runCatching { session.close() }
    }
}

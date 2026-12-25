package com.example.musicapp.data.stems

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import com.example.musicapp.audio.stems.WavStemIo
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Decodes local audio files (`File`, `file://`, or `content://` URIs) using Android's
 * hardware-accelerated `MediaExtractor` + `MediaCodec` and resamples cleanly to
 * [targetSampleRate] stereo interleaved float PCM or a streamed 16-bit WAV file (<1 MB RAM).
 */
object AudioPcmDecoder {
    data class DecodedAudio(
        val interleavedStereo: FloatArray,
        val frames: Int,
        val sampleRate: Int
    )

    fun decodeToStereoFloat(file: File, targetSampleRate: Int = 44_100): DecodedAudio {
        require(file.exists() && file.length() > 0L) { "Audio file missing: ${file.name}" }
        val extractor = MediaExtractor()
        extractor.setDataSource(file.absolutePath)
        return decodeFromExtractorToFloat(extractor, file.name, targetSampleRate)
    }

    fun decodeToStereoFloat(context: Context, uri: Uri, targetSampleRate: Int = 44_100): DecodedAudio {
        if (uri.scheme == "file") {
            val path = uri.path.orEmpty()
            if (path.isNotBlank()) return decodeToStereoFloat(File(path), targetSampleRate)
        }
        val extractor = MediaExtractor()
        extractor.setDataSource(context, uri, null)
        return decodeFromExtractorToFloat(extractor, uri.lastPathSegment ?: uri.toString(), targetSampleRate)
    }

    /**
     * Streams decoded audio directly to a 16-bit stereo WAV file at [targetSampleRate], avoiding
     * full-track in-memory PCM allocations (~0.5 MB heap regardless of song duration).
     */
    fun decodeToStereoWavFile(
        context: Context,
        uri: Uri,
        outWavFile: File,
        targetSampleRate: Int = 44_100
    ): Int {
        val extractor = MediaExtractor()
        if (uri.scheme == "file") {
            val path = uri.path.orEmpty()
            require(path.isNotBlank() && File(path).exists()) { "Audio file missing: $uri" }
            extractor.setDataSource(path)
        } else {
            extractor.setDataSource(context, uri, null)
        }

        outWavFile.parentFile?.mkdirs()
        var srcSampleRate = targetSampleRate
        var outFrames = 0
        var prevL = 0f
        var prevR = 0f
        var hasPrev = false
        var srcPhase = 0.0
        val outBytes = ByteArray(16_384)
        val bb = ByteBuffer.wrap(outBytes).order(ByteOrder.LITTLE_ENDIAN)

        BufferedOutputStream(FileOutputStream(outWavFile), 32_768).use { out ->
            out.write(WavStemIo.buildHeader(0, targetSampleRate))

            fun emitSample(l: Float, r: Float) {
                if (bb.remaining() < 4) {
                    out.write(outBytes, 0, bb.position())
                    bb.clear()
                }
                bb.putShort((l.coerceIn(-1f, 1f) * 32767f).roundToInt().toShort())
                bb.putShort((r.coerceIn(-1f, 1f) * 32767f).roundToInt().toShort())
                outFrames++
            }

            streamDecodedChunks(
                extractor = extractor,
                sourceLabel = uri.lastPathSegment ?: uri.toString(),
                defaultSampleRate = targetSampleRate,
                onFormat = { sr -> srcSampleRate = sr }
            ) { chunk ->
                val chunkFrames = chunk.size / 2
                if (chunkFrames <= 0) return@streamDecodedChunks
                if (srcSampleRate == targetSampleRate) {
                    for (f in 0 until chunkFrames) {
                        emitSample(chunk[f * 2], chunk[f * 2 + 1])
                    }
                } else {
                    val ratio = srcSampleRate.toDouble() / targetSampleRate
                    while (srcPhase < chunkFrames - 1) {
                        if (srcPhase < 0.0 && hasPrev) {
                            val frac = (srcPhase + 1.0).toFloat()
                            val l = prevL + (chunk[0] - prevL) * frac
                            val r = prevR + (chunk[1] - prevR) * frac
                            emitSample(l, r)
                        } else {
                            val i0 = srcPhase.toInt().coerceIn(0, chunkFrames - 1)
                            val i1 = min(chunkFrames - 1, i0 + 1)
                            val frac = (srcPhase - i0).toFloat().coerceIn(0f, 1f)
                            val l = chunk[i0 * 2] + (chunk[i1 * 2] - chunk[i0 * 2]) * frac
                            val r = chunk[i0 * 2 + 1] + (chunk[i1 * 2 + 1] - chunk[i0 * 2 + 1]) * frac
                            emitSample(l, r)
                        }
                        srcPhase += ratio
                    }
                    prevL = chunk[(chunkFrames - 1) * 2]
                    prevR = chunk[(chunkFrames - 1) * 2 + 1]
                    hasPrev = true
                    srcPhase -= chunkFrames
                }
            }

            if (hasPrev && srcSampleRate != targetSampleRate && outFrames == 0) {
                emitSample(prevL, prevR)
            }
            if (bb.position() > 0) {
                out.write(outBytes, 0, bb.position())
            }
        }
        WavStemIo.writeHeaderToFileEnd(outWavFile, outFrames, targetSampleRate)
        return outFrames
    }

    private fun decodeFromExtractorToFloat(
        extractor: MediaExtractor,
        sourceLabel: String,
        targetSampleRate: Int
    ): DecodedAudio {
        var srcSampleRate = targetSampleRate
        val rawFloatChunks = mutableListOf<FloatArray>()
        var totalSrcFrames = 0
        streamDecodedChunks(
            extractor = extractor,
            sourceLabel = sourceLabel,
            defaultSampleRate = targetSampleRate,
            onFormat = { sr -> srcSampleRate = sr }
        ) { chunk ->
            rawFloatChunks += chunk
            totalSrcFrames += chunk.size / 2
        }

        val combined = FloatArray(totalSrcFrames * 2)
        var pos = 0
        for (chunk in rawFloatChunks) {
            System.arraycopy(chunk, 0, combined, pos, chunk.size)
            pos += chunk.size
        }
        rawFloatChunks.clear()

        if (srcSampleRate == targetSampleRate || totalSrcFrames <= 1) {
            return DecodedAudio(combined, totalSrcFrames, srcSampleRate)
        }

        val outFrames = ((totalSrcFrames.toDouble() * targetSampleRate) / srcSampleRate).toInt().coerceAtLeast(1)
        val resampled = FloatArray(outFrames * 2)
        val step = (totalSrcFrames - 1).toDouble() / maxOf(1, outFrames - 1)
        for (f in 0 until outFrames) {
            val srcPos = f * step
            val i0 = srcPos.toInt().coerceIn(0, totalSrcFrames - 1)
            val i1 = min(totalSrcFrames - 1, i0 + 1)
            val frac = (srcPos - i0).toFloat()
            val idx0 = i0 * 2
            val idx1 = i1 * 2
            resampled[f * 2] = combined[idx0] + (combined[idx1] - combined[idx0]) * frac
            resampled[f * 2 + 1] = combined[idx0 + 1] + (combined[idx1 + 1] - combined[idx0 + 1]) * frac
        }
        return DecodedAudio(resampled, outFrames, targetSampleRate)
    }

    private fun streamDecodedChunks(
        extractor: MediaExtractor,
        sourceLabel: String,
        defaultSampleRate: Int,
        onFormat: (sampleRate: Int) -> Unit,
        onChunk: (FloatArray) -> Unit
    ) {
        var trackIdx = -1
        var format: MediaFormat? = null
        var mime = ""
        for (i in 0 until extractor.trackCount) {
            val f = extractor.getTrackFormat(i)
            val m = f.getString(MediaFormat.KEY_MIME).orEmpty()
            if (m.startsWith("audio/")) {
                trackIdx = i
                format = f
                mime = m
                break
            }
        }
        if (trackIdx < 0 || format == null) {
            runCatching { extractor.release() }
            throw IllegalArgumentException("No audio track found in $sourceLabel")
        }
        extractor.selectTrack(trackIdx)

        var srcSampleRate = format.getIntegerOrDefault(MediaFormat.KEY_SAMPLE_RATE, defaultSampleRate)
        var srcChannels = format.getIntegerOrDefault(MediaFormat.KEY_CHANNEL_COUNT, 2).coerceIn(1, 2)
        var pcmEncoding = AudioFormat.ENCODING_PCM_16BIT
        onFormat(srcSampleRate)

        val codec = MediaCodec.createDecoderByType(mime)
        try {
            codec.configure(format, null, null, 0)
            codec.start()

            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            val timeoutUs = 10_000L

            while (!outputDone) {
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(timeoutUs)
                    if (inIdx >= 0) {
                        val inBuf = codec.getInputBuffer(inIdx)
                        if (inBuf != null) {
                            val sampleSize = extractor.readSampleData(inBuf, 0)
                            if (sampleSize < 0) {
                                codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                codec.queueInputBuffer(inIdx, 0, sampleSize, extractor.sampleTime, 0)
                                extractor.advance()
                            }
                        }
                    }
                }

                val outIdx = codec.dequeueOutputBuffer(info, timeoutUs)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val outFmt = codec.outputFormat
                        srcSampleRate = outFmt.getIntegerOrDefault(MediaFormat.KEY_SAMPLE_RATE, srcSampleRate)
                        srcChannels = outFmt.getIntegerOrDefault(MediaFormat.KEY_CHANNEL_COUNT, srcChannels).coerceIn(1, 2)
                        pcmEncoding = outFmt.getIntegerOrDefault(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                        onFormat(srcSampleRate)
                    }
                    outIdx >= 0 -> {
                        if (info.size > 0) {
                            val outBuf = codec.getOutputBuffer(outIdx)
                            if (outBuf != null) {
                                outBuf.position(info.offset)
                                outBuf.limit(info.offset + info.size)
                                onChunk(decodeBufferToStereoFloats(outBuf, pcmEncoding, srcChannels))
                            }
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            outputDone = true
                        }
                    }
                }
            }
        } finally {
            runCatching { codec.stop() }
            runCatching { codec.release() }
            runCatching { extractor.release() }
        }
    }

    private fun decodeBufferToStereoFloats(buf: ByteBuffer, encoding: Int, channels: Int): FloatArray {
        val ordered = buf.slice().order(ByteOrder.LITTLE_ENDIAN)
        return when (encoding) {
            AudioFormat.ENCODING_PCM_FLOAT -> {
                val fb = ordered.asFloatBuffer()
                val n = fb.remaining()
                val frames = n / channels
                val out = FloatArray(frames * 2)
                for (f in 0 until frames) {
                    val l = fb.get()
                    val r = if (channels == 2) fb.get() else l
                    out[f * 2] = l
                    out[f * 2 + 1] = r
                }
                out
            }
            else -> {
                val sb = ordered.asShortBuffer()
                val n = sb.remaining()
                val frames = n / channels
                val out = FloatArray(frames * 2)
                for (f in 0 until frames) {
                    val l = sb.get() / 32768f
                    val r = if (channels == 2) sb.get() / 32768f else l
                    out[f * 2] = l
                    out[f * 2 + 1] = r
                }
                out
            }
        }
    }

    private fun MediaFormat.getIntegerOrDefault(key: String, default: Int): Int =
        if (containsKey(key)) getInteger(key) else default
}

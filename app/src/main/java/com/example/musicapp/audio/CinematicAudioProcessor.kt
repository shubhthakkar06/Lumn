package com.example.musicapp.audio

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Live signal path telemetry reported by [CinematicAudioProcessor]. */
data class AudioSignalInfo(
    val sampleRateHz: Int = 48000,
    val bitsPerSample: Int = 32,
    val isFloat: Boolean = true,
    val channels: Int = 2
) {
    val label: String
        get() {
            val depth = if (isFloat) "32-bit Float" else "$bitsPerSample-bit"
            val khz = if (sampleRateHz % 1000 == 0) "${sampleRateHz / 1000} kHz" else String.format("%.1f kHz", sampleRateHz / 1000f)
            return "$depth • $khz"
        }
}

/**
 * Runs [CinematicDsp] inside ExoPlayer's audio pipeline. Accepts mono or stereo 16-bit, 24-bit,
 * 32-bit integer, or 32-bit floating-point PCM and outputs stereo in full precision (spreads
 * mono cleanly so stereo processing works on podcasts and mono masters).
 */
@UnstableApi
class CinematicAudioProcessor(
    private val onFormatChanged: ((AudioSignalInfo) -> Unit)? = null,
    private val onSpatialTelemetry: ((SpatialStageSnapshot) -> Unit)? = null
) : BaseAudioProcessor() {
    private var dsp: CinematicDsp? = null
    private var inChannels = 2
    private var encoding = C.ENCODING_PCM_16BIT
    private var scratch = FloatArray(0)

    @Volatile
    private var params: DspParams = DspParams.BYPASS
    @Volatile
    private var currentTrackKey: String = ""

    fun setParams(p: DspParams) {
        params = p
        dsp?.setParams(p)
    }

    fun setTrackKey(trackKey: String) {
        if (trackKey != currentTrackKey) {
            currentTrackKey = trackKey
            dsp?.setTrackSeed(trackKey)
        }
    }

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        val bytes = bytesPerSample(inputAudioFormat.encoding) ?: return AudioProcessor.AudioFormat.NOT_SET
        if (inputAudioFormat.channelCount !in 1..2) return AudioProcessor.AudioFormat.NOT_SET
        inChannels = inputAudioFormat.channelCount
        encoding = inputAudioFormat.encoding
        val engine = dsp?.takeIf { it.sampleRate == inputAudioFormat.sampleRate }
            ?: CinematicDsp(inputAudioFormat.sampleRate, onSpatialTelemetry).also {
                if (currentTrackKey.isNotEmpty()) it.setTrackSeed(currentTrackKey)
            }
        engine.setParams(params)
        dsp = engine
        onFormatChanged?.invoke(
            AudioSignalInfo(
                sampleRateHz = inputAudioFormat.sampleRate,
                bitsPerSample = bytes * 8,
                isFloat = encoding == C.ENCODING_PCM_FLOAT,
                channels = inChannels
            )
        )
        return AudioProcessor.AudioFormat(inputAudioFormat.sampleRate, 2, encoding)
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val engine = dsp ?: return
        val bytesPerSample = bytesPerSample(encoding) ?: return
        val frames = inputBuffer.remaining() / (bytesPerSample * inChannels)
        if (frames == 0) return
        if (scratch.size < frames * 2) scratch = FloatArray(frames * 2)
        val src = inputBuffer.order(ByteOrder.nativeOrder())
        var i = 0
        for (f in 0 until frames) {
            val l = readSample(src, encoding)
            val r = if (inChannels == 2) readSample(src, encoding) else l
            scratch[i] = l
            scratch[i + 1] = r
            i += 2
        }
        engine.process(scratch, frames)
        val out = replaceOutputBuffer(frames * 2 * bytesPerSample)
        for (s in 0 until frames * 2) {
            writeSample(out, encoding, scratch[s])
        }
        out.flip()
    }

    private fun bytesPerSample(enc: Int): Int? = when (enc) {
        C.ENCODING_PCM_16BIT -> 2
        C.ENCODING_PCM_24BIT -> 3
        C.ENCODING_PCM_32BIT, C.ENCODING_PCM_FLOAT -> 4
        else -> null
    }

    private fun readSample(buffer: ByteBuffer, enc: Int): Float = when (enc) {
        C.ENCODING_PCM_FLOAT -> buffer.float
        C.ENCODING_PCM_32BIT -> buffer.int / 2147483648f
        C.ENCODING_PCM_24BIT -> {
            val b0 = buffer.get().toInt() and 0xFF
            val b1 = buffer.get().toInt() and 0xFF
            val b2 = buffer.get().toInt()
            val sample24 = (b2 shl 16) or (b1 shl 8) or b0
            sample24 / 8388608f
        }
        else -> buffer.short / 32768f
    }

    private fun writeSample(out: ByteBuffer, enc: Int, sample: Float) {
        when (enc) {
            C.ENCODING_PCM_FLOAT -> out.putFloat(sample)
            C.ENCODING_PCM_32BIT -> out.putInt((sample.coerceIn(-1f, 1f) * 2147483647.0).toInt())
            C.ENCODING_PCM_24BIT -> {
                val v = (sample.coerceIn(-1f, 1f) * 8388607f).toInt()
                out.put((v and 0xFF).toByte())
                out.put(((v shr 8) and 0xFF).toByte())
                out.put(((v shr 16) and 0xFF).toByte())
            }
            else -> out.putShort((sample.coerceIn(-1f, 1f) * 32767f).toInt().toShort())
        }
    }

    override fun onFlush() {
        dsp?.reset()
    }

    override fun onReset() {
        dsp = null
        scratch = FloatArray(0)
    }
}

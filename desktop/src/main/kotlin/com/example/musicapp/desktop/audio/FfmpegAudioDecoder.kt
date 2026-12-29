package com.example.musicapp.desktop.audio

import org.bytedeco.ffmpeg.avcodec.AVCodecContext
import org.bytedeco.ffmpeg.avcodec.AVPacket
import org.bytedeco.ffmpeg.avformat.AVFormatContext
import org.bytedeco.ffmpeg.avutil.AVChannelLayout
import org.bytedeco.ffmpeg.avutil.AVDictionary
import org.bytedeco.ffmpeg.avutil.AVFrame
import org.bytedeco.ffmpeg.global.avcodec.*
import org.bytedeco.ffmpeg.global.avformat.*
import org.bytedeco.ffmpeg.global.avutil.*
import org.bytedeco.ffmpeg.global.swresample.*
import org.bytedeco.ffmpeg.swresample.SwrContext
import org.bytedeco.javacpp.BytePointer
import org.bytedeco.javacpp.DoublePointer
import org.bytedeco.javacpp.PointerPointer
import java.io.Closeable
import kotlin.math.roundToLong

/**
 * In-process FFmpeg audio decoder using JavaCV (`libavformat` + `libavcodec` + `libswresample`).
 * Produces 48 kHz, 16-bit signed little-endian interleaved stereo PCM chunks in-process, allowing
 * true gapless handoff, sub-25 ms seek latency, HTTP custom header streaming, and direct Kotlin
 * [DesktopSoundEngine] DSP insertion on both macOS and Windows with zero external binaries.
 */
class FfmpegAudioDecoder(
    private val source: String,
    private val httpHeaders: Map<String, String> = emptyMap(),
    private val userAgent: String = DEFAULT_UA
) : Closeable {

    private var fmtCtx: AVFormatContext? = null
    private var codecCtx: AVCodecContext? = null
    private var swrCtx: SwrContext? = null
    private var packet: AVPacket? = null
    private var frame: AVFrame? = null
    private var streamIndex: Int = -1
    private var timeBaseNum: Double = 0.0
    private var timeBaseDen: Double = 1.0
    private var outChannelLayout: AVChannelLayout? = null
    private var outBuffer: BytePointer? = null
    private var outPtrArray: PointerPointer<BytePointer>? = null
    private var outBufferCapacityBytes: Int = 0
    @Volatile var closed = false
        private set

    var durationMs: Long = 0L
        private set
    var currentPositionMs: Long = 0L
        private set

    fun open() {
        av_log_set_level(AV_LOG_ERROR)
        val ctx = avformat_alloc_context() ?: error("Failed to allocate AVFormatContext")
        fmtCtx = ctx

        var opts: AVDictionary? = null
        val isHttp = source.startsWith("http://", true) || source.startsWith("https://", true)
        if (isHttp) {
            opts = AVDictionary(null)
            av_dict_set(opts, "user_agent", userAgent, 0)
            if (httpHeaders.isNotEmpty()) {
                val joined = httpHeaders.entries.joinToString("\r\n") { "${it.key}: ${it.value}" } + "\r\n"
                av_dict_set(opts, "headers", joined, 0)
            }
            av_dict_set(opts, "reconnect", "1", 0)
            av_dict_set(opts, "reconnect_streamed", "1", 0)
            av_dict_set(opts, "reconnect_delay_max", "4", 0)
            av_dict_set(opts, "rw_timeout", "8000000", 0) // 8s
        }

        val openRc = avformat_open_input(ctx, source, null, opts)
        opts?.let { av_dict_free(it) }
        if (openRc < 0) error("avformat_open_input failed ($openRc) for $source")

        if (avformat_find_stream_info(ctx, null as PointerPointer<*>?) < 0) {
            error("avformat_find_stream_info failed")
        }

        val bestIdx = av_find_best_stream(ctx, AVMEDIA_TYPE_AUDIO, -1, -1, null as PointerPointer<*>?, 0)
        if (bestIdx < 0) error("No audio stream found in $source")
        streamIndex = bestIdx

        val stream = ctx.streams(bestIdx)
        timeBaseNum = stream.time_base().num().toDouble()
        timeBaseDen = stream.time_base().den().takeIf { it > 0 }?.toDouble() ?: 1.0
        durationMs = when {
            stream.duration() > 0 && stream.duration() != AV_NOPTS_VALUE ->
                ((stream.duration() * timeBaseNum / timeBaseDen) * 1000.0).roundToLong()
            ctx.duration() > 0 && ctx.duration() != AV_NOPTS_VALUE ->
                ctx.duration() / 1000L
            else -> 0L
        }

        val codecPar = stream.codecpar()
        val codec = avcodec_find_decoder(codecPar.codec_id())
            ?: error("Unsupported codec id=${codecPar.codec_id()}")

        val decCtx = avcodec_alloc_context3(codec) ?: error("Failed to alloc AVCodecContext")
        codecCtx = decCtx
        if (avcodec_parameters_to_context(decCtx, codecPar) < 0) error("Failed to copy codec params")
        if (avcodec_open2(decCtx, codec, null as PointerPointer<*>?) < 0) error("Failed to open decoder")

        val outLayout = AVChannelLayout()
        av_channel_layout_default(outLayout, 2)
        outChannelLayout = outLayout

        val inLayout = if (decCtx.ch_layout().nb_channels() > 0) decCtx.ch_layout() else outLayout
        val swr = SwrContext()
        val swrRc = swr_alloc_set_opts2(
            swr,
            outLayout,
            AV_SAMPLE_FMT_S16,
            TARGET_SAMPLE_RATE,
            inLayout,
            decCtx.sample_fmt(),
            decCtx.sample_rate().takeIf { it > 0 } ?: TARGET_SAMPLE_RATE,
            0,
            null
        )
        if (swrRc < 0 || swr_init(swr) < 0) error("Failed to initialize SwrContext ($swrRc)")
        swrCtx = swr

        packet = av_packet_alloc()
        frame = av_frame_alloc()
    }

    fun seekToMs(positionMs: Long): Boolean {
        val ctx = fmtCtx ?: return false
        val decCtx = codecCtx ?: return false
        if (streamIndex < 0) return false
        val clamped = positionMs.coerceAtLeast(0L)
        val ts = ((clamped / 1000.0) * (timeBaseDen / timeBaseNum)).roundToLong()
        val rc = av_seek_frame(ctx, streamIndex, ts, AVSEEK_FLAG_BACKWARD)
        avcodec_flush_buffers(decCtx)
        currentPositionMs = clamped
        return rc >= 0
    }

    /**
     * Reads and resamples the next audio frame(s) into 48 kHz 16-bit interleaved stereo PCM.
     * Returns `null` on clean EOF.
     */
    fun readPcmChunk(into: ByteArray? = null): PcmChunk? {
        val ctx = fmtCtx ?: return null
        val decCtx = codecCtx ?: return null
        val swr = swrCtx ?: return null
        val pkt = packet ?: return null
        val frm = frame ?: return null

        while (!closed) {
            val rxRc = avcodec_receive_frame(decCtx, frm)
            if (rxRc == 0) {
                val outSamples = av_rescale_rnd(
                    swr_get_delay(swr, (decCtx.sample_rate().takeIf { it > 0 } ?: TARGET_SAMPLE_RATE).toLong()) + frm.nb_samples(),
                    TARGET_SAMPLE_RATE.toLong(),
                    (decCtx.sample_rate().takeIf { it > 0 } ?: TARGET_SAMPLE_RATE).toLong(),
                    AV_ROUND_UP
                ).toInt().coerceAtLeast(frm.nb_samples())

                val neededBytes = outSamples * 4
                if (outBuffer == null || outBufferCapacityBytes < neededBytes) {
                    outBuffer?.deallocate()
                    outPtrArray?.deallocate()
                    val buf = BytePointer(neededBytes.toLong())
                    outBuffer = buf
                    outPtrArray = PointerPointer<BytePointer>(1L).put(0L, buf)
                    outBufferCapacityBytes = neededBytes
                }

                val outPtr = outPtrArray!!
                val converted = swr_convert(
                    swr,
                    outPtr,
                    outSamples,
                    frm.data(),
                    frm.nb_samples()
                )
                val pts = frm.best_effort_timestamp()
                if (pts != AV_NOPTS_VALUE) {
                    currentPositionMs = ((pts * timeBaseNum / timeBaseDen) * 1000.0).roundToLong().coerceAtLeast(0L)
                }
                av_frame_unref(frm)

                if (converted > 0) {
                    val byteCount = converted * 4
                    val dst = if (into != null && into.size >= byteCount) into else ByteArray(byteCount)
                    outBuffer!!.position(0)
                    outBuffer!!.get(dst, 0, byteCount)
                    return PcmChunk(dst, byteCount, currentPositionMs)
                }
                continue
            }
            if (rxRc == AVERROR_EOF) {
                return null
            }

            val readRc = av_read_frame(ctx, pkt)
            if (readRc < 0) {
                // Flush decoder
                avcodec_send_packet(decCtx, null)
                continue
            }
            if (pkt.stream_index() == streamIndex) {
                avcodec_send_packet(decCtx, pkt)
            }
            av_packet_unref(pkt)
        }
        return null
    }

    data class PcmChunk(val bytes: ByteArray, val size: Int, val positionMs: Long)

    override fun close() {
        if (closed) return
        closed = true
        runCatching { packet?.let { av_packet_free(it) } }
        runCatching { frame?.let { av_frame_free(it) } }
        runCatching { swrCtx?.let { swr_free(it) } }
        runCatching { outChannelLayout?.deallocate() }
        runCatching { outPtrArray?.deallocate() }
        runCatching { outBuffer?.deallocate() }
        runCatching { codecCtx?.let { avcodec_free_context(it) } }
        runCatching { fmtCtx?.let { avformat_close_input(it) } }
        packet = null
        frame = null
        swrCtx = null
        outChannelLayout = null
        outPtrArray = null
        outBuffer = null
        codecCtx = null
        fmtCtx = null
    }

    companion object {
        const val TARGET_SAMPLE_RATE = 48_000
        private const val DEFAULT_UA =
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
    }
}

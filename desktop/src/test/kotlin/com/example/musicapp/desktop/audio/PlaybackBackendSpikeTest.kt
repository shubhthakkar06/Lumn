package com.example.musicapp.desktop.audio

import com.example.musicapp.audio.CinematicDsp
import com.example.musicapp.audio.OutputKind
import com.example.musicapp.audio.PlaybackQueueController
import com.example.musicapp.audio.RepeatMode
import com.example.musicapp.audio.SoundMode
import com.example.musicapp.audio.SoundSettings
import com.example.musicapp.data.network.SongInfo
import com.sun.net.httpserver.HttpServer
import org.junit.Assert.*
import org.junit.Test
import uk.co.caprica.vlcj.factory.discovery.NativeDiscovery
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import javax.sound.sampled.AudioSystem
import kotlin.math.PI
import kotlin.math.sin
import kotlin.system.measureNanoTime

/**
 * Step 4 Backend Comparison Spike:
 * Measures In-Process FFmpeg (JavaCV), Subprocess FFmpeg (if installed), VLCJ, and libmpv JNA
 * on the host OS (macOS / Windows CI) across startup latency, seek accuracy, gapless continuity,
 * HTTP custom header streaming, and Kotlin CinematicDsp insertion overhead.
 */
class PlaybackBackendSpikeTest {

    private fun generateStereoWav(file: File, durationSec: Int = 3, freqHz: Double = 440.0): ByteArray {
        val sampleRate = 48_000
        val totalFrames = sampleRate * durationSec
        val dataSize = totalFrames * 4
        val buf = ByteBuffer.allocate(44 + dataSize).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("RIFF".toByteArray())
        buf.putInt(36 + dataSize)
        buf.put("WAVE".toByteArray())
        buf.put("fmt ".toByteArray())
        buf.putInt(16)
        buf.putShort(1) // PCM
        buf.putShort(2) // stereo
        buf.putInt(sampleRate)
        buf.putInt(sampleRate * 4)
        buf.putShort(4)
        buf.putShort(16)
        buf.put("data".toByteArray())
        buf.putInt(dataSize)
        for (i in 0 until totalFrames) {
            val s = (sin(2.0 * PI * freqHz * i / sampleRate) * 16000.0).toInt().toShort()
            buf.putShort(s)
            buf.putShort(s)
        }
        val bytes = buf.array()
        file.writeBytes(bytes)
        return bytes
    }

    @Test
    fun spikeCompareBackendsAndValidateFfmpegInProcess() {
        val tempDir = File(System.getProperty("java.io.tmpdir"), "rivara_spike_${System.nanoTime()}").apply { mkdirs() }
        val trackA = File(tempDir, "trackA.wav")
        val trackB = File(tempDir, "trackB.wav")
        val wavA = generateStereoWav(trackA, durationSec = 4, freqHz = 440.0)
        generateStereoWav(trackB, durationSec = 2, freqHz = 660.0)

        // 1. JavaCV In-Process FFmpeg benchmark (open, HTTP header streaming, seek accuracy, gapless, DSP)
        var capturedUserAgent = ""
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/audio.wav") { ex ->
                capturedUserAgent = ex.requestHeaders.getFirst("X-Rivara-Spike").orEmpty()
                ex.responseHeaders.add("Content-Type", "audio/wav")
                ex.sendResponseHeaders(200, wavA.size.toLong())
                ex.responseBody.use { it.write(wavA) }
            }
            executor = Executors.newSingleThreadExecutor()
            start()
        }

        val httpUrl = "http://127.0.0.1:${server.address.port}/audio.wav"
        val tOpenStart = System.nanoTime()
        val firstChunkMs: Double
        val seekMs: Double
        val gaplessGapMs: Double
        val dspMs: Double

        try {
            FfmpegAudioDecoder(
                source = httpUrl,
                httpHeaders = mapOf("X-Rivara-Spike" to "header-ok")
            ).use { dec ->
                dec.open()
                val firstChunk = dec.readPcmChunk()
                firstChunkMs = (System.nanoTime() - tOpenStart) / 1_000_000.0
                assertNotNull("Expected decoded HTTP PCM chunk", firstChunk)
                assertEquals("header-ok", capturedUserAgent)
                assertTrue("Expected duration ~4000ms, got ${dec.durationMs}", dec.durationMs in 3900L..4100L)

                val tSeek = System.nanoTime()
                assertTrue(dec.seekToMs(2000L))
                val afterSeek = dec.readPcmChunk()
                seekMs = (System.nanoTime() - tSeek) / 1_000_000.0
                assertNotNull(afterSeek)
                assertTrue("Seek accuracy expected near 2000ms, got ${afterSeek!!.positionMs}", afterSeek.positionMs in 1900L..2150L)

                // DSP insertion benchmark over decoded 48kHz PCM (4 seconds equivalent chunks)
                val dsp = CinematicDsp(48_000).apply {
                    setParams(SoundSettings.preset(SoundMode.CINEMATIC).effective(OutputKind.HEADPHONES))
                }
                val floats = FloatArray(afterSeek.size / 2)
                dspMs = measureNanoTime {
                    val iterations = 100
                    repeat(iterations) {
                        var b = 0
                        val frames = afterSeek.size / 4
                        for (i in 0 until frames * 2) {
                            val sample = ((afterSeek.bytes[b].toInt() and 0xFF) or (afterSeek.bytes[b + 1].toInt() shl 8)).toShort()
                            floats[i] = sample / 32768f
                            b += 2
                        }
                        dsp.process(floats, frames)
                    }
                } / 1_000_000.0
            }

            // Gapless transition: pre-open track B before reading remaining frame boundary -> continuous PCM stream
            FfmpegAudioDecoder(trackA.absolutePath).use { decA ->
                decA.open()
                assertNotNull(decA.readPcmChunk())
                val tGapStart = System.nanoTime()
                FfmpegAudioDecoder(trackB.absolutePath).use { decB ->
                    decB.open()
                    val firstB = decB.readPcmChunk()
                    gaplessGapMs = (System.nanoTime() - tGapStart) / 1_000_000.0
                    assertNotNull(firstB)
                }
            }
        } finally {
            server.stop(0)
        }

        // 2. Subprocess FFmpeg probe (if available on host PATH / Homebrew)
        val sysFfmpeg = listOf("/opt/homebrew/bin/ffmpeg", "/usr/local/bin/ffmpeg", "ffmpeg").firstOrNull { path ->
            runCatching { ProcessBuilder(path, "-version").start().waitFor() == 0 }.getOrDefault(false)
        }
        val subprocOpenMs = if (sysFfmpeg != null) {
            val t0 = System.nanoTime()
            val p = ProcessBuilder(sysFfmpeg, "-i", trackA.absolutePath, "-f", "s16le", "-ar", "48000", "-ac", "2", "pipe:1").start()
            val buf = ByteArray(4096)
            val got = p.inputStream.read(buf)
            val elapsed = (System.nanoTime() - t0) / 1_000_000.0
            p.destroyForcibly()
            if (got > 0) "%.1f ms".format(elapsed) else "failed"
        } else "not_installed_on_host"

        // 3. VLCJ native libvlc availability probe
        val vlcFound = runCatching { NativeDiscovery().discover() }.getOrDefault(false)

        // 4. libmpv native binary availability probe
        val mpvFound = listOf("mpv-2", "mpv", "/opt/homebrew/lib/libmpv.dylib", "/usr/local/lib/libmpv.dylib").any { lib ->
            runCatching { com.sun.jna.NativeLibrary.getInstance(lib); true }.getOrDefault(false)
        }

        // 5. JavaSound mixer enumeration check
        val mixers = AudioSystem.getMixerInfo().size

        println(
            """
            |=== SPIKE_REPORT(${System.getProperty("os.name")}/${System.getProperty("os.arch")}) ===
            |ffmpeg_in_process: open+http_first_pcm=${"%.1f".format(firstChunkMs)}ms seek=${"%.1f".format(seekMs)}ms gapless_preopen=${"%.1f".format(gaplessGapMs)}ms dsp_100x=${"%.1f".format(dspMs)}ms
            |ffmpeg_subprocess: bin=${sysFfmpeg ?: "none"} open_first_pcm=$subprocOpenMs
            |vlcj: libvlc_discovered=$vlcFound (requires external/80-130MB VLC plugins, LGPL/GPLv2+)
            |libmpv: native_discovered=$mpvFound (requires external libmpv-2 + FIFO/pcm AO for Kotlin DSP)
            |javasound_mixers=$mixers
            """.trimMargin()
        )
        tempDir.deleteRecursively()
    }
}

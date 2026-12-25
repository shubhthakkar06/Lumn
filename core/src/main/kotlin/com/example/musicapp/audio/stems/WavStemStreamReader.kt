package com.example.musicapp.audio.stems

import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.min

/**
 * Low-memory, O(1)-seek streaming reader for a set of sample-aligned stereo 16-bit PCM WAV stems.
 *
 * Keeps heap usage < 256 KB per playing track while supporting sample-accurate seek, pause, skip,
 * gapless transition, and sample-rate resampling (`stemSampleRate -> targetSampleRate`).
 */
class WavStemStreamReader(
    stemFiles: Map<StemRole, File>,
    private val targetSampleRate: Int
) : Closeable {
    private class StemHandle(
        val role: StemRole,
        val raf: RandomAccessFile,
        val sampleRate: Int,
        val totalFrames: Long,
        val dataOffset: Long
    ) : Closeable {
        var readBuffer = ByteArray(16_384)
        var stemBuf = FloatArray(0)
        var bufStartStemFrame = -1L
        var bufFrameCount = 0

        fun ensurePage(stemFrame: Long) {
            if (stemFrame in bufStartStemFrame until (bufStartStemFrame + bufFrameCount)) return
            val pageFrames = 4096
            val start = stemFrame.coerceIn(0L, totalFrames)
            val avail = min(pageFrames.toLong(), (totalFrames - start).coerceAtLeast(0L)).toInt()
            if (avail == 0) {
                bufStartStemFrame = start
                bufFrameCount = 0
                return
            }
            val needBytes = avail * 4
            if (readBuffer.size < needBytes) readBuffer = ByteArray(needBytes)
            if (stemBuf.size < avail * 2) stemBuf = FloatArray(avail * 2)
            raf.seek(dataOffset + start * 4L)
            var got = 0
            while (got < needBytes) {
                val r = raf.read(readBuffer, got, needBytes - got)
                if (r <= 0) break
                got += r
            }
            val gotFrames = got / 4
            val bb = ByteBuffer.wrap(readBuffer, 0, gotFrames * 4).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until gotFrames * 2) {
                stemBuf[i] = bb.short / 32768f
            }
            bufStartStemFrame = start
            bufFrameCount = gotFrames
        }

        fun readSamplePair(stemPos: Double, out: FloatArray, outIdx: Int) {
            val f0 = stemPos.toLong()
            if (f0 < 0L || f0 >= totalFrames) {
                out[outIdx] = 0f; out[outIdx + 1] = 0f
                return
            }
            ensurePage(f0)
            val rel0 = (f0 - bufStartStemFrame).toInt()
            if (rel0 < 0 || rel0 >= bufFrameCount) {
                out[outIdx] = 0f; out[outIdx + 1] = 0f
                return
            }
            val frac = (stemPos - f0).toFloat()
            val l0 = stemBuf[rel0 * 2]
            val r0 = stemBuf[rel0 * 2 + 1]
            if (frac < 1e-4f || rel0 + 1 >= bufFrameCount) {
                out[outIdx] = l0
                out[outIdx + 1] = r0
            } else {
                val l1 = stemBuf[(rel0 + 1) * 2]
                val r1 = stemBuf[(rel0 + 1) * 2 + 1]
                out[outIdx] = l0 + (l1 - l0) * frac
                out[outIdx + 1] = r0 + (r1 - r0) * frac
            }
        }

        override fun close() {
            raf.close()
        }
    }

    private val handles: Map<StemRole, StemHandle>
    val stemSampleRate: Int
    val totalTargetFrames: Long

    init {
        val map = LinkedHashMap<StemRole, StemHandle>(stemFiles.size)
        var baseSr = targetSampleRate
        var minSrcFrames = Long.MAX_VALUE
        for ((role, file) in stemFiles) {
            val raf = RandomAccessFile(file, "r")
            val hdr = ByteArray(44)
            raf.readFully(hdr)
            val bb = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN)
            val sr = bb.getInt(24).coerceAtLeast(8000)
            val dataBytes = bb.getInt(40).coerceAtLeast(0).toLong()
            val frames = dataBytes / 4L
            baseSr = sr
            if (frames < minSrcFrames) minSrcFrames = frames
            map[role] = StemHandle(role, raf, sr, frames, 44L)
        }
        handles = map
        stemSampleRate = baseSr
        totalTargetFrames = if (minSrcFrames == Long.MAX_VALUE) 0L else {
            (minSrcFrames * targetSampleRate.toDouble() / stemSampleRate).toLong()
        }
    }

    /** Reads [frames] target-rate interleaved stereo frames into [outMap] aligned at [targetStartFrame]. */
    @Synchronized
    fun readAlignedBlock(
        targetStartFrame: Long,
        frames: Int,
        outMap: MutableMap<StemRole, FloatArray>
    ) {
        val ratio = stemSampleRate.toDouble() / targetSampleRate.toDouble()
        for ((role, h) in handles) {
            val dst = outMap[role]?.takeIf { it.size >= frames * 2 }
                ?: FloatArray(frames * 2).also { outMap[role] = it }
            for (i in 0 until frames) {
                val srcPos = (targetStartFrame + i) * ratio
                h.readSamplePair(srcPos, dst, i * 2)
            }
        }
    }

    @Synchronized
    override fun close() {
        handles.values.forEach { runCatching { it.close() } }
    }
}

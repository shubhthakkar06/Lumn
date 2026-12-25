package com.example.musicapp.audio.stems

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Sample-accurate 16-bit PCM WAV codec for separated stems.
 * Zero priming latency enables deterministic O(1) frame seeking across all stems in M2+.
 */
object WavStemIo {
    const val HEADER_BYTES = 44

    fun buildHeader(frames: Int, sampleRate: Int): ByteArray {
        val dataBytes = frames * 4 // 2 channels * 2 bytes/sample
        return ByteBuffer.allocate(HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN).apply {
            put('R'.code.toByte()); put('I'.code.toByte()); put('F'.code.toByte()); put('F'.code.toByte())
            putInt(36 + dataBytes)
            put('W'.code.toByte()); put('A'.code.toByte()); put('V'.code.toByte()); put('E'.code.toByte())
            put('f'.code.toByte()); put('m'.code.toByte()); put('t'.code.toByte()); put(' '.code.toByte())
            putInt(16) // PCM fmt chunk size
            putShort(1.toShort()) // PCM16=1
            putShort(2.toShort()) // stereo
            putInt(sampleRate)
            putInt(sampleRate * 4)
            putShort(4.toShort())
            putShort(16.toShort())
            put('d'.code.toByte()); put('a'.code.toByte()); put('t'.code.toByte()); put('a'.code.toByte())
            putInt(dataBytes)
        }.array()
    }

    fun writeHeaderToFileEnd(file: File, frames: Int, sampleRate: Int) {
        RandomAccessFile(file, "rw").use { raf ->
            raf.seek(0L)
            raf.write(buildHeader(frames, sampleRate))
        }
    }

    fun readFrames(raf: RandomAccessFile, startFrame: Int, frameCount: Int, dstInterleaved: FloatArray): Int {
        val availableFrames = ((raf.length() - HEADER_BYTES) / 4L).toInt().coerceAtLeast(0)
        if (startFrame >= availableFrames || frameCount <= 0) return 0
        val toRead = min(frameCount, availableFrames - startFrame)
        raf.seek(HEADER_BYTES + startFrame.toLong() * 4L)
        val raw = ByteArray(toRead * 4)
        raf.readFully(raw)
        val bb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        val samples = toRead * 2
        for (i in 0 until samples) {
            dstInterleaved[i] = bb.short / 32768f
        }
        return toRead
    }

    fun writeStereoWav(file: File, interleavedStereo: FloatArray, frames: Int, sampleRate: Int) {
        file.parentFile?.mkdirs()
        val header = buildHeader(frames, sampleRate)

        val temp = File(file.parentFile, "${file.name}.tmp")
        BufferedOutputStream(FileOutputStream(temp), 32_768).use { out ->
            out.write(header)
            val chunk = ByteArray(8192)
            val bb = ByteBuffer.wrap(chunk).order(ByteOrder.LITTLE_ENDIAN)
            var idx = 0
            val totalSamples = frames * 2
            while (idx < totalSamples) {
                bb.clear()
                val batch = minOf(chunk.size / 2, totalSamples - idx)
                for (i in 0 until batch) {
                    val pcm = (interleavedStereo[idx + i].coerceIn(-1f, 1f) * 32767f).roundToInt().toShort()
                    bb.putShort(pcm)
                }
                out.write(chunk, 0, batch * 2)
                idx += batch
            }
        }
        if (file.exists()) file.delete()
        if (!temp.renameTo(file)) temp.copyTo(file, overwrite = true).also { temp.delete() }
    }

    /** Reads a stereo 16-bit PCM WAV (scanning RIFF chunks for `fmt ` & `data`) into `(sampleRate, interleavedFloatArray)`. */
    fun readStereoWav(file: File): Pair<Int, FloatArray> {
        BufferedInputStream(FileInputStream(file), 32_768).use { input ->
            val riffHdr = ByteArray(12)
            require(input.read(riffHdr) == 12) { "Invalid WAV header in ${file.name}" }
            var sampleRate = 44_100
            var channels = 2
            var dataBytes = -1
            val chunkHdr = ByteArray(8)
            while (true) {
                var got = 0
                while (got < 8) {
                    val r = input.read(chunkHdr, got, 8 - got)
                    if (r <= 0) break
                    got += r
                }
                if (got < 8) break
                val id = String(chunkHdr, 0, 4, Charsets.US_ASCII)
                val size = ByteBuffer.wrap(chunkHdr, 4, 4).order(ByteOrder.LITTLE_ENDIAN).int.coerceAtLeast(0)
                when (id) {
                    "fmt " -> {
                        val fmt = ByteArray(minOf(size, 64))
                        var fRead = 0
                        while (fRead < fmt.size) {
                            val r = input.read(fmt, fRead, fmt.size - fRead)
                            if (r <= 0) break
                            fRead += r
                        }
                        if (fRead >= 16) {
                            val fb = ByteBuffer.wrap(fmt).order(ByteOrder.LITTLE_ENDIAN)
                            channels = fb.getShort(2).toInt().coerceIn(1, 8)
                            sampleRate = fb.getInt(4).coerceAtLeast(8000)
                        }
                        val rem = (size - fRead) + (size and 1)
                        if (rem > 0) skipFully(input, rem.toLong())
                    }
                    "data" -> {
                        dataBytes = size
                        break
                    }
                    else -> {
                        skipFully(input, size.toLong() + (size and 1))
                    }
                }
            }
            require(dataBytes >= 0) { "Missing data chunk in ${file.name}" }
            val totalSamples = dataBytes / 2
            val floats = if (channels == 2) FloatArray(totalSamples) else FloatArray((totalSamples / channels) * 2)
            val buf = ByteArray(8192)
            var outIdx = 0
            var samplesLeft = totalSamples
            while (samplesLeft > 0) {
                val maxRead = minOf(buf.size, samplesLeft * 2)
                val read = input.read(buf, 0, maxRead)
                if (read <= 0) break
                val bb = ByteBuffer.wrap(buf, 0, read).order(ByteOrder.LITTLE_ENDIAN)
                val shorts = read / 2
                samplesLeft -= shorts
                if (channels == 2) {
                    for (i in 0 until shorts) floats[outIdx++] = bb.short / 32768f
                } else {
                    var i = 0
                    while (i + channels - 1 < shorts && outIdx + 1 < floats.size) {
                        val s0 = bb.getShort(i * 2) / 32768f
                        floats[outIdx++] = s0
                        floats[outIdx++] = s0
                        i += channels
                    }
                }
            }
            return sampleRate to floats
        }
    }

    private fun skipFully(input: BufferedInputStream, bytes: Long) {
        var remaining = bytes
        val skipBuf = ByteArray(4096)
        while (remaining > 0L) {
            val skipped = input.skip(remaining)
            if (skipped > 0L) {
                remaining -= skipped
            } else {
                val r = input.read(skipBuf, 0, minOf(skipBuf.size.toLong(), remaining).toInt())
                if (r <= 0) break
                remaining -= r
            }
        }
    }
}

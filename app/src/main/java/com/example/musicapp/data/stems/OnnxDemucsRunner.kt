package com.example.musicapp.data.stems

import com.example.musicapp.audio.stems.StemSegmentRunner
import java.io.Closeable
import java.io.File

/**
 * Lightweight stub used by standard builds (debug/release/release32) so ONNX Runtime native
 * libraries (~17.6 MB) are excluded from the public APK.
 */
@Suppress("UNUSED_PARAMETER")
class OnnxDemucsRunner(
    modelFile: File,
    private val expectedStemCount: Int,
    preferNnapi: Boolean = false
) : StemSegmentRunner, Closeable {

    val executionProviderLabel: String = "Unavailable"

    override fun separateSegment(
        interleavedStereo: FloatArray,
        frames: Int,
        sampleRate: Int
    ): Array<FloatArray> {
        throw UnsupportedOperationException("3D neural stem runtime is not bundled in this build")
    }

    override fun close() = Unit
}

package com.example.musicapp.service

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.media3.common.util.BitmapLoader
import androidx.media3.common.util.UnstableApi
import com.example.musicapp.data.cache.ArtworkCache
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.ListeningExecutorService
import com.google.common.util.concurrent.MoreExecutors
import java.io.File
import java.util.concurrent.Executors

/**
 * Loads, caches, and downscales album art for Media3 sessions, notifications, and Android Auto.
 *
 * Uses [ArtworkCache] so downloaded tracks and previously seen covers resolve offline, and caps
 * dimensions at 512px to keep Android Auto / notification Binder transfers fast and reliable.
 */
@UnstableApi
class RivaraBitmapLoader(private val context: Context) : BitmapLoader {
    private val appContext = context.applicationContext
    private val executor: ListeningExecutorService = MoreExecutors.listeningDecorator(
        Executors.newFixedThreadPool(4) { r -> Thread(r, "rivara-bitmap-loader").apply { isDaemon = true } }
    )

    override fun supportsMimeType(mimeType: String): Boolean =
        mimeType.startsWith("image/", ignoreCase = true)

    override fun decodeBitmap(data: ByteArray): ListenableFuture<Bitmap> = executor.submit<Bitmap> {
        decodeScaled(data) ?: throw IllegalArgumentException("Could not decode artwork bytes")
    }

    override fun loadBitmap(uri: Uri): ListenableFuture<Bitmap> = executor.submit<Bitmap> {
        val loaded = when {
            uri.authority == RivaraArtworkProvider.AUTHORITY -> loadFromProviderUri(uri)
            uri.scheme == "http" || uri.scheme == "https" -> {
                ArtworkCache.getOrFetchFile(appContext, null, uri.toString())?.let(::decodeScaledFile)
            }
            uri.scheme == "file" -> {
                uri.path?.let { File(it) }?.takeIf { it.exists() }?.let(::decodeScaledFile)
            }
            uri.scheme == "content" || uri.scheme == "android.resource" -> {
                appContext.contentResolver.openInputStream(uri)?.use { stream ->
                    decodeScaled(stream.readBytes())
                }
            }
            else -> null
        }
        loaded ?: RivaraArtworkProvider.renderKindBitmap(RivaraArtworkProvider.KIND_DEFAULT)
    }

    private fun loadFromProviderUri(uri: Uri): Bitmap? {
        if (uri.pathSegments.firstOrNull() == "kind") {
            val kind = uri.pathSegments.getOrNull(1) ?: RivaraArtworkProvider.KIND_DEFAULT
            val file = RivaraArtworkProvider.ensureKindFile(appContext, kind)
            return decodeScaledFile(file) ?: RivaraArtworkProvider.renderKindBitmap(kind)
        }
        val videoId = uri.getQueryParameter("id").orEmpty()
        val url = uri.getQueryParameter("u").orEmpty()
        val file = ArtworkCache.getOrFetchFile(appContext, videoId, url) ?: return null
        return decodeScaledFile(file)
    }

    private fun decodeScaledFile(file: File): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        val sample = calculateInSampleSize(bounds.outWidth, bounds.outHeight, MAX_DIM, MAX_DIM)
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        return BitmapFactory.decodeFile(file.absolutePath, opts)
    }

    private fun decodeScaled(bytes: ByteArray): Bitmap? {
        if (bytes.isEmpty()) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val sample = calculateInSampleSize(bounds.outWidth, bounds.outHeight, MAX_DIM, MAX_DIM)
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
    }

    private fun calculateInSampleSize(width: Int, height: Int, reqW: Int, reqH: Int): Int {
        var inSampleSize = 1
        if (height > reqH || width > reqW) {
            val halfH = height / 2
            val halfW = width / 2
            while ((halfH / inSampleSize) >= reqH && (halfW / inSampleSize) >= reqW) {
                inSampleSize *= 2
            }
        }
        return inSampleSize
    }

    companion object {
        private const val MAX_DIM = 512
    }
}

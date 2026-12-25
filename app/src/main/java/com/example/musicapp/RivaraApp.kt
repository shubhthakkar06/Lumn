package com.example.musicapp

import android.app.Application
import android.net.Uri
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.disk.DiskCache
import coil3.intercept.Interceptor
import coil3.request.ImageResult
import coil3.request.crossfade
import com.example.musicapp.data.cache.ArtworkCache
import com.example.musicapp.data.stems.StemModelManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okio.Path.Companion.toOkioPath
import java.io.File

class RivaraApp : Application(), SingletonImageLoader.Factory {
    override fun onCreate() {
        super.onCreate()
        // Live library sync for Google accounts (phone ↔ Mac ↔ watch).
        runCatching { com.example.musicapp.data.cloud.CloudSync.get(this).start() }
        runCatching { com.example.musicapp.wear.WatchBridge.get(this).start() }
        // Warm download catalog + backfill offline artwork for existing downloaded tracks.
        runCatching { com.example.musicapp.data.download.MusicDownloadManager.getInstance(this) }
        // On the bundledModel test variant, stream-copy & SHA-256 verify the bundled model on launch.
        if (BuildConfig.BUNDLED_MODEL) {
            CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                runCatching { StemModelManager.getInstance(this@RivaraApp).ensureBundledModelInstalledIfApplicable() }
            }
        }
    }

    override fun newImageLoader(context: PlatformContext): ImageLoader {
        val appCtx = applicationContext
        return ImageLoader.Builder(context)
            .crossfade(true)
            .diskCache {
                DiskCache.Builder()
                    .directory(File(appCtx.filesDir, "coil_image_cache").toOkioPath())
                    .maxSizeBytes(150L * 1024 * 1024)
                    .build()
            }
            .components {
                add(OfflineArtworkInterceptor(appCtx))
            }
            .build()
    }

    /**
     * Resolves image URLs against [ArtworkCache] first (and persists newly fetched covers on disk),
     * ensuring downloaded songs and previously loaded artwork still display offline.
     */
    private class OfflineArtworkInterceptor(private val appContext: android.content.Context) : Interceptor {
        override suspend fun intercept(chain: Interceptor.Chain): ImageResult {
            val data = chain.request.data
            val rawUrl = when (data) {
                is String -> data
                is Uri -> data.toString()
                is coil3.Uri -> data.toString()
                else -> null
            }?.trim()

            if (!rawUrl.isNullOrBlank() && (rawUrl.startsWith("http://") || rawUrl.startsWith("https://"))) {
                val cached = ArtworkCache.findLocalFile(appContext, null, rawUrl)
                    ?: withContext(Dispatchers.IO) { ArtworkCache.getOrFetchFile(appContext, null, rawUrl) }
                if (cached != null) {
                    val localRequest = chain.request.newBuilder()
                        .data(cached)
                        .memoryCacheKey(rawUrl)
                        .build()
                    return chain.withRequest(localRequest).proceed()
                }
            }
            return chain.proceed()
        }
    }
}

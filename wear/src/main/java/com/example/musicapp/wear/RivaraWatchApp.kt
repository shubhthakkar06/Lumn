package com.example.musicapp.wear

import android.app.Application
import android.util.Log
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.disk.DiskCache
import coil3.request.crossfade
import com.example.musicapp.data.network.LatencyTelemetry
import com.example.musicapp.data.network.OkHttpDownloader
import com.example.musicapp.data.network.PersistentCacheStore
import com.example.musicapp.wear.data.WatchDownloads
import okio.Path.Companion.toOkioPath
import java.io.File

/**
 * Initializes persistent search/stream caches, HTTP/2 socket warmup, download catalog,
 * and offline cover-art caching for the standalone Galaxy Watch app.
 */
class RivaraWatchApp : Application(), SingletonImageLoader.Factory {
    override fun onCreate() {
        super.onCreate()
        LatencyTelemetry.logger = { msg -> Log.i("RivaraWatchPerf", msg) }
        runCatching { PersistentCacheStore.setCacheDir(cacheDir) }
        runCatching { OkHttpDownloader.warmSearchConnections() }
        runCatching { WatchDownloads.get(this) }
    }

    override fun newImageLoader(context: PlatformContext): ImageLoader {
        val cacheDirFile = File(applicationContext.filesDir, "coil_image_cache")
        return ImageLoader.Builder(context)
            .crossfade(true)
            .diskCache {
                DiskCache.Builder()
                    .directory(cacheDirFile.toOkioPath())
                    .maxSizeBytes(32L * 1024 * 1024)
                    .build()
            }
            .build()
    }
}

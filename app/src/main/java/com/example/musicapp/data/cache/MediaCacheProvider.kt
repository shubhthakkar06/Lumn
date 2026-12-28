package com.example.musicapp.data.cache

import android.content.Context
import androidx.media3.database.DatabaseProvider
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.offline.DownloadManager
import java.io.File
import java.util.concurrent.Executors

/**
 * Process-wide Media3 unified Cache & Download architecture.
 *
 * One SimpleCache instance is shared by:
 * 1. ExoPlayer CacheDataSource.Factory (instant playback from disk)
 * 2. Media3 DownloadManager (background resumable downloading)
 * 3. ResolvingDataSource (uses a stable cache key for each provider stream)
 */
object MediaCacheProvider {

    @Volatile
    private var downloadCache: SimpleCache? = null

    @Volatile
    private var databaseProvider: DatabaseProvider? = null

    @Volatile
    private var downloadManager: DownloadManager? = null

    private val downloadExecutor = Executors.newFixedThreadPool(4)
    @Synchronized
    fun getDatabaseProvider(context: Context): DatabaseProvider {
        if (databaseProvider == null) {
            databaseProvider = StandaloneDatabaseProvider(context.applicationContext)
        }
        return databaseProvider!!
    }

    private const val STREAM_CACHE_EPOCH = 2

    @Synchronized
    fun getSimpleCache(context: Context): SimpleCache {
        if (downloadCache == null) {
            val appCtx = context.applicationContext
            val cacheDir = File(appCtx.cacheDir, "media3_shared_cache")
            val prefs = appCtx.getSharedPreferences("rivara_cache_meta", Context.MODE_PRIVATE)
            if (prefs.getInt("stream_cache_epoch", 1) < STREAM_CACHE_EPOCH) {
                runCatching { cacheDir.deleteRecursively() }
                prefs.edit().putInt("stream_cache_epoch", STREAM_CACHE_EPOCH).apply()
            }
            if (!cacheDir.exists()) cacheDir.mkdirs()
            val evictor = LeastRecentlyUsedCacheEvictor(500 * 1024 * 1024L) // 500 MB LRU
            downloadCache = SimpleCache(cacheDir, evictor, getDatabaseProvider(appCtx))
        }
        return downloadCache!!
    }

    fun createLoadControl(): LoadControl {
        return DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                /* minBufferMs = */ 15_000,
                /* maxBufferMs = */ 60_000,
                /* bufferForPlaybackMs = */ 500, // Starts in 500ms
                /* bufferForPlaybackAfterRebufferMs = */ 1_500
            )
            .setBackBuffer(
                /* backBufferDurationMs = */ 30_000,
                /* retainBackBufferFromKeyframe = */ true
            )
            .build()
    }

    fun getCacheDataSourceFactory(context: Context): DataSource.Factory {
        val cache = getSimpleCache(context)
        val httpClient = com.example.musicapp.data.network.OkHttpDownloader.SHARED_CLIENT
            .newBuilder()
            .addInterceptor { chain ->
                val req = chain.request()
                val host = req.url.host
                if (host.contains("googlevideo.com", ignoreCase = true)) {
                    chain.proceed(
                        req.newBuilder()
                            .header("User-Agent", com.example.musicapp.data.network.OkHttpDownloader.DESKTOP_USER_AGENT)
                            .header("Accept", "*/*")
                            .build()
                    )
                } else {
                    chain.proceed(req)
                }
            }
            .build()
        val httpDataSourceFactory = OkHttpDataSource.Factory(httpClient)
            .setUserAgent("Mozilla/5.0 (Linux; Android 14; Mobile)")

        val upstreamFactory = DefaultDataSource.Factory(context.applicationContext, httpDataSourceFactory)

        // Keep cached bytes associated with the provider-specific stream key. Playback errors
        // are handled by the ViewModel, which asks the repository for a fresh provider URL.
        val resolvingFactory = ResolvingDataSource.Factory(upstreamFactory) { dataSpec ->
            val uriStr = dataSpec.uri.toString()
            val trackRef = dataSpec.customData as? String ?: dataSpec.key ?: uriStr

            // If it's a file:// URI or active URL, proceed
            if (uriStr.startsWith("file://") || uriStr.startsWith("content://")) {
                dataSpec
            } else {
                // Return DataSpec keyed by stable track ID (customData or key) rather than temporary URL
                dataSpec.buildUpon()
                    .setKey(trackRef)
                    .build()
            }
        }

        return CacheDataSource.Factory()
            .setCache(cache)
            .setUpstreamDataSourceFactory(resolvingFactory)
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
    }

    @Synchronized
    fun getDownloadManager(context: Context): DownloadManager {
        if (downloadManager == null) {
            val cache = getSimpleCache(context)
            val dbProvider = getDatabaseProvider(context)
            val dataSourceFactory = getCacheDataSourceFactory(context)

            downloadManager = DownloadManager(
                context.applicationContext,
                dbProvider,
                cache,
                dataSourceFactory,
                downloadExecutor
            ).apply {
                maxParallelDownloads = 3
            }
        }
        return downloadManager!!
    }

    /**
     * Prefetches the first [maxBytes] of [streamUrl] into ExoPlayer's [SimpleCache] under [cacheKey]
     * so upcoming queue items start playing in ~0ms.
     */
    fun prefetchAudioBuffer(context: Context, cacheKey: String, streamUrl: String, maxBytes: Long = 262_144L) {
        if (cacheKey.isBlank() || streamUrl.isBlank() || streamUrl.startsWith("file://")) return
        runCatching {
            val cache = getSimpleCache(context)
            val alreadyCached = cache.getCachedBytes(cacheKey, 0L, maxBytes)
            if (alreadyCached >= maxBytes / 2) return
            val ds = getCacheDataSourceFactory(context).createDataSource()
            val spec = androidx.media3.datasource.DataSpec.Builder()
                .setUri(streamUrl)
                .setKey(cacheKey)
                .setPosition(0L)
                .setLength(maxBytes)
                .build()
            try {
                ds.open(spec)
                val buf = ByteArray(16 * 1024)
                var readTotal = 0L
                while (readTotal < maxBytes) {
                    val n = ds.read(buf, 0, buf.size)
                    if (n <= 0) break
                    readTotal += n
                }
            } finally {
                runCatching { ds.close() }
            }
        }
    }
}

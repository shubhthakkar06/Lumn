package com.example.musicapp.data.cache

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.example.musicapp.data.download.DownloadedTrack
import com.example.musicapp.data.storage.AtomicFiles
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Persistent disk cache for track and playlist artwork.
 *
 * Downloaded songs keep a permanent copy in `filesDir/downloads_art/` (never evicted by OS cache
 * cleaning), and every fetched remote cover is also stored in `filesDir/artwork_cache/` by URL
 * hash so both the phone UI and Android Auto show thumbnails reliably when offline.
 */
object ArtworkCache {
    private const val MAX_CACHE_BYTES = 150L * 1024 * 1024
    private const val MIN_IMAGE_BYTES = 128
    private const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 14; SM-S928B) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"

    private val writeCounter = AtomicInteger(0)

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    private fun downloadsArtDir(context: Context): File =
        File(context.applicationContext.filesDir, "downloads_art").apply { if (!exists()) mkdirs() }

    private fun cacheDir(context: Context): File =
        File(context.applicationContext.filesDir, "artwork_cache").apply { if (!exists()) mkdirs() }

    private fun safeId(videoId: String): String =
        videoId.replace(Regex("[^A-Za-z0-9_-]"), "_")

    private fun urlHash(url: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(url.trim().toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    fun downloadArtFile(context: Context, videoId: String): File =
        File(downloadsArtDir(context), "${safeId(videoId)}.img")

    fun urlCacheFile(context: Context, url: String): File =
        File(cacheDir(context), "${urlHash(url)}.img")

    /**
     * Returns an already-cached local image file for [videoId] and/or [url], or null if missing.
     * Touches `lastModified` on cache hits for LRU retention.
     */
    fun findLocalFile(context: Context, videoId: String? = null, url: String? = null): File? {
        if (!videoId.isNullOrBlank()) {
            val dl = downloadArtFile(context, videoId)
            if (dl.exists() && dl.length() >= MIN_IMAGE_BYTES) return dl
        }
        if (!url.isNullOrBlank()) {
            if (url.startsWith("file://")) {
                val f = File(url.removePrefix("file://"))
                if (f.exists() && f.length() >= MIN_IMAGE_BYTES) return f
            }
            val cached = urlCacheFile(context, url)
            if (cached.exists() && cached.length() >= MIN_IMAGE_BYTES) {
                cached.setLastModified(System.currentTimeMillis())
                return cached
            }
        }
        return null
    }

    /**
     * Returns a local image file for [videoId]/[url], downloading and persisting it when online
     * if it is not yet cached.
     */
    fun getOrFetchFile(context: Context, videoId: String? = null, url: String? = null): File? {
        findLocalFile(context, videoId, url)?.let { return it }
        val cleanUrl = url?.trim().orEmpty()
        if (!cleanUrl.startsWith("http://") && !cleanUrl.startsWith("https://")) return null

        val bytes = fetchImageBytes(cleanUrl) ?: return null
        val target = urlCacheFile(context, cleanUrl)
        runCatching { AtomicFiles.writeBytes(target, bytes) }
        if (!videoId.isNullOrBlank()) {
            val dl = downloadArtFile(context, videoId)
            if (!dl.exists() || dl.length() < MIN_IMAGE_BYTES) {
                runCatching { AtomicFiles.writeBytes(dl, bytes) }
            }
        }
        if (writeCounter.incrementAndGet() % 25 == 0) {
            trimCache(context)
        }
        return if (target.exists() && target.length() >= MIN_IMAGE_BYTES) target else null
    }

    /** Permanently stores [url] artwork alongside a downloaded track. */
    fun saveForDownload(context: Context, videoId: String, url: String) {
        if (videoId.isBlank() || url.isBlank()) return
        val dl = downloadArtFile(context, videoId)
        if (dl.exists() && dl.length() >= MIN_IMAGE_BYTES) {
            // Also ensure URL-keyed cache has a copy so Coil lookups by URL alone hit offline.
            val byUrl = urlCacheFile(context, url)
            if (!byUrl.exists() || byUrl.length() < MIN_IMAGE_BYTES) {
                runCatching { AtomicFiles.writeBytes(byUrl, dl.readBytes()) }
            }
            return
        }
        // Check if URL is already cached on disk first.
        findLocalFile(context, null, url)?.let { existing ->
            runCatching { AtomicFiles.writeBytes(dl, existing.readBytes()) }
            return
        }
        if (!url.startsWith("http://") && !url.startsWith("https://")) return
        val bytes = fetchImageBytes(url) ?: return
        runCatching {
            AtomicFiles.writeBytes(dl, bytes)
            AtomicFiles.writeBytes(urlCacheFile(context, url), bytes)
        }
    }

    fun deleteForDownload(context: Context, videoId: String) {
        if (videoId.isBlank()) return
        runCatching { downloadArtFile(context, videoId).delete() }
    }

    /** Ensures previously downloaded songs also have offline artwork saved when online. */
    fun backfillDownloads(context: Context, tracks: List<DownloadedTrack>) {
        if (tracks.isEmpty()) return
        val online = isOnline(context)
        for (track in tracks) {
            if (track.albumArtUrl.isBlank()) continue
            val dl = downloadArtFile(context, track.videoId)
            val byUrl = urlCacheFile(context, track.albumArtUrl)
            if (dl.exists() && dl.length() >= MIN_IMAGE_BYTES) {
                if (!byUrl.exists() || byUrl.length() < MIN_IMAGE_BYTES) {
                    runCatching { AtomicFiles.writeBytes(byUrl, dl.readBytes()) }
                }
            } else if (online) {
                runCatching { saveForDownload(context, track.videoId, track.albumArtUrl) }
            }
        }
    }

    private fun fetchImageBytes(url: String): ByteArray? {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .header("Accept", "image/avif,image/webp,image/apng,image/*,*/*;q=0.8")
            .build()
        return runCatching {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use null
                val body = response.body ?: return@use null
                val contentType = body.contentType()?.type.orEmpty().lowercase()
                if (contentType.isNotEmpty() && contentType != "image" && contentType != "application") {
                    return@use null
                }
                val bytes = body.bytes()
                if (bytes.size >= MIN_IMAGE_BYTES) bytes else null
            }
        }.getOrNull()
    }

    private fun isOnline(context: Context): Boolean = runCatching {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }.getOrDefault(false)

    private fun trimCache(context: Context) {
        runCatching {
            val files = cacheDir(context).listFiles()?.toList().orEmpty()
            var total = files.sumOf { it.length() }
            if (total <= MAX_CACHE_BYTES) return
            for (file in files.sortedBy { it.lastModified() }) {
                if (total <= MAX_CACHE_BYTES * 8 / 10) break
                val len = file.length()
                if (file.delete()) total -= len
            }
        }
    }
}

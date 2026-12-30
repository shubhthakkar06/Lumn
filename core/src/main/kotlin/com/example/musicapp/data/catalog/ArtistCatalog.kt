package com.example.musicapp.data.catalog

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap

/**
 * Artist pages from JioSaavn, filled in from YouTube Music. JioSaavn cannot carry some
 * artists in India (many Western or Pakistani singers, for example), so a thin or missing
 * JioSaavn page is completed progressively and cached so revisits open instantaneously.
 */
object ArtistCatalog {
    private const val CACHE_TTL_MS = 30 * 60 * 1000L
    private data class CachedPage(val page: ArtistPage, val atMs: Long)
    private val cache = ConcurrentHashMap<String, CachedPage>()

    /**
     * Progressive stream: emits cached pages instantly, or emits the first fast response
     * (Saavn ~350ms or YouTube shallow browse ~1s) without blocking on the 100-song `VLOLAK...`
     * fetch, then emits the merged complete page once both catalogs finish.
     */
    fun pageStream(artistName: String, saavnId: String? = null, fallbackImage: String = ""): Flow<ArtistPage> = channelFlow {
        val name = artistName.trim()
        if (name.isBlank()) return@channelFlow
        val cacheKey = "${name.lowercase()}|${saavnId.orEmpty()}"
        cache[cacheKey]?.takeIf { System.currentTimeMillis() - it.atMs < CACHE_TTL_MS }?.let {
            send(it.page)
            return@channelFlow
        }

        val emitMutex = Mutex()
        var saavn: ArtistPage? = null
        var youtube: ArtistPage? = null

        suspend fun emitMerged(storeCache: Boolean) {
            emitMutex.withLock {
                val merged = mergePages(name, saavn, youtube, fallbackImage) ?: return@withLock
                if (storeCache) cache[cacheKey] = CachedPage(merged, System.currentTimeMillis())
                send(merged)
            }
        }

        coroutineScope {
            val saavnJob = launch(Dispatchers.IO) {
                val resolvedId = saavnId?.takeIf { it.isNotBlank() }
                    ?: runCatching { SaavnCatalog.findArtist(name)?.id }.getOrNull()
                saavn = resolvedId?.let { runCatching { SaavnCatalog.artistPage(it) }.getOrNull() }
                if (saavn != null) emitMerged(storeCache = false)
            }
            val ytJob = launch(Dispatchers.IO) {
                YouTubeMusic.artistCatalogStream(name, limit = 35).collect { partial ->
                    youtube = partial
                    emitMerged(storeCache = false)
                }
            }
            saavnJob.join()
            ytJob.join()
        }

        val finalMerged = mergePages(name, saavn, youtube, fallbackImage)
        if (finalMerged != null) {
            cache[cacheKey] = CachedPage(finalMerged, System.currentTimeMillis())
            send(finalMerged)
        }
    }

    suspend fun page(artistName: String, saavnId: String?, fallbackImage: String = ""): ArtistPage? = coroutineScope {
        val name = artistName.trim()
        if (name.isBlank()) return@coroutineScope null
        val cacheKey = "${name.lowercase()}|${saavnId.orEmpty()}"
        cache[cacheKey]?.takeIf { System.currentTimeMillis() - it.atMs < CACHE_TTL_MS }?.let { return@coroutineScope it.page }

        val saavnJob = async(Dispatchers.IO) {
            val id = saavnId?.takeIf { it.isNotBlank() } ?: runCatching { SaavnCatalog.findArtist(name)?.id }.getOrNull()
            id?.let { runCatching { SaavnCatalog.artistPage(it) }.getOrNull() }
        }
        val youtubeJob = async(Dispatchers.IO) { runCatching { YouTubeMusic.artistCatalog(name, limit = 35) }.getOrNull() }
        val merged = mergePages(name, saavnJob.await(), youtubeJob.await(), fallbackImage)
        if (merged != null) cache[cacheKey] = CachedPage(merged, System.currentTimeMillis())
        merged
    }

    internal fun clearCache() {
        cache.clear()
    }

    private fun mergePages(name: String, saavn: ArtistPage?, youtube: ArtistPage?, fallbackImage: String): ArtistPage? {
        val sameArtist = saavn?.takeIf { it.name.equals(name, ignoreCase = true) }
        fun normTitle(t: String): String = t.lowercase().replace(Regex("\\s*\\([^)]*\\)"), "").trim()

        return when {
            sameArtist != null && youtube != null -> {
                val knownSongs = sameArtist.topSongs.mapTo(HashSet()) { normTitle(it.title) }
                val mergedSongs = sameArtist.topSongs + youtube.topSongs.filter { normTitle(it.title) !in knownSongs }
                val knownAlbums = sameArtist.albums.mapTo(HashSet()) { normTitle(it.title) }
                val mergedAlbums = sameArtist.albums + youtube.albums.filter { normTitle(it.title) !in knownAlbums }
                sameArtist.copy(
                    imageUrl = sameArtist.imageUrl.ifBlank { youtube.imageUrl.ifBlank { fallbackImage } },
                    topSongs = mergedSongs,
                    albums = mergedAlbums
                )
            }
            youtube != null -> youtube.copy(imageUrl = youtube.imageUrl.ifBlank { fallbackImage })
            sameArtist != null -> sameArtist
            else -> saavn
        }
    }
}

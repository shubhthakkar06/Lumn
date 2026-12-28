package com.example.musicapp.data.network

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Memory + optional disk TTL cache for search results, resolved stream URLs, and verified
 * cross-provider fast matches. Works cleanly in pure JVM (:core tests) and persists to `cacheDir`
 * on Android when configured via [setCacheDir].
 */
object PersistentCacheStore {

    @Serializable
    data class SearchEntry(
        val songs: List<SongInfo>,
        val expiresAtMs: Long
    )

    @Serializable
    data class StreamEntry(
        val url: String,
        val providerName: String,
        val bitrateKbps: Int = 320,
        val expiresAtMs: Long
    )

    private const val MAX_SEARCH_ENTRIES = 120
    private const val MAX_STREAM_ENTRIES = 300
    private val json = Json { ignoreUnknownKeys = true }
    private val ioWriter = Executors.newSingleThreadExecutor { r ->
        Thread(r, "rivara-disk-cache").apply { isDaemon = true }
    }

    @Volatile
    private var cacheDir: File? = null

    private val searchMem = ConcurrentHashMap<String, SearchEntry>()
    private val streamMem = ConcurrentHashMap<String, StreamEntry>()
    private val crossMatchMem = ConcurrentHashMap<String, SongInfo>()

    fun setCacheDir(dir: File) {
        val target = File(dir, "rivara_net_cache").apply { mkdirs() }
        cacheDir = target
        loadFromDisk(target)
    }

    private fun loadFromDisk(dir: File) {
        val now = System.currentTimeMillis()
        runCatching {
            val sFile = File(dir, "search_cache.json")
            if (sFile.exists()) {
                val decoded = json.decodeFromString<Map<String, SearchEntry>>(sFile.readText())
                decoded.forEach { (k, v) -> if (v.expiresAtMs > now) searchMem[k] = v }
            }
        }
        runCatching {
            val uFile = File(dir, "stream_cache.json")
            if (uFile.exists()) {
                val decoded = json.decodeFromString<Map<String, StreamEntry>>(uFile.readText())
                decoded.forEach { (k, v) -> if (v.expiresAtMs > now) streamMem[k] = v }
            }
        }
    }

    fun getSearch(key: String): List<SongInfo>? {
        val now = System.currentTimeMillis()
        val hit = searchMem[key] ?: return null
        if (hit.expiresAtMs <= now) {
            searchMem.remove(key)
            return null
        }
        return hit.songs
    }

    fun putSearch(key: String, songs: List<SongInfo>, ttlMs: Long) {
        if (songs.isEmpty()) return
        val now = System.currentTimeMillis()
        searchMem[key] = SearchEntry(songs, now + ttlMs)
        trimSearch(now)
        flushSearchAsync()
    }

    fun getStream(key: String, excludedProviders: Set<String> = emptySet()): StreamEntry? {
        val now = System.currentTimeMillis()
        val hit = streamMem[key] ?: return null
        if (hit.expiresAtMs <= now) {
            streamMem.remove(key)
            return null
        }
        if (hit.providerName in excludedProviders) return null
        return hit
    }

    fun putStream(key: String, url: String, providerName: String, bitrateKbps: Int, ttlMs: Long) {
        if (url.isBlank()) return
        val now = System.currentTimeMillis()
        streamMem[key] = StreamEntry(url, providerName, bitrateKbps, now + ttlMs)
        trimStream(now)
        flushStreamAsync()
    }

    fun invalidateStreamPrefix(prefix: String) {
        if (streamMem.keys.removeIf { it.startsWith(prefix) }) {
            flushStreamAsync()
        }
    }

    fun putCrossMatch(normKey: String, song: SongInfo) {
        if (normKey.isNotBlank() && !song.audioStreamUrl.isNullOrBlank()) {
            crossMatchMem[normKey] = song
            if (crossMatchMem.size > 400) {
                crossMatchMem.keys.take(100).forEach { crossMatchMem.remove(it) }
            }
        }
    }

    fun getCrossMatch(normKey: String): SongInfo? = crossMatchMem[normKey]

    fun clearAllMemory() {
        searchMem.clear()
        streamMem.clear()
        crossMatchMem.clear()
    }

    private fun trimSearch(now: Long) {
        searchMem.entries.removeIf { it.value.expiresAtMs <= now }
        if (searchMem.size > MAX_SEARCH_ENTRIES) {
            searchMem.entries.sortedBy { it.value.expiresAtMs }
                .take(searchMem.size - MAX_SEARCH_ENTRIES)
                .forEach { searchMem.remove(it.key) }
        }
    }

    private fun trimStream(now: Long) {
        streamMem.entries.removeIf { it.value.expiresAtMs <= now }
        if (streamMem.size > MAX_STREAM_ENTRIES) {
            streamMem.entries.sortedBy { it.value.expiresAtMs }
                .take(streamMem.size - MAX_STREAM_ENTRIES)
                .forEach { streamMem.remove(it.key) }
        }
    }

    private fun flushSearchAsync() {
        val dir = cacheDir ?: return
        ioWriter.execute {
            runCatching {
                val snapshot = searchMem.toMap()
                val tmp = File(dir, "search_cache.json.tmp")
                val target = File(dir, "search_cache.json")
                tmp.writeText(json.encodeToString(snapshot))
                if (target.exists()) target.delete()
                tmp.renameTo(target)
            }
        }
    }

    private fun flushStreamAsync() {
        val dir = cacheDir ?: return
        ioWriter.execute {
            runCatching {
                val snapshot = streamMem.toMap()
                val tmp = File(dir, "stream_cache.json.tmp")
                val target = File(dir, "stream_cache.json")
                tmp.writeText(json.encodeToString(snapshot))
                if (target.exists()) target.delete()
                tmp.renameTo(target)
            }
        }
    }
}

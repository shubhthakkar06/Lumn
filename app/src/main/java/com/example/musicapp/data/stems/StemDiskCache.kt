package com.example.musicapp.data.stems

import android.content.Context
import com.example.musicapp.audio.stems.SeparationConfig
import com.example.musicapp.audio.stems.SeparationOutput
import com.example.musicapp.audio.stems.StemCacheManifest
import com.example.musicapp.audio.stems.StemModelCatalog
import com.example.musicapp.audio.stems.StemModelDescriptor
import com.example.musicapp.audio.stems.StemRole
import com.example.musicapp.audio.stems.WavStemIo
import com.example.musicapp.data.storage.AtomicFiles
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

/**
 * Disk LRU cache for separated neural stems keyed by `trackId__modelVersion`.
 * Each track folder holds 16-bit WAV stems + `manifest.json` so Stage 2 analysis and Stage 3
 * runtime binaural playback get sample-aligned, zero-priming O(1) seek access.
 */
class StemDiskCache private constructor(private val context: Context) {
    private val rootDir = File(context.filesDir, "stems").apply { if (!exists()) mkdirs() }
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }

    @Synchronized
    fun findForTrack(trackId: String, preferredModelVersion: String? = null): StemCacheManifest? {
        if (preferredModelVersion != null) {
            val key = StemModelCatalog.cacheKey(trackId, preferredModelVersion)
            readManifest(File(rootDir, key))?.let { m ->
                if (allStemsExist(File(rootDir, key), m.stemRoles)) {
                    touch(m)
                    return m
                }
            }
        }
        val safePrefix = StemModelCatalog.cacheKey(trackId, "").removeSuffix("__") + "__"
        val match = rootDir.listFiles()
            ?.filter { it.isDirectory && it.name.startsWith(safePrefix) }
            ?.mapNotNull { dir -> readManifest(dir)?.takeIf { allStemsExist(dir, it.stemRoles) } }
            ?.maxByOrNull { it.createdAtMs }
        if (match != null) touch(match)
        return match
    }

    fun stemFile(cacheKey: String, role: StemRole): File =
        File(File(rootDir, cacheKey), "${role.key}.wav")

    fun stageScoreFile(cacheKey: String): File =
        File(File(rootDir, cacheKey), "stage_score.json")

    @Synchronized
    fun store(
        trackId: String,
        descriptor: StemModelDescriptor,
        output: SeparationOutput
    ): StemCacheManifest {
        val cacheKey = StemModelCatalog.cacheKey(trackId, descriptor.modelVersion)
        val dir = File(rootDir, cacheKey).apply { if (!exists()) mkdirs() }

        var totalBytes = 0L
        for (i in output.stemRoles.indices) {
            val role = output.stemRoles[i]
            val f = File(dir, "${role.key}.wav")
            WavStemIo.writeStereoWav(f, output.stems[i], output.totalFrames, output.sampleRate)
            totalBytes += f.length()
        }

        val manifest = StemCacheManifest(
            cacheKey = cacheKey,
            trackId = trackId,
            modelId = descriptor.id,
            modelVersion = descriptor.modelVersion,
            sampleRate = output.sampleRate,
            totalFrames = output.totalFrames,
            stemRoles = output.stemRoles,
            rawResidualRmsRatio = output.rawResidualRmsRatio,
            residualFoldedToOther = output.residualFoldedToOther,
            totalSizeBytes = totalBytes
        )
        AtomicFiles.writeText(File(dir, "manifest.json"), json.encodeToString(manifest))
        evictIfOverBudget()
        return manifest
    }

    fun prepareStreamingStemFiles(trackId: String, descriptor: StemModelDescriptor): Map<StemRole, File> {
        val cacheKey = StemModelCatalog.cacheKey(trackId, descriptor.modelVersion)
        val dir = File(rootDir, cacheKey).apply { if (!exists()) mkdirs() }
        return descriptor.stemRoles.associateWith { role -> File(dir, "${role.key}.wav") }
    }

    @Synchronized
    fun commitStreamingStore(
        trackId: String,
        descriptor: StemModelDescriptor,
        summary: com.example.musicapp.audio.stems.StreamingSeparationSummary
    ): StemCacheManifest {
        val cacheKey = StemModelCatalog.cacheKey(trackId, descriptor.modelVersion)
        val dir = File(rootDir, cacheKey).apply { if (!exists()) mkdirs() }
        val totalBytes = descriptor.stemRoles.sumOf { role -> File(dir, "${role.key}.wav").length() }
        val manifest = StemCacheManifest(
            cacheKey = cacheKey,
            trackId = trackId,
            modelId = descriptor.id,
            modelVersion = descriptor.modelVersion,
            sampleRate = summary.sampleRate,
            totalFrames = summary.totalFrames,
            stemRoles = descriptor.stemRoles,
            rawResidualRmsRatio = summary.rawResidualRmsRatio,
            residualFoldedToOther = summary.residualFoldedToOther,
            totalSizeBytes = totalBytes
        )
        AtomicFiles.writeText(File(dir, "manifest.json"), json.encodeToString(manifest))
        evictIfOverBudget()
        return manifest
    }

    @Synchronized
    fun listEntries(): List<StemCacheManifest> =
        rootDir.listFiles()
            ?.filter { it.isDirectory }
            ?.mapNotNull { readManifest(it) }
            ?.sortedByDescending { it.lastAccessedMs }
            .orEmpty()

    @Synchronized
    fun totalBytes(): Long =
        rootDir.listFiles()?.sumOf { dirSize(it) } ?: 0L

    @Synchronized
    fun deleteEntry(cacheKey: String) {
        File(rootDir, cacheKey).deleteRecursively()
    }

    @Synchronized
    fun deleteAll() {
        rootDir.listFiles()?.forEach { it.deleteRecursively() }
    }

    private fun touch(manifest: StemCacheManifest) {
        val updated = manifest.copy(lastAccessedMs = System.currentTimeMillis())
        val dir = File(rootDir, manifest.cacheKey)
        runCatching { AtomicFiles.writeText(File(dir, "manifest.json"), json.encodeToString(updated)) }
    }

    private fun readManifest(dir: File): StemCacheManifest? {
        val file = File(dir, "manifest.json")
        if (!file.exists()) return null
        return runCatching { json.decodeFromString<StemCacheManifest>(file.readText()) }.getOrNull()
    }

    private fun allStemsExist(dir: File, roles: List<StemRole>): Boolean =
        roles.isNotEmpty() && roles.all { File(dir, "${it.key}.wav").exists() }

    private fun evictIfOverBudget() {
        var used = totalBytes()
        if (used <= SeparationConfig.MAX_STEM_CACHE_BYTES) return
        val oldestFirst = listEntries().sortedBy { it.lastAccessedMs }
        for (entry in oldestFirst) {
            if (used <= SeparationConfig.MAX_STEM_CACHE_BYTES) break
            val dir = File(rootDir, entry.cacheKey)
            val sz = dirSize(dir)
            dir.deleteRecursively()
            used -= sz
        }
    }

    private fun dirSize(file: File): Long =
        if (file.isFile) file.length() else file.listFiles()?.sumOf { dirSize(it) } ?: 0L

    companion object {
        @Volatile
        private var instance: StemDiskCache? = null

        fun getInstance(context: Context): StemDiskCache {
            val appCtx = context.applicationContext
            val existing = instance
            if (existing != null && existing.context === appCtx) return existing
            return synchronized(this) {
                val cur = instance
                if (cur != null && cur.context === appCtx) cur
                else StemDiskCache(appCtx).also { instance = it }
            }
        }
    }
}

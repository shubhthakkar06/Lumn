package com.example.musicapp.audio

import android.content.Context
import com.example.musicapp.audio.director.SpatialMode
import com.example.musicapp.audio.director.StageKeyframe
import com.example.musicapp.data.storage.AtomicFiles
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

@Serializable
data class StageFeedbackEntry(
    val timestampIso: String,
    val songId: String,
    val songTitle: String,
    val trackPositionMs: Long,
    val sectionLabel: String = "",
    val rating: String, // "hurt" or "great"
    val bypass: Boolean,
    val spatialMode: SpatialMode,
    val hrtfPackId: String,
    val intensity: Float,
    val comfortCap: Boolean,
    val itdClampEnabled: Boolean = true,
    val highFreqPhaseAlignEnabled: Boolean = true,
    val activeKeyframes: Map<String, StageKeyframe>
)

/**
 * Persists M2/M3/M4 listening-harness A/B ratings ("This Hurt" / "This Was Great") together with exact
 * playback timestamps, section label, HRIR conditioning settings, and active keyframes to both
 * `filesDir/director_feedback_log.json` and exportable `filesDir/director_feedback_log.csv`.
 */
object StageFeedbackLogger {
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }
    private val compactJson = Json { encodeDefaults = true }

    fun logFile(context: Context): File = File(context.filesDir, "director_feedback_log.json")
    fun csvFile(context: Context): File = File(context.filesDir, "director_feedback_log.csv")

    @Synchronized
    fun loadAll(context: Context): List<StageFeedbackEntry> {
        val file = logFile(context)
        if (!file.exists()) return emptyList()
        return runCatching { json.decodeFromString<List<StageFeedbackEntry>>(file.readText()) }
            .getOrDefault(emptyList())
    }

    @Synchronized
    fun append(
        context: Context,
        songId: String,
        songTitle: String,
        trackPositionMs: Long,
        sectionLabel: String = "",
        rating: String,
        bypass: Boolean,
        spatialMode: SpatialMode,
        hrtfPackId: String,
        intensity: Float,
        comfortCap: Boolean,
        itdClampEnabled: Boolean = true,
        highFreqPhaseAlignEnabled: Boolean = true,
        activeKeyframes: Map<String, StageKeyframe>
    ): List<StageFeedbackEntry> {
        val df = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        val entry = StageFeedbackEntry(
            timestampIso = df.format(Date()),
            songId = songId,
            songTitle = songTitle,
            trackPositionMs = trackPositionMs,
            sectionLabel = sectionLabel,
            rating = rating,
            bypass = bypass,
            spatialMode = spatialMode,
            hrtfPackId = hrtfPackId,
            intensity = intensity,
            comfortCap = comfortCap,
            itdClampEnabled = itdClampEnabled,
            highFreqPhaseAlignEnabled = highFreqPhaseAlignEnabled,
            activeKeyframes = activeKeyframes
        )
        val updated = (listOf(entry) + loadAll(context)).take(200)
        AtomicFiles.writeText(logFile(context), json.encodeToString(updated))
        writeCsvInternal(context, updated)
        return updated
    }

    @Synchronized
    fun exportCsv(context: Context): File = writeCsvInternal(context, loadAll(context))

    private fun writeCsvInternal(context: Context, entries: List<StageFeedbackEntry>): File {
        fun esc(s: String): String = "\"${s.replace("\"", "\"\"")}\""
        val sb = StringBuilder()
        sb.appendLine("timestamp,track_id,track_title,track_pos_ms,section,rating,bypass,spatial_mode,hrtf_pack_id,intensity,comfort_cap,itd_clamp_enabled,hf_phase_align_enabled,active_keyframes_json")
        for (e in entries) {
            val kfsJson = compactJson.encodeToString(e.activeKeyframes)
            sb.appendLine(
                listOf(
                    esc(e.timestampIso),
                    esc(e.songId),
                    esc(e.songTitle),
                    e.trackPositionMs.toString(),
                    esc(e.sectionLabel),
                    esc(e.rating),
                    e.bypass.toString(),
                    esc(e.spatialMode.name),
                    esc(e.hrtfPackId),
                    String.format(Locale.US, "%.3f", e.intensity),
                    e.comfortCap.toString(),
                    e.itdClampEnabled.toString(),
                    e.highFreqPhaseAlignEnabled.toString(),
                    esc(kfsJson)
                ).joinToString(",")
            )
        }
        val csvContent = sb.toString()
        val out = csvFile(context)
        AtomicFiles.writeText(out, csvContent)
        runCatching {
            context.getExternalFilesDir(null)?.let { extDir ->
                AtomicFiles.writeText(File(extDir, "director_feedback_log.csv"), csvContent)
            }
        }
        return out
    }

    @Synchronized
    fun clear(context: Context) {
        logFile(context).delete()
        csvFile(context).delete()
    }
}

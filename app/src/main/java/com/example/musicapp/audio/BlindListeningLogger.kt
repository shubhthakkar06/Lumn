package com.example.musicapp.audio

import android.content.Context
import com.example.musicapp.data.storage.AtomicFiles
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class BlindCondition(val id: String, val revealTitle: String) {
    ORIGINAL_MASTER("original_master", "Original Master"),
    DELTA_0_3("delta_0.3", "Delta (alpha=0.3)"),
    DELTA_0_6("delta_0.6", "Delta (alpha=0.6)"),
    DELTA_1_0("delta_1.0", "Delta (alpha=1.0)"),
    CURRENT_FULL_STEM("current_stem", "Current Stem Renderer")
}

@Serializable
data class BlindListeningEntry(
    val timestampMs: Long,
    val timestampIso: String,
    val trialId: String,
    val clipIndex: Int,
    val songId: String,
    val songTitle: String,
    val conditionId: String,
    val lufsMatchDb: Float,
    val qualityRating: Int,
    val directionClarityRating: Int
)

/** Persists randomized blind listening ratings to `blind_listening_log.csv` without revealing condition identities during rating. */
object BlindListeningLogger {
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = false }
    private val lock = Any()

    private fun jsonFile(context: Context): File = File(context.filesDir, "blind_listening_log.json")
    fun csvFile(context: Context): File = File(context.filesDir, "blind_listening_log.csv")

    fun loadAll(context: Context): List<BlindListeningEntry> = synchronized(lock) {
        val f = jsonFile(context)
        if (!f.exists()) return emptyList()
        runCatching { json.decodeFromString<List<BlindListeningEntry>>(f.readText()) }.getOrDefault(emptyList())
    }

    fun append(
        context: Context,
        trialId: String,
        clipIndex: Int,
        songId: String,
        songTitle: String,
        condition: BlindCondition,
        lufsMatchDb: Float,
        qualityRating: Int,
        directionClarityRating: Int
    ): List<BlindListeningEntry> = synchronized(lock) {
        val now = System.currentTimeMillis()
        val iso = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSZ", Locale.US).format(Date(now))
        val entry = BlindListeningEntry(
            timestampMs = now,
            timestampIso = iso,
            trialId = trialId,
            clipIndex = clipIndex,
            songId = songId,
            songTitle = songTitle,
            conditionId = condition.id,
            lufsMatchDb = lufsMatchDb,
            qualityRating = qualityRating.coerceIn(1, 5),
            directionClarityRating = directionClarityRating.coerceIn(1, 5)
        )
        val updated = (listOf(entry) + loadAll(context)).take(1000)
        AtomicFiles.writeText(jsonFile(context), json.encodeToString(updated))
        writeCsv(csvFile(context), updated)
        updated
    }

    private fun writeCsv(target: File, entries: List<BlindListeningEntry>) {
        val sb = StringBuilder()
        sb.appendLine("timestamp_iso,trial_id,clip_index,song_id,song_title,condition_id,lufs_match_db,quality_rating,direction_clarity_rating")
        for (e in entries.asReversed()) {
            val safeTitle = e.songTitle.replace("\"", "\"\"")
            sb.appendLine(
                "\"${e.timestampIso}\",\"${e.trialId}\",${e.clipIndex},\"${e.songId}\",\"$safeTitle\",\"${e.conditionId}\",${"%.3f".format(Locale.US, e.lufsMatchDb)},${e.qualityRating},${e.directionClarityRating}"
            )
        }
        AtomicFiles.writeText(target, sb.toString())
    }
}

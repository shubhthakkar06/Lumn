package com.example.musicapp.data.lyrics

import android.content.Context

data class LyricLine(val timestampMs: Long, val text: String)

internal fun parseLrcContent(lrcText: String): List<LyricLine> =
    parseCoreLrcContent(lrcText).map { LyricLine(it.timestampMs, it.text) }

/** Loads synchronized lyrics only when LRCLIB's track identity agrees with the playing song. */
class LyricsManager private constructor(context: Context) {
    suspend fun getLyrics(
        title: String,
        artist: String,
        album: String = "",
        durationSeconds: Long = 0L
    ): List<LyricLine> =
        LrclibClient.getLyrics(title, artist, album, durationSeconds)
            .map { LyricLine(it.timestampMs, it.text) }

    /** Supports multiple timestamps per line and both hundredth and millisecond fractions. */
    fun parseLrc(lrcText: String): List<LyricLine> = parseLrcContent(lrcText)

    companion object {
        @Volatile private var instance: LyricsManager? = null
        fun getInstance(context: Context): LyricsManager = instance ?: synchronized(this) {
            instance ?: LyricsManager(context.applicationContext).also { instance = it }
        }
    }
}

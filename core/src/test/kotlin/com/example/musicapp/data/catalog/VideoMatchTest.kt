package com.example.musicapp.data.catalog

import com.example.musicapp.data.network.SongInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoMatchTest {
    private fun candidate(title: String, artist: String, duration: Long = 220L) =
        SongInfo("vid_$title", title, artist, "", durationSeconds = duration)

    @Test
    fun rejectsNoiseVideosAndSelectsOfficialVideo() {
        val official = VideoMatch.score(
            wantedTitle = "tetudo 2",
            artists = listOf("geeta rabari"),
            duration = 220L,
            candidate = candidate("Tetudo 2 - Geeta Rabari (Official Music Video)", "Geeta Rabari Official", 224L)
        )
        val shorts = VideoMatch.score(
            wantedTitle = "tetudo 2",
            artists = listOf("geeta rabari"),
            duration = 220L,
            candidate = candidate("Tetudo 2 #shorts status", "Geeta Rabari", 30L)
        )
        val wrongSong = VideoMatch.score(
            wantedTitle = "tetudo 2",
            artists = listOf("geeta rabari"),
            duration = 220L,
            candidate = candidate("Rona Ser Ma", "Geeta Rabari", 240L)
        )
        val lyrical = VideoMatch.score(
            wantedTitle = "tetudo 2",
            artists = listOf("geeta rabari"),
            duration = 220L,
            candidate = candidate("Tetudo 2 Full Lyrics Video", "Geeta Rabari", 220L)
        )

        assertTrue("Expected official score >= 0.72, was $official", official >= 0.72)
        assertEquals(0.0, shorts, 0.0)
        assertEquals(0.0, wrongSong, 0.0)
        assertEquals(0.0, lyrical, 0.0)
    }
}

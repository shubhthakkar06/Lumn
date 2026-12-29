package com.example.musicapp

import com.example.musicapp.audio.PlaybackQueueController
import com.example.musicapp.audio.RepeatMode
import com.example.musicapp.data.lyrics.parseCoreLrcContent
import com.example.musicapp.data.network.SongInfo
import com.example.musicapp.data.playlist.ImportTrackMatcher
import com.example.musicapp.data.playlist.ImportedTrack
import com.example.musicapp.data.playlist.PlaylistImportCore
import com.example.musicapp.data.recommend.CoreListenEvent
import com.example.musicapp.data.recommend.CorePlayedSongRecord
import com.example.musicapp.data.recommend.CoreSearchSignal
import com.example.musicapp.data.recommend.RecommendationCore
import com.example.musicapp.data.recommend.SoundCapsuleCalculator
import com.example.musicapp.design.DesktopUpdateParser
import com.example.musicapp.design.RivaraDesignTokens
import org.junit.Assert.*
import org.junit.Test
import java.util.Calendar

class SharedCoreContractsTest {

    private fun song(id: String, title: String = "Title $id", artist: String = "Artist $id") =
        SongInfo(videoId = id, title = title, artist = artist, albumArtUrl = "https://img/$id.jpg", durationSeconds = 200L)

    @Test
    fun queueControllerSupportsInsertNextReorderRemoveAndRepeat() {
        val q = PlaybackQueueController()
        val s1 = song("1"); val s2 = song("2"); val s3 = song("3"); val s4 = song("4")
        q.setQueue(listOf(s1, s2, s3))
        assertEquals("1", q.currentSong?.videoId)

        q.playNextOrInsert(s4)
        assertEquals(listOf("1", "4", "2", "3"), q.queue.map { it.videoId })

        assertTrue(q.reorder(3, 1))
        assertEquals(listOf("1", "3", "4", "2"), q.queue.map { it.videoId })
        assertEquals(0, q.currentIndex)

        q.setRepeatMode(RepeatMode.ONE)
        assertEquals("1", q.nextSong(autoAdvance = true)?.videoId)

        q.setRepeatMode(RepeatMode.OFF)
        assertEquals("3", q.nextSong(autoAdvance = true)?.videoId)
        assertEquals("1", q.previousSong()?.videoId)

        val removed = q.removeAt(0)
        assertEquals("1", removed?.videoId)
        assertEquals("3", q.currentSong?.videoId)
    }

    private fun PlaybackQueueController.playNextOrInsert(song: SongInfo) = insertNext(song)

    @Test
    fun lrcParserHandlesMultiTimestampAndMillis() {
        val lines = parseCoreLrcContent("[00:12.50][00:45.125] Chorus line\n[01:02.05] Verse")
        assertEquals(3, lines.size)
        assertEquals(12_500L, lines[0].timestampMs)
        assertEquals(45_125L, lines[1].timestampMs)
        assertEquals(62_050L, lines[2].timestampMs)
    }

    @Test
    fun playlistImportParsesCsvAndMatchesCollaborations() {
        val csv = """
            Track Name,Artist Name(s),Album Name,Duration (ms)
            Ignite,"K-391, Alan Walker, Julie Bergan, SEUNGRI",Ignite,210000
        """.trimIndent()
        val tracks = PlaylistImportCore.parseCsvTracks(csv)
        assertEquals(1, tracks.size)
        assertEquals(210L, tracks[0].durationSeconds)

        val candidate = song("yt_1", "Ignite (feat. Seungri)", "K-391").copy(durationSeconds = 211L)
        val matched = ImportTrackMatcher.bestMatch(tracks[0], listOf(candidate))
        assertNotNull(matched)
        assertEquals("yt_1", matched?.videoId)
    }

    @Test
    fun soundCapsuleAndRecommendationCoreComputeStatsAndTaste() {
        val cal = Calendar.getInstance()
        val now = cal.timeInMillis
        val records = listOf(
            CorePlayedSongRecord("r1", "u1", "s1", "Track 1", "Arijit Singh", "", now),
            CorePlayedSongRecord("r2", "u1", "s1", "Track 1", "Arijit Singh", "", now - 1000),
            CorePlayedSongRecord("r3", "u1", "s2", "Track 2", "Coldplay", "", now - 2000)
        )
        val events = listOf(
            CoreListenEvent("u1", "s1", "Track 1", "Arijit Singh", "Hindi", now, 240_000L, 240_000L, true, false),
            CoreListenEvent("u1", "s2", "Track 2", "Coldplay", "English", now - 2000, 15_000L, 260_000L, false, true)
        )
        val stats = SoundCapsuleCalculator.computeMonthlyStats(
            records, events, "u1", cal.get(Calendar.MONTH), cal.get(Calendar.YEAR)
        )
        assertEquals(3, stats.playCount)
        assertEquals("Arijit Singh", stats.topArtist)
        assertEquals(4, stats.totalMinutes)

        val taste = RecommendationCore.computeTaste(
            events = events,
            searches = listOf(CoreSearchSignal("u1", "arijit", "s1", "Track 1", "Arijit Singh", now)),
            likedSongs = emptyList(),
            playlistSongs = emptyList(),
            followedArtists = emptyList(),
            selectedArtists = emptyList(),
            nowMs = now
        )
        assertEquals("arijit singh", taste.topArtists.firstOrNull())
        val ranked = RecommendationCore.rank(
            candidates = listOf(song("s2", "Track 2", "Coldplay"), song("s3", "Track 3", "Arijit Singh")),
            taste = taste,
            discoveryRatio = 0.5,
            limit = 5
        )
        assertEquals("s3", ranked.first().videoId)
    }

    @Test
    fun designTokensAndDesktopUpdateParserWork() {
        assertEquals(6, RivaraDesignTokens.presets.size)
        assertEquals(0xFFB56BFFL, RivaraDesignTokens.accentHexFor("Midnight Violet"))
        val manifest = """
            {
              "versionName": "3.1.5",
              "versionCode": 59,
              "desktopVersionName": "3.2.0",
              "desktopVersionCode": 60,
              "desktopWindowsUrl": "https://example.com/Rivara.msi",
              "desktopMacUrl": "https://example.com/Rivara.dmg",
              "desktopReleaseNotes": "Desktop UI parity"
            }
        """.trimIndent()
        val winUpdate = DesktopUpdateParser.parseDesktopUpdate(manifest, isWindows = true, currentVersionCode = 58)
        assertNotNull(winUpdate)
        assertEquals("https://example.com/Rivara.msi", winUpdate?.downloadUrl)
        assertNull(DesktopUpdateParser.parseDesktopUpdate("""{"versionName":"3.1.5","versionCode":59}""", isWindows = true, currentVersionCode = 58))
    }
}

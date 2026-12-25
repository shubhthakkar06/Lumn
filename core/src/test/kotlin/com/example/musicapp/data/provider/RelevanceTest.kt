package com.example.musicapp.data.provider

import com.example.musicapp.data.network.SongInfo
import org.junit.Assert.assertTrue
import org.junit.Test

class RelevanceTest {
    private val router = ProviderRouter(providers = listOf(object : MusicProvider {
        override val name = "Fake"
        override val isOfficial = true
        override suspend fun search(query: String) = emptyList<SongInfo>()
        override suspend fun resolveStream(trackRef: String, title: String?, artist: String?, durationSeconds: Long, quality: StreamQuality) =
            StreamResult.Failure("n/a")
    }))

    private fun song(title: String, artist: String) = SongInfo("id_$title", title, artist, "")

    @Test
    fun originalBeatsCoversWhenArtistIsNamed() {
        val q = "never gonna give you up rick astley"
        val original = router.relevance(q, song("Never Gonna Give You Up", "Rick Astley"))
        val cover = router.relevance(q, song("Never Gonna Give You Up (Rick Astley Cover)", "Kamileon"))
        val piano = router.relevance(q, song("Never Gonna Give You Up (Pianoforte)", "Rick Astley"))
        assertTrue("original $original vs cover $cover", original > cover)
        assertTrue("original $original vs piano $piano", original > piano)
    }

    @Test
    fun exactTitleBeatsSimilarTitle() {
        val q = "tum hi ho"
        assertTrue(router.relevance(q, song("Tum Hi Ho", "Arijit Singh")) > router.relevance(q, song("Tum Hi Aana", "Jubin Nautiyal")))
    }

    @Test
    fun versionsRankWhenAskedFor() {
        val q = "kesariya lofi"
        assertTrue(router.relevance(q, song("Kesariya (Lofi Flip)", "VIBIE")) > router.relevance(q, song("Kesariya Rangu", "Sid Sriram")))
    }

    @Test
    fun wordsInsideOtherWordsAreNotVersions() {
        val q = "deliver"
        assertTrue(router.relevance(q, song("Deliver", "Lake Street Dive")) >= 100)
    }

    @Test
    fun popularityBreaksTiesAndUnwantedVariantsStayDemoted() {
        val q = "tetudo 2"
        val popularOriginal = SongInfo("yt_1", "Tetudo 2", "Geeta Rabari", "", popularityScore = 15_000_000L)
        val obscureOriginal = SongInfo("yt_2", "Tetudo 2", "Unknown Uploader", "", popularityScore = 120L)
        val djRemix = SongInfo("yt_3", "Tetudo 2 (DJ Remix)", "DJ Test", "", popularityScore = 5_000_000L)
        val sPop = router.relevance(q, popularOriginal)
        val sObs = router.relevance(q, obscureOriginal)
        val sRemix = router.relevance(q, djRemix)
        assertTrue("popular $sPop vs obscure $sObs", sPop > sObs)
        assertTrue("popular $sPop vs remix $sRemix", sPop > sRemix)
    }

    @Test
    fun countingStarsByOneRepublicRanksOriginalFirst() {
        val q = "counting stars by one republic"
        val orig = SongInfo("yt_orig", "Counting Stars", "OneRepublic", "", popularityScore = 2_000_000_000L)
        val cover = SongInfo("yt_cov", "Counting Stars (Acoustic Cover)", "Random Cover Artist", "", popularityScore = 500_000L)
        assertTrue(router.relevance(q, orig) > router.relevance(q, cover))
    }

    @Test
    fun searchFinishesUnderTwoSecondsEvenWhenSlowProviderHangs() = kotlinx.coroutines.runBlocking {
        val slowSaavn = object : MusicProvider {
            override val name = "Saavn"
            override val isOfficial = false
            override suspend fun search(query: String): List<SongInfo> {
                kotlinx.coroutines.delay(5_000L)
                return listOf(SongInfo("saavn_late", "Late", "Slow", ""))
            }
            override suspend fun resolveStream(trackRef: String, title: String?, artist: String?, durationSeconds: Long, quality: StreamQuality) =
                StreamResult.Failure("timeout")
        }
        val fastYt = object : MusicProvider {
            override val name = "YouTube"
            override val isOfficial = false
            override suspend fun search(query: String): List<SongInfo> =
                listOf(SongInfo("yt_fast", "Counting Stars", "OneRepublic", ""))
            override suspend fun resolveStream(trackRef: String, title: String?, artist: String?, durationSeconds: Long, quality: StreamQuality) =
                StreamResult.Failure("n/a")
        }
        val timedRouter = ProviderRouter(providers = listOf(slowSaavn, fastYt))
        val start = System.currentTimeMillis()
        val res = timedRouter.search("counting stars by one republic")
        val elapsedMs = System.currentTimeMillis() - start
        assertTrue("Expected Counting Stars result", res.any { it.title == "Counting Stars" && it.artist == "OneRepublic" })
        assertTrue("Expected < 2000ms search, took ${elapsedMs}ms", elapsedMs < 2_000L)
    }
}

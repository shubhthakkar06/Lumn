package com.example.musicapp.data.provider

import com.example.musicapp.data.network.SongInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TrackMatchingPakistaniAndGenderTest {

    @Test
    fun jagGhoomeyaNeverMatchesFemaleOrSalmanInPlaceOfRahat() {
        val femaleNoLabel = SongInfo(
            videoId = "saavn_rFwlT5Um",
            title = "Jag Ghoomeya (From \"Sultan\")",
            artist = "Vishal & Shekhar, Neha Bhasin, Irshad Kamil",
            albumArtUrl = "",
            audioStreamUrl = "https://aac.saavncdn.com/309/77020d8ab20013c2_320.mp4",
            durationSeconds = 254L
        )
        val femaleLabeled = SongInfo(
            videoId = "saavn_j-opwmON",
            title = "Jag Ghoomeya (Female)",
            artist = "Vishal & Shekhar, Neha Bhasin, Irshad Kamil",
            albumArtUrl = "",
            audioStreamUrl = "https://aac.saavncdn.com/778/48b766c0781182fb_320.mp4",
            durationSeconds = 253L
        )
        val salman = SongInfo(
            videoId = "saavn_CD1NB7gp",
            title = "Jag Ghoomeya - Salman Khan Version",
            artist = "Salman Khan, Vishal & Shekhar, Irshad Kamil",
            albumArtUrl = "",
            audioStreamUrl = "https://aac.saavncdn.com/111/salman_320.mp4",
            durationSeconds = 289L
        )
        val rahatMale = SongInfo(
            videoId = "YU2ZRXxWRxQ",
            title = "Jag Ghoomeya (From \"Sultan\")",
            artist = "Vishal and Sheykhar, Rahat Fateh Ali Khan",
            albumArtUrl = "",
            audioStreamUrl = "https://example.com/rahat.webm",
            durationSeconds = 282L
        )

        assertEquals(
            0.0,
            TrackMatching.confidence("Jag Ghoomeya (From \"Sultan\")", "Vishal & Shekhar, Rahat Fateh Ali Khan", 282L, femaleNoLabel),
            0.001
        )
        assertEquals(
            0.0,
            TrackMatching.confidence("Jag Ghoomeya", "Rahat Fateh Ali Khan", 282L, femaleLabeled),
            0.001
        )
        assertEquals(
            0.0,
            TrackMatching.confidence("Jag Ghoomeya", "Vishal & Shekhar, Rahat Fateh Ali Khan", 282L, salman),
            0.001
        )
        val maleScore = TrackMatching.confidence("Jag Ghoomeya (From \"Sultan\")", "Vishal & Shekhar, Rahat Fateh Ali Khan", 282L, rahatMale)
        assertTrue("Expected Rahat score >= 0.85, was $maleScore", maleScore >= 0.85)
        assertEquals("YU2ZRXxWRxQ", TrackMatching.bestPlayable("Jag Ghoomeya", "Vishal & Shekhar, Rahat Fateh Ali Khan", 282L, listOf(femaleNoLabel, femaleLabeled, salman, rahatMale))?.videoId)
        assertNull(TrackMatching.bestPlayable("Jag Ghoomeya", "Vishal & Shekhar, Rahat Fateh Ali Khan", 282L, listOf(femaleNoLabel, femaleLabeled, salman)))
    }

    @Test
    fun honaThaPyarPhoneticCoSingerMatches() {
        val cand = SongInfo(
            videoId = "_65_c-0ubCw",
            title = "Hona Tha Pyar",
            artist = "Atif Aslam, Hadiqa Kiyani",
            albumArtUrl = "",
            durationSeconds = 222L
        )
        val score = TrackMatching.confidence("Hona Tha Pyar", "Atif Aslam, Hadiqa Kiani", 222L, cand)
        assertTrue("Expected >= 0.90, was $score", score >= 0.90)
    }

    @Test
    fun femaleVersionIsDemotedBelowMaleOriginalWhenSearchingGenericTitle() {
        val router = ProviderRouter(providers = emptyList())
        val male = SongInfo("YU2ZRXxWRxQ", "Jag Ghoomeya (From \"Sultan\")", "Vishal and Sheykhar, Rahat Fateh Ali Khan", "", popularityScore = 801_000_000L)
        val female = SongInfo("h05oaEH4EXM", "Jag Ghoomeya (Female) (From \"Sultan\")", "Vishal and Sheykhar, Neha Bhasin", "", popularityScore = 54_000_000L)
        val femaleNoTag = SongInfo("saavn_rFwlT5Um", "Jag Ghoomeya (From \"Sultan\")", "Neha Bhasin, Vishal & Shekhar, Irshad Kamil", "", popularityScore = 9_290_455L)
        val obscureCover = SongInfo("saavn_o8x9je4L", "Jag Ghoomeya", "Aajam Malik", "", popularityScore = 12_612L)
        assertTrue(router.relevance("jag ghoomeya", male) > router.relevance("jag ghoomeya", female))
        assertTrue(router.relevance("jag ghoomeya", male) > router.relevance("jag ghoomeya", femaleNoTag))
        assertTrue(router.relevance("jag ghoomeya", male) > router.relevance("jag ghoomeya", obscureCover))
        assertTrue(router.relevance("jag ghoomeya female", female) > router.relevance("jag ghoomeya female", male))
    }

    @Test
    fun deduplicatorDoesNotCollapseMaleAndFemaleVersions() {
        val male = SongInfo("m1", "Jag Ghoomeya", "Vishal & Shekhar, Rahat Fateh Ali Khan", "", durationSeconds = 254L)
        val female = SongInfo("f1", "Jag Ghoomeya (Female)", "Vishal & Shekhar, Neha Bhasin", "", durationSeconds = 254L)
        val out = SearchResultDeduplicator.deduplicate(listOf(male, female))
        assertEquals(2, out.size)
    }

    @Test
    fun multiArtistCollaborationMatchesWhenCandidateCreditsPrimaryArtistOnly() {
        val ytIgnite = SongInfo(
            videoId = "yt_ignite",
            title = "Ignite (feat. Seungri)",
            artist = "K-391",
            albumArtUrl = "",
            durationSeconds = 211L
        )
        val score = TrackMatching.confidence(
            queryTitle = "Ignite",
            queryArtist = "K-391, Alan Walker, Julie Bergan, SEUNGRI",
            queryDurationSeconds = 210L,
            candidate = ytIgnite
        )
        assertTrue("Expected multi-artist collab score >= 0.76, was $score", score >= TrackMatching.MIN_CONFIDENCE)
    }
}

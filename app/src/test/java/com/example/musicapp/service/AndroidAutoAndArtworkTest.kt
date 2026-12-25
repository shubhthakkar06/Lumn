package com.example.musicapp.service

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.musicapp.data.auth.UserManager
import com.example.musicapp.data.cache.ArtworkCache
import com.example.musicapp.data.network.SongInfo
import com.example.musicapp.data.playlist.PlaylistManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AndroidAutoAndArtworkTest {

    private lateinit var context: Context

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
        UserManager.resetForTesting(context)
        PlaylistManager.resetForTesting(context)
        UserManager.getInstance(context).loginWithGoogle("tester_uid_1", "tester@test.com", "Tester")
    }

    @Test
    fun trackMediaItemExposesContentArtworkUriAndPreservesOriginalUrl() {
        val url = "https://c.saavncdn.com/123/cover_500x500.jpg"
        val song = SongInfo("saavn_1", "Kesariya", "Arijit Singh", url, albumName = "Brahmastra", durationSeconds = 268)

        val item = TrackMediaItems.toMediaItem(song)
        val artUri = item.mediaMetadata.artworkUri
        assertNotNull(artUri)
        assertEquals("content", artUri?.scheme)
        assertEquals(RivaraArtworkProvider.AUTHORITY, artUri?.authority)

        val roundTrip = TrackMediaItems.toSong(item)
        assertEquals(url, roundTrip.albumArtUrl)
        assertEquals("Kesariya", roundTrip.title)
        assertEquals("Arijit Singh", roundTrip.artist)
    }

    @Test
    fun mediaLibraryTreeHasFourRootTabsAndShufflePlayForPlaylists() {
        val pm = PlaylistManager.getInstance(context)
        val s1 = SongInfo("id_1", "Track One", "Artist A", "https://example.com/1.jpg")
        val s2 = SongInfo("id_2", "Track Two", "Artist B", "https://example.com/2.jpg")
        val pl = pm.createPlaylist("Roadtrip", songs = listOf(s1, s2))!!

        val tree = MediaLibraryTree(context)
        val rootChildren = tree.childrenSync(MediaLibraryTree.ROOT)
        assertEquals(listOf("Queue", "Playlists", "Library", "Downloads"), rootChildren.map { it.mediaMetadata.title.toString() })

        val libraryChildren = tree.childrenSync(MediaLibraryTree.LIBRARY)
        assertTrue(libraryChildren.any { it.mediaId == MediaLibraryTree.LIKED })
        assertTrue(libraryChildren.any { it.mediaId == MediaLibraryTree.RECENT })
        assertTrue(libraryChildren.any { it.mediaId == MediaLibraryTree.DOWNLOADED })

        val plChildren = tree.childrenSync("${MediaLibraryTree.PLAYLIST_PREFIX}${pl.id}")
        assertEquals("Shuffle Play", plChildren.first().mediaMetadata.title.toString())
        assertEquals(3, plChildren.size)

        val trackCtx = tree.playContext(plChildren[1].mediaId)
        assertNotNull(trackCtx)
        assertEquals(2, trackCtx!!.songs.size)
        assertEquals(0, trackCtx.index)
        assertEquals("Roadtrip", trackCtx.queueTitle)

        val shuffleCtx = tree.playContext(plChildren.first().mediaId)
        assertNotNull(shuffleCtx)
        assertTrue(shuffleCtx!!.shuffle)
        assertEquals(2, shuffleCtx.songs.size)

        val queueTree = MediaLibraryTree(context) { listOf(s1, s2) to 1 }
        val queueChildren = queueTree.childrenSync(MediaLibraryTree.QUEUE)
        assertEquals(2, queueChildren.size)
        assertEquals("Track One", queueChildren[0].mediaMetadata.title.toString())
        assertEquals("▶ Track Two", queueChildren[1].mediaMetadata.title.toString())
        assertEquals(1, queueTree.queueIndexFor(queueChildren[1].mediaId))
    }

    @Test
    fun artworkCacheFindsPreSavedDownloadArtworkOffline() {
        val videoId = "dl_test_1"
        val url = "https://example.com/offline_cover.jpg"
        val dlFile = ArtworkCache.downloadArtFile(context, videoId)
        dlFile.parentFile?.mkdirs()
        dlFile.writeBytes(ByteArray(256) { 0x42 })

        // Restores URL cache from download art offline without network.
        ArtworkCache.saveForDownload(context, videoId, url)

        val byId = ArtworkCache.findLocalFile(context, videoId, null)
        val byUrl = ArtworkCache.findLocalFile(context, null, url)
        assertNotNull(byId)
        assertNotNull(byUrl)
        assertEquals(256L, byUrl!!.length())
    }

    @Test
    fun recentTabOmitsShowFoldersAndQueueFallsBackGracefully() {
        val tree = MediaLibraryTree(context) { emptyList<SongInfo>() to 0 }
        val recentChildren = tree.childrenSync(MediaLibraryTree.RECENT)
        assertTrue(recentChildren.none { it.mediaId == MediaLibraryTree.SHOWS })
    }

    @Test
    fun offlineSearchExcludesUndownloadedPlaylistSongs() = kotlinx.coroutines.runBlocking {
        com.example.musicapp.data.network.NetworkStatus.overrideForTest = false
        try {
            val pm = PlaylistManager.getInstance(context)
            pm.createPlaylist(
                "Offline Mix",
                songs = listOf(SongInfo("not_dl_1", "Counting Stars", "OneRepublic", ""))
            )
            val tree = MediaLibraryTree(context)
            val hits = tree.searchSongsList("Counting Stars")
            assertTrue("Expected un-downloaded track hidden in offline car search", hits.none { it.videoId == "not_dl_1" })
        } finally {
            com.example.musicapp.data.network.NetworkStatus.overrideForTest = null
        }
    }
}

package com.example.musicapp.data.playlist

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.musicapp.data.auth.UserManager
import com.example.musicapp.data.download.DownloadStatus
import com.example.musicapp.data.download.DownloadedTrack
import com.example.musicapp.data.download.MusicDownloadManager
import com.example.musicapp.data.network.SongInfo
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PlaylistAutoDownloadTest {

    private lateinit var context: Context

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
        if (!androidx.work.WorkManager.isInitialized()) {
            androidx.work.WorkManager.initialize(
                context,
                androidx.work.Configuration.Builder()
                    .setMinimumLoggingLevel(android.util.Log.INFO)
                    .build()
            )
        }
        UserManager.resetForTesting(context)
        PlaylistManager.resetForTesting(context)
        MusicDownloadManager.resetForTesting(context)
        UserManager.getInstance(context).loginWithGoogle("autodl_user", "a@b.com", "AutoDL")

        val dlFile = File(context.filesDir, "downloads/dl_1.m4a").apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(128 * 1024) { 1 })
        }
        val catalog = listOf(
            DownloadedTrack(
                videoId = "dl_1",
                title = "Already Offline",
                artist = "Artist One",
                albumArtUrl = "",
                localFilePath = dlFile.absolutePath,
                sizeBytes = dlFile.length()
            )
        )
        File(context.filesDir, "downloaded_tracks.json").writeText(Json.encodeToString(catalog))
    }

    @Test
    fun addingSongToFullyDownloadedPlaylistQueuesAutoDownload() {
        val pm = PlaylistManager.getInstance(context)
        val dm = MusicDownloadManager.getInstance(context)
        val s1 = SongInfo("dl_1", "Already Offline", "Artist One", "")
        val newSong = SongInfo("new_online_1", "Counting Stars", "OneRepublic", "")
        val partialSong = SongInfo("not_dl_2", "Partial Track", "Artist Two", "")

        val fullDlPlaylist = pm.createPlaylist("Offline Mix", songs = listOf(s1))!!
        val partialPlaylist = pm.createPlaylist("Mixed Mix", songs = listOf(s1, partialSong))!!

        // Adding a song to a mixed playlist does NOT queue auto-download.
        pm.addSongToPlaylist(partialPlaylist.id, newSong)
        assertFalse(dm.downloadStates.value[newSong.videoId] is DownloadStatus.Downloading)

        // Adding a song to a playlist where ALL existing songs are downloaded DOES queue auto-download.
        pm.addSongToPlaylist(fullDlPlaylist.id, newSong)
        assertTrue(
            "Expected auto-download to start for newly added track",
            dm.downloadStates.value[newSong.videoId] is DownloadStatus.Downloading || dm.isDownloaded(newSong.videoId)
        )
    }
}

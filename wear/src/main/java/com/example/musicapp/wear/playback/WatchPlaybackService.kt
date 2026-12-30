package com.example.musicapp.wear.playback

import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Bundle
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.FileDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.example.musicapp.data.network.OkHttpDownloader
import com.example.musicapp.data.network.SongInfo
import com.example.musicapp.data.provider.ProviderRouter
import com.example.musicapp.data.provider.StreamQuality
import com.example.musicapp.data.provider.StreamResult
import com.example.musicapp.wear.data.WatchDownloads
import com.example.musicapp.wear.data.WatchLibrary
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException

/**
 * The watch's own player: plays to Bluetooth headphones or watch speaker, keeps playing
 * with the screen off, and plays downloaded songs cleanly offline.
 */
@UnstableApi
class WatchPlaybackService : MediaSessionService() {
    private var session: MediaSession? = null
    var player: ExoPlayer? = null
        private set

    override fun onCreate() {
        super.onCreate()
        currentInstance = this
        val exo = ExoPlayer.Builder(this)
            .setMediaSourceFactory(DefaultMediaSourceFactory(this).setDataSourceFactory(TrackSourceFactory()))
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(),
                true
            )
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()
        player = exo

        runCatching {
            val dev = com.example.musicapp.wear.audio.WatchAudioDeviceManager.get(this).activeDeviceInfo()
            exo.setPreferredAudioDevice(dev)
        }

        exo.addListener(object : androidx.media3.common.Player.Listener {
            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                android.util.Log.e("WatchPlayback", "Player error: ${error.message}", error)
            }
        })
        session = MediaSession.Builder(this, exo)
            .setCallback(object : MediaSession.Callback {
                override fun onAddMediaItems(
                    mediaSession: MediaSession,
                    controller: MediaSession.ControllerInfo,
                    mediaItems: MutableList<MediaItem>
                ) = com.google.common.util.concurrent.Futures.immediateFuture(mediaItems.map { item ->
                    if (item.localConfiguration != null) item else toMediaItem(songOf(item))
                }.toMutableList())
            })
            .build()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

    override fun onDestroy() {
        if (currentInstance == this) currentInstance = null
        session?.run { player.release(); release() }
        player = null
        session = null
        super.onDestroy()
    }

    private fun isOnline(): Boolean = runCatching {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return@runCatching true
        val net = cm.activeNetwork ?: return@runCatching false
        val caps = cm.getNetworkCapabilities(net) ?: return@runCatching false
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }.getOrDefault(true)

    /** Resolves `rivara://` items to downloaded files or fresh streams over OkHttp. */
    private inner class TrackSourceFactory : DataSource.Factory {
        private val okHttpFactory = OkHttpDataSource.Factory(OkHttpDownloader.SHARED_CLIENT)
            .setUserAgent(OkHttpDownloader.DESKTOP_USER_AGENT)

        override fun createDataSource(): DataSource = object : DataSource {
            private var delegate: DataSource? = null
            private val listeners = mutableListOf<TransferListener>()

            override fun addTransferListener(transferListener: TransferListener) {
                listeners += transferListener
            }

            override fun open(dataSpec: DataSpec): Long {
                val uri = dataSpec.uri
                if (uri.scheme != "rivara") {
                    val src = okHttpFactory.createDataSource()
                    listeners.forEach(src::addTransferListener)
                    delegate = src
                    return src.open(dataSpec)
                }

                val id = uri.getQueryParameter("id").orEmpty()
                val title = uri.getQueryParameter("t").orEmpty()
                val artist = uri.getQueryParameter("a").orEmpty()
                val duration = uri.getQueryParameter("d")?.toLongOrNull() ?: 0L
                val local = WatchDownloads.get(this@WatchPlaybackService).file(id)
                if (local != null) {
                    val src = FileDataSource()
                    listeners.forEach(src::addTransferListener)
                    delegate = src
                    return src.open(dataSpec.buildUpon().setUri(Uri.fromFile(local)).build())
                }

                if (!isOnline()) {
                    throw IOException("Offline: \"$title\" isn't downloaded on watch.")
                }

                val epUrl = uri.getQueryParameter("ep")
                if (!epUrl.isNullOrBlank()) {
                    val src = okHttpFactory.createDataSource()
                    listeners.forEach(src::addTransferListener)
                    delegate = src
                    return src.open(dataSpec.buildUpon().setUri(Uri.parse(epUrl)).build())
                }

                val resolved = runBlocking {
                    withTimeoutOrNull(14_000) {
                        ProviderRouter.shared.resolveStream(id, title, artist, duration, quality = StreamQuality.NORMAL)
                    }
                } as? StreamResult.Success
                    ?: throw IOException("Couldn't find a playable source for \"$title\".")

                val primarySource = okHttpFactory.createDataSource()
                listeners.forEach(primarySource::addTransferListener)
                return try {
                    delegate = primarySource
                    primarySource.open(dataSpec.buildUpon().setUri(Uri.parse(resolved.streamUrl)).build())
                } catch (firstErr: Exception) {
                    runCatching { primarySource.close() }
                    ProviderRouter.shared.invalidateCache(id, title, artist)
                    val fallback = runBlocking {
                        withTimeoutOrNull(12_000) {
                            ProviderRouter.shared.resolveStream(
                                id, title, artist, duration,
                                excludedProviders = setOf(resolved.providerName),
                                quality = StreamQuality.NORMAL
                            )
                        }
                    } as? StreamResult.Success ?: throw firstErr

                    val fallbackSource = okHttpFactory.createDataSource()
                    listeners.forEach(fallbackSource::addTransferListener)
                    delegate = fallbackSource
                    fallbackSource.open(dataSpec.buildUpon().setUri(Uri.parse(fallback.streamUrl)).build())
                }
            }

            override fun read(buffer: ByteArray, offset: Int, length: Int) = delegate?.read(buffer, offset, length) ?: -1
            override fun getUri(): Uri? = delegate?.uri
            override fun close() {
                delegate?.close()
                delegate = null
            }
        }
    }

    companion object {
        private const val EXTRA_SONG = "song"
        private var currentInstance: WatchPlaybackService? = null

        fun setPreferredAudioDevice(device: android.media.AudioDeviceInfo?) {
            runCatching { currentInstance?.player?.setPreferredAudioDevice(device) }
        }

        fun toMediaItem(song: SongInfo): MediaItem {
            val uri = Uri.Builder().scheme("rivara").authority("track")
                .appendQueryParameter("id", song.videoId)
                .appendQueryParameter("t", song.title)
                .appendQueryParameter("a", song.artist)
                .appendQueryParameter("d", song.durationSeconds.toString())
                .apply { if (song.isEpisode && !song.audioStreamUrl.isNullOrBlank()) appendQueryParameter("ep", song.audioStreamUrl) }
                .build()
            val meta = MediaMetadata.Builder()
                .setTitle(song.title).setArtist(song.artist)
                .setExtras(Bundle().apply { putString(EXTRA_SONG, WatchLibrary.json.encodeToString(SongInfo.serializer(), song)) })
                .apply { runCatching { if (song.albumArtUrl.isNotBlank()) setArtworkUri(Uri.parse(song.albumArtUrl)) } }
                .build()
            return MediaItem.Builder().setMediaId(song.videoId).setUri(uri).setMediaMetadata(meta).build()
        }

        fun songOf(item: MediaItem): SongInfo =
            item.mediaMetadata.extras?.getString(EXTRA_SONG)?.let { runCatching { WatchLibrary.json.decodeFromString(SongInfo.serializer(), it) }.getOrNull() }
                ?: SongInfo(item.mediaId, item.mediaMetadata.title?.toString().orEmpty(), item.mediaMetadata.artist?.toString().orEmpty(), item.mediaMetadata.artworkUri?.toString().orEmpty())
    }
}

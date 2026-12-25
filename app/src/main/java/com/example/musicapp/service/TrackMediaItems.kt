package com.example.musicapp.service

import android.net.Uri
import android.os.Bundle
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import com.example.musicapp.data.network.SongInfo
import java.util.Collections

/**
 * Converts songs to player items and back.
 *
 * Items carry a `rivara://track?...` URI instead of a real stream URL. The player resolves it
 * to a fresh URL (or a downloaded file) only when it starts loading that item, so a whole
 * playlist can sit in the player's queue without expiring links, and the next track is
 * preloaded for gapless playback.
 */
object TrackMediaItems {
    const val SCHEME = "rivara"
    private const val EXTRA_EPISODE = "rivara_ep"
    private const val EXTRA_LANGUAGE = "rivara_lang"
    private const val EXTRA_RELEASE_DATE = "rivara_date"

    // Keeps full SongInfo in-process without bloating MediaMetadata.extras on every QueueItem
    // (large playlists over MediaSessionCompat Binder have a strict 1 MB transaction limit).
    private val songCache: MutableMap<String, SongInfo> = Collections.synchronizedMap(
        object : LinkedHashMap<String, SongInfo>(256, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, SongInfo>?) = size > 1500
        }
    )

    fun toMediaItem(song: SongInfo): MediaItem = toMediaItem(song, null)

    fun toMediaItem(song: SongInfo, metadataExtras: Bundle?): MediaItem {
        val keepUrl = song.isEpisode ||
            song.audioStreamUrl?.startsWith("file://") == true ||
            song.audioStreamUrl?.startsWith("content://") == true
        val stored = if (keepUrl) song else song.copy(audioStreamUrl = null)
        if (song.videoId.isNotBlank()) {
            songCache[song.videoId] = stored
        }

        val uri = Uri.Builder()
            .scheme(SCHEME)
            .authority("track")
            .appendQueryParameter("id", song.videoId)
            .appendQueryParameter("t", song.title)
            .appendQueryParameter("a", song.artist)
            .appendQueryParameter("d", song.durationSeconds.toString())
            .apply {
                // Podcast enclosures are permanent links; other stream URLs are never used.
                if (song.isEpisode && !song.audioStreamUrl.isNullOrBlank()) appendQueryParameter("ep", song.audioStreamUrl)
            }
            .build()

        val extras = Bundle().apply {
            if (metadataExtras != null) putAll(metadataExtras)
            if (song.isEpisode) putBoolean(EXTRA_EPISODE, true)
            if (song.language.isNotBlank()) putString(EXTRA_LANGUAGE, song.language)
            if (song.releaseDate.isNotBlank()) putString(EXTRA_RELEASE_DATE, song.releaseDate)
        }
        val artworkUri = RivaraArtworkProvider.uriFor(song.videoId, song.albumArtUrl)
        val metadata = MediaMetadata.Builder()
            .setTitle(song.title)
            .setDisplayTitle(song.title)
            .setArtist(song.artist)
            .setSubtitle(song.artist)
            .setAlbumTitle(song.albumName.ifBlank { null })
            .setMediaType(if (song.isEpisode) MediaMetadata.MEDIA_TYPE_PODCAST_EPISODE else MediaMetadata.MEDIA_TYPE_MUSIC)
            .setIsPlayable(true)
            .setIsBrowsable(false)
            .apply { if (!extras.isEmpty) setExtras(extras) }
            .setArtworkUri(artworkUri)
            .apply {
                if (song.durationSeconds > 0L) setDurationMs(song.durationSeconds * 1000L)
            }
            .build()

        return MediaItem.Builder()
            .setMediaId(song.videoId)
            .setUri(uri)
            // Cached audio is keyed by track, not by the (temporary) URL it came from.
            .setCustomCacheKey(song.videoId)
            .setMediaMetadata(metadata)
            .build()
    }

    private const val EXTRA_VIDEO = "rivara_video_id"

    /**
     * The same song, played as its music video ([videoId] on YouTube). Keeps the song's id
     * and metadata, so the queue, likes and history are unaffected by switching.
     */
    fun toVideoItem(song: SongInfo, videoId: String): MediaItem {
        val base = toMediaItem(song)
        val uri = Uri.Builder().scheme(SCHEME).authority("video")
            .appendQueryParameter("id", videoId)
            .appendQueryParameter("t", song.title)
            .appendQueryParameter("a", song.artist)
            .build()
        val extras = Bundle(base.mediaMetadata.extras ?: Bundle()).apply { putString(EXTRA_VIDEO, videoId) }
        return base.buildUpon()
            .setUri(uri)
            .setCustomCacheKey("video:$videoId")
            .setMediaMetadata(base.mediaMetadata.buildUpon().setExtras(extras).build())
            .build()
    }

    /** YouTube video id when [item] is playing as video, else null. */
    fun videoIdOf(item: MediaItem?): String? = item?.mediaMetadata?.extras?.getString(EXTRA_VIDEO)

    /** Video-only and audio-only parts of a video item, merged by the player. */
    fun videoParts(item: MediaItem): Pair<MediaItem, MediaItem>? {
        val uri = item.localConfiguration?.uri ?: return null
        if (uri.scheme != SCHEME || uri.authority != "video") return null
        val id = uri.getQueryParameter("id") ?: return null
        // The merged source reports its first part as the playing item, so the picture part
        // keeps the song's id and metadata (title, artist, artwork, video flag).
        val video = item.buildUpon()
            .setUri(Uri.Builder().scheme(SCHEME).authority("videoonly").appendQueryParameter("id", id).build())
            .setCustomCacheKey("v:$id")
            .build()
        val audio = MediaItem.Builder()
            .setUri(
                Uri.Builder().scheme(SCHEME).authority("track")
                    .appendQueryParameter("id", id)
                    .appendQueryParameter("t", uri.getQueryParameter("t").orEmpty())
                    .appendQueryParameter("a", uri.getQueryParameter("a").orEmpty())
                    .appendQueryParameter("d", "0")
                    .build()
            )
            .setCustomCacheKey(id)
            .build()
        return video to audio
    }

    fun toSong(item: MediaItem): SongInfo {
        val meta = item.mediaMetadata
        val uri = item.localConfiguration?.uri
        val id = uri?.getQueryParameter("id")?.takeIf { it.isNotBlank() } ?: item.mediaId
        songCache[id]?.let { cached ->
            if (cached.title.isNotBlank()) return cached
        }
        val artUri = meta.artworkUri
        val artUrl = when {
            artUri == null -> ""
            artUri.authority == RivaraArtworkProvider.AUTHORITY -> artUri.getQueryParameter("u").orEmpty()
            else -> artUri.toString()
        }
        val extras = meta.extras
        return SongInfo(
            videoId = id,
            title = meta.title?.toString().orEmpty(),
            artist = meta.artist?.toString().orEmpty(),
            albumArtUrl = artUrl,
            audioStreamUrl = uri?.getQueryParameter("ep"),
            albumName = meta.albumTitle?.toString().orEmpty(),
            durationSeconds = uri?.getQueryParameter("d")?.toLongOrNull() ?: 0L,
            releaseDate = extras?.getString(EXTRA_RELEASE_DATE).orEmpty(),
            isEpisode = extras?.getBoolean(EXTRA_EPISODE, false) == true,
            language = extras?.getString(EXTRA_LANGUAGE).orEmpty()
        )
    }

    /** The parts of a `rivara://track` URI the stream resolver needs. */
    data class TrackRef(
        val id: String,
        val title: String,
        val artist: String,
        val durationSeconds: Long,
        val episodeUrl: String?,
        /** True for the picture part of a music video. */
        val videoOnly: Boolean = false
    )

    fun parse(uri: Uri): TrackRef? {
        if (uri.scheme != SCHEME) return null
        val id = uri.getQueryParameter("id")?.takeIf { it.isNotBlank() } ?: return null
        return TrackRef(
            id = id,
            title = uri.getQueryParameter("t").orEmpty(),
            artist = uri.getQueryParameter("a").orEmpty(),
            durationSeconds = uri.getQueryParameter("d")?.toLongOrNull() ?: 0L,
            episodeUrl = uri.getQueryParameter("ep"),
            videoOnly = uri.authority == "videoonly"
        )
    }
}

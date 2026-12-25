package com.example.musicapp.service

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.CommandButton
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaConstants
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import com.example.musicapp.R
import com.example.musicapp.audio.SoundEngine
import com.example.musicapp.data.DefaultDataRepository
import com.example.musicapp.data.auth.UserManager
import com.example.musicapp.data.cache.MediaCacheProvider
import com.example.musicapp.data.download.MusicDownloadManager
import com.example.musicapp.data.history.PlayHistoryManager
import com.example.musicapp.data.network.SongInfo
import com.example.musicapp.data.playlist.PlaylistManager
import com.example.musicapp.data.recommend.RecommendationEngine
import com.example.musicapp.data.settings.SettingsManager
import com.example.musicapp.data.stems.ModelDownloadState
import com.example.musicapp.data.stems.StemConsentSettings
import com.example.musicapp.data.stems.StemModelManager
import com.example.musicapp.data.stems.StemSeparationScheduler
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Owns the player and the whole play queue.
 *
 * The queue lives inside the player (not in a screen's ViewModel), so it survives the app's
 * screens being destroyed, the next track preloads for gapless playback, and lock-screen,
 * Bluetooth, watch and Android Auto controls all see and control the same queue.
 */
@UnstableApi
class PlaybackService : MediaLibraryService() {
    private var session: MediaLibrarySession? = null
    private var player: ExoPlayer? = null
    private lateinit var dataSourceFactory: TrackDataSource.Factory
    private lateinit var queueStore: QueueStore
    private lateinit var library: MediaLibraryTree

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler = Handler(Looper.getMainLooper())

    // Error recovery: first refresh the stream URL on the same provider (e.g. expired/403 YouTube URL),
    // then fall back to an alternate provider, then skip; stop after a run of failures.
    private val refreshTried = mutableSetOf<String>()
    private val fallbackTried = mutableSetOf<String>()
    private var consecutiveFailures = 0

    // Shuffle reorders the queue itself (current song first), so "up next" is always the
    // queue order. The original order is kept to restore when shuffle is turned off.
    private var shuffleEnabled = false
    private var unshuffledIds: List<String> = emptyList()

    private var autoplayJob: Job? = null
    private var tickerJob: Job? = null
    private var lastRecordedItemUid: String? = null
    private var fadeInStartedAtMs = 0L

    // Listening signals for recommendations: how long the current song has actually played.
    private var listening: SongInfo? = null
    private var listenedMs = 0L

    companion object {
        const val ACTION_SET_SHUFFLE = "rivara.SET_SHUFFLE"
        /** Switches the current song between audio and its music video ([EXTRA_VIDEO_ID]). */
        const val ACTION_SET_VIDEO = "rivara.SET_VIDEO"
        const val ACTION_TOGGLE_LIKE = "rivara.TOGGLE_LIKE"
        const val ACTION_TOGGLE_SHUFFLE = "rivara.TOGGLE_SHUFFLE"
        const val ACTION_CYCLE_REPEAT = "rivara.CYCLE_REPEAT"
        const val EXTRA_VIDEO_ID = "video_id"
        const val EXTRA_ENABLED = "enabled"
        const val EXTRA_SHUFFLE = "rivara_shuffle"

        @Volatile
        var isAndroidAutoConnected: Boolean = false
            private set

        private var currentInstance: PlaybackService? = null

        fun setPreferredAudioDevice(device: android.media.AudioDeviceInfo?) {
            runCatching { currentInstance?.player?.setPreferredAudioDevice(device) }
        }
    }

    override fun onCreate() {
        super.onCreate()
        currentInstance = this
        queueStore = QueueStore(this)
        library = MediaLibraryTree(this) { currentQueueSnapshot() }

        val cache = runCatching { MediaCacheProvider.getSimpleCache(this) }.getOrNull()
        val cachedFactory = runCatching { MediaCacheProvider.getCacheDataSourceFactory(this) }.getOrElse {
            androidx.media3.datasource.DefaultDataSource.Factory(
                this,
                DefaultHttpDataSource.Factory().setUserAgent("Mozilla/5.0 (Linux; Android 14; Mobile)").setAllowCrossProtocolRedirects(true)
            )
        }
        dataSourceFactory = TrackDataSource.Factory(applicationContext, DefaultDataRepository(applicationContext), cache, cachedFactory)

        // Rivara's sound engine runs inside the player's audio pipeline, so it works on every
        // device and output (Bluetooth included), not only where Android ships system effects.
        val soundProcessor = SoundEngine.get(this).newProcessor()
        val renderers = object : DefaultRenderersFactory(this) {
            override fun buildAudioSink(
                context: android.content.Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean
            ): androidx.media3.exoplayer.audio.AudioSink = androidx.media3.exoplayer.audio.DefaultAudioSink.Builder(context)
                .setAudioProcessorChain(androidx.media3.exoplayer.audio.DefaultAudioSink.DefaultAudioProcessorChain(soundProcessor))
                .setEnableFloatOutput(true)
                .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                .build()
        }.setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER)
        val exo = ExoPlayer.Builder(this, renderers)
            .setMediaSourceFactory(RivaraMediaSourceFactory(dataSourceFactory, this))
            .setLoadControl(MediaCacheProvider.createLoadControl())
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(),
                /* handleAudioFocus = */ true
            )
            .setHandleAudioBecomingNoisy(true) // pause when headphones are unplugged
            .setWakeMode(C.WAKE_MODE_NETWORK) // keep streaming with the screen off
            .build()
        player = exo

        // Re-apply the output the user pinned in the device picker.
        runCatching { exo.setPreferredAudioDevice(com.example.musicapp.ui.util.AudioDeviceManager.getInstance(this).preferredOutput()) }

        exo.addListener(playerListener)
        exo.addAnalyticsListener(object : androidx.media3.exoplayer.analytics.AnalyticsListener {
            override fun onAudioUnderrun(
                eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime,
                bufferSize: Int,
                bufferSizeMs: Long,
                elapsedSinceLastFeedMs: Long
            ) {
                android.util.Log.w(
                    "RivaraAudioUnderrun",
                    "underrun bufferSize=$bufferSize bufferSizeMs=$bufferSizeMs elapsedSinceLastFeedMs=$elapsedSinceLastFeedMs"
                )
            }
        })

        val sessionIntent = Intent(this, com.example.musicapp.MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = android.app.PendingIntent.getActivity(
            this, 0, sessionIntent,
            android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT
        )

        createNotificationChannel()
        val notificationProvider = androidx.media3.session.DefaultMediaNotificationProvider.Builder(this)
            .setChannelId("playback_channel")
            .build()
            .apply { setSmallIcon(R.drawable.ic_rivara_notification) }
        setMediaNotificationProvider(notificationProvider)

        session = MediaLibrarySession.Builder(this, exo, sessionCallback)
            .setSessionActivity(pendingIntent)
            .setBitmapLoader(RivaraBitmapLoader(this))
            .setMediaButtonPreferences(buildMediaButtonPreferences())
            .build()

        AutoplaySource.provider = { ctx, seeds, exclude, count ->
            RecommendationEngine.getInstance(ctx).radioContinuation(seeds, exclude, count)
        }
        restoreQueue(exo)
        refreshMediaButtonPreferences()
        observeLibraryForAuto()
        startTicker()
    }

    private fun createNotificationChannel() {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            val manager = getSystemService(android.app.NotificationManager::class.java)
            val channel = android.app.NotificationChannel("playback_channel", "Music Playback", android.app.NotificationManager.IMPORTANCE_LOW).apply {
                description = "Music playback controls"
                setShowBadge(false)
            }
            manager?.createNotificationChannel(channel)
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? = session

    // ---------------------------------------------------------------- session callback

    private val sessionCallback = object : MediaLibrarySession.Callback {
        override fun onConnect(session: MediaSession, controller: MediaSession.ControllerInfo): MediaSession.ConnectionResult {
            val sessionCommands = MediaSession.ConnectionResult.DEFAULT_SESSION_AND_LIBRARY_COMMANDS.buildUpon()
                .add(SessionCommand(ACTION_SET_SHUFFLE, Bundle.EMPTY))
                .add(SessionCommand(ACTION_SET_VIDEO, Bundle.EMPTY))
                .add(SessionCommand(ACTION_TOGGLE_LIKE, Bundle.EMPTY))
                .add(SessionCommand(ACTION_TOGGLE_SHUFFLE, Bundle.EMPTY))
                .add(SessionCommand(ACTION_CYCLE_REPEAT, Bundle.EMPTY))
                .build()
            val playerCommands = Player.Commands.Builder()
                .addAllCommands()
                .build()
            return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                .setAvailablePlayerCommands(playerCommands)
                .setAvailableSessionCommands(sessionCommands)
                .setMediaButtonPreferences(buildMediaButtonPreferences())
                .build()
        }

        override fun onPostConnect(session: MediaSession, controller: MediaSession.ControllerInfo) {
            updateAutoConnectionState()
            publishExtras()
            refreshMediaButtonPreferences()
        }

        override fun onDisconnected(session: MediaSession, controller: MediaSession.ControllerInfo) {
            updateAutoConnectionState()
        }

        override fun onCustomCommand(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
            customCommand: SessionCommand,
            args: Bundle
        ): ListenableFuture<SessionResult> {
            when (customCommand.customAction) {
                ACTION_SET_SHUFFLE -> {
                    setShuffle(args.getBoolean(EXTRA_ENABLED))
                    return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                }
                ACTION_SET_VIDEO -> {
                    setVideo(args.getBoolean(EXTRA_ENABLED), args.getString(EXTRA_VIDEO_ID))
                    return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                }
                ACTION_TOGGLE_LIKE -> {
                    toggleCurrentLike()
                    return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                }
                ACTION_TOGGLE_SHUFFLE -> {
                    setShuffle(!shuffleEnabled)
                    return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                }
                ACTION_CYCLE_REPEAT -> {
                    cycleRepeatMode()
                    return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                }
            }
            return super.onCustomCommand(session, controller, customCommand, args)
        }

        // Items arriving from controllers lose their URI/cache key over IPC; rebuild them.
        override fun onAddMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>
        ): ListenableFuture<MutableList<MediaItem>> =
            Futures.immediateFuture(mediaItems.map { rebuild(it) }.toMutableList())

        override fun onPlaybackResumption(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            val saved = queueStore.load()
                ?: return Futures.immediateFailedFuture(UnsupportedOperationException("Nothing to resume"))
            player?.playlistMetadata = MediaMetadata.Builder().setTitle("Up Next").build()
            return Futures.immediateFuture(
                MediaSession.MediaItemsWithStartPosition(
                    saved.songs.map { TrackMediaItems.toMediaItem(it) },
                    saved.index.coerceIn(0, saved.songs.lastIndex),
                    saved.positionMs
                )
            )
        }

        // Browse tree for Android Auto and other media browsers.
        override fun onGetLibraryRoot(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            params: LibraryParams?
        ): ListenableFuture<LibraryResult<MediaItem>> {
            if (params?.isRecent == true) {
                return Futures.immediateFuture(LibraryResult.ofItem(library.recentRoot(), params))
            }
            val rootExtras = Bundle(params?.extras ?: Bundle()).apply {
                putBoolean("android.media.browse.SEARCH_SUPPORTED", true)
                putBoolean("android.media.browse.CONTENT_STYLE_SUPPORTED", true)
                putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_BROWSABLE, MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_GRID_ITEM)
                putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_PLAYABLE, MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM)
                putBoolean(MediaConstants.EXTRAS_KEY_SLOT_RESERVATION_SEEK_TO_NEXT, true)
                putBoolean(MediaConstants.EXTRAS_KEY_SLOT_RESERVATION_SEEK_TO_PREV, true)
            }
            val rootParams = LibraryParams.Builder()
                .setRecent(params?.isRecent == true)
                .setOffline(params?.isOffline == true)
                .setSuggested(params?.isSuggested == true)
                .setExtras(rootExtras)
                .build()
            return Futures.immediateFuture(LibraryResult.ofItem(library.root(), rootParams))
        }

        override fun onGetChildren(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            parentId: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
            val future = SettableFuture.create<LibraryResult<ImmutableList<MediaItem>>>()
            scope.launch {
                val children = runCatching {
                    withContext(Dispatchers.IO) {
                        if (library.isAsyncFolder(parentId)) library.childrenAsync(parentId)
                        else library.childrenSync(parentId)
                    }
                }.getOrDefault(emptyList())
                future.set(LibraryResult.ofItemList(slicePage(children, page, pageSize), params))
            }
            return future
        }

        override fun onGetItem(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            mediaId: String
        ): ListenableFuture<LibraryResult<MediaItem>> {
            val item = runCatching { library.item(mediaId) }.getOrNull()
            return Futures.immediateFuture(
                if (item != null) LibraryResult.ofItem(item, null) else LibraryResult.ofError(LibraryResult.RESULT_ERROR_BAD_VALUE)
            )
        }

        override fun onSearch(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            query: String,
            params: LibraryParams?
        ): ListenableFuture<LibraryResult<Void>> {
            val future = SettableFuture.create<LibraryResult<Void>>()
            scope.launch {
                val items = runCatching { withContext(Dispatchers.IO) { library.search(query) } }.getOrDefault(emptyList())
                session.notifySearchResultChanged(browser, query, items.size, params)
                future.set(LibraryResult.ofVoid(params))
            }
            return future
        }

        override fun onGetSearchResult(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            query: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
            val cached = library.cachedSearch(query)
            if (cached.isNotEmpty()) {
                return Futures.immediateFuture(LibraryResult.ofItemList(slicePage(cached, page, pageSize), params))
            }
            val future = SettableFuture.create<LibraryResult<ImmutableList<MediaItem>>>()
            scope.launch {
                val items = runCatching { withContext(Dispatchers.IO) { library.search(query) } }.getOrDefault(emptyList())
                future.set(LibraryResult.ofItemList(slicePage(items, page, pageSize), params))
            }
            return future
        }

        // Tapping a song or Shuffle Play in Android Auto plays it in the context of its list,
        // and Google Assistant / car voice queries arrive via requestMetadata.searchQuery.
        override fun onSetMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>,
            startIndex: Int,
            startPositionMs: Long
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            val voiceQuery = mediaItems.firstOrNull()?.requestMetadata?.searchQuery?.takeIf { it.isNotBlank() }
            if (voiceQuery != null) {
                val future = SettableFuture.create<MediaSession.MediaItemsWithStartPosition>()
                scope.launch {
                    val hits = withContext(Dispatchers.IO) { library.searchSongsList(voiceQuery) }
                    val top = hits.firstOrNull()
                    if (top == null) {
                        future.setException(UnsupportedOperationException("No results for $voiceQuery"))
                        return@launch
                    }
                    val radio = if (com.example.musicapp.data.network.NetworkStatus.isOnline(applicationContext)) {
                        withContext(Dispatchers.IO) {
                            runCatching { RecommendationEngine.getInstance(applicationContext).songRadio(top, 20) }
                                .getOrDefault(listOf(top))
                        }.ifEmpty { listOf(top) }
                    } else listOf(top)
                    shuffleEnabled = false
                    publishExtras()
                    refreshMediaButtonPreferences()
                    player?.playlistMetadata = MediaMetadata.Builder().setTitle("Search: $voiceQuery").build()
                    future.set(MediaSession.MediaItemsWithStartPosition(radio.map { TrackMediaItems.toMediaItem(it) }, 0, 0L))
                }
                return future
            }

            if (mediaItems.size == 1) {
                val mediaId = mediaItems[0].mediaId
                library.queueIndexFor(mediaId)?.let { idx ->
                    val p = player
                    if (p != null && idx in 0 until p.mediaItemCount) {
                        val existing = (0 until p.mediaItemCount).map { p.getMediaItemAt(it) }
                        if (p.playlistMetadata.title.isNullOrBlank()) {
                            p.playlistMetadata = MediaMetadata.Builder().setTitle("Queue").build()
                        }
                        return Futures.immediateFuture(MediaSession.MediaItemsWithStartPosition(existing, idx, 0L))
                    }
                }
                library.playContext(mediaId)?.let { ctx ->
                    shuffleEnabled = ctx.shuffle
                    publishExtras()
                    refreshMediaButtonPreferences()
                    player?.playlistMetadata = MediaMetadata.Builder().setTitle(ctx.queueTitle).build()
                    return Futures.immediateFuture(
                        MediaSession.MediaItemsWithStartPosition(ctx.songs.map { TrackMediaItems.toMediaItem(it) }, ctx.index, 0L)
                    )
                }
            }
            if (player?.playlistMetadata?.title.isNullOrBlank()) {
                player?.playlistMetadata = MediaMetadata.Builder().setTitle("Queue").build()
            }
            return super.onSetMediaItems(mediaSession, controller, mediaItems.map { rebuild(it) }.toMutableList(), startIndex, startPositionMs)
        }
    }

    private fun slicePage(items: List<MediaItem>, page: Int, pageSize: Int): ImmutableList<MediaItem> {
        val safeSize = pageSize.coerceAtLeast(1)
        val from = (page.coerceAtLeast(0) * safeSize).coerceAtMost(items.size)
        val to = (from + safeSize).coerceAtMost(items.size)
        return ImmutableList.copyOf(items.subList(from, to))
    }

    private fun rebuild(item: MediaItem): MediaItem =
        if (item.localConfiguration != null) item else TrackMediaItems.toMediaItem(TrackMediaItems.toSong(item))

    // ---------------------------------------------------------------- song / video switch

    /** While on, each new song switches to its music video when one exists. */
    private var videoMode = false
    private var videoLookup: Job? = null

    private fun setVideo(enabled: Boolean, videoId: String?) {
        videoMode = enabled
        val p = player ?: return
        val item = p.currentMediaItem ?: return
        val playingVideo = TrackMediaItems.videoIdOf(item)
        when {
            enabled && videoId != null && playingVideo != videoId -> swapCurrent(TrackMediaItems.toVideoItem(TrackMediaItems.toSong(item), videoId))
            !enabled && playingVideo != null -> swapCurrent(TrackMediaItems.toMediaItem(TrackMediaItems.toSong(item)))
        }
    }

    /** Replaces the current item in place, keeping position and play state. */
    private fun swapCurrent(replacement: MediaItem) {
        val p = player ?: return
        val index = p.currentMediaItemIndex
        val position = p.currentPosition
        val wasPlaying = p.playWhenReady
        p.replaceMediaItem(index, replacement)
        p.seekTo(index, position)
        p.playWhenReady = wasPlaying
    }

    /** In video mode, a new song switches to its video as soon as one is found. */
    private fun followVideoMode(item: MediaItem?) {
        videoLookup?.cancel()
        if (!videoMode || item == null || TrackMediaItems.videoIdOf(item) != null) return
        val song = TrackMediaItems.toSong(item)
        videoLookup = scope.launch {
            val id = withContext(Dispatchers.IO) { runCatching { com.example.musicapp.data.catalog.VideoMatch.find(song) }.getOrNull() } ?: return@launch
            com.example.musicapp.data.catalog.VideoMatch.prefetch(id)
            if (videoMode && player?.currentMediaItem?.mediaId == item.mediaId) setVideo(true, id)
        }
    }

    // ---------------------------------------------------------------- player listener

    private val playerListener = object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState == Player.STATE_READY) consecutiveFailures = 0
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (!isPlaying) saveQueue()
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            finishListen(reason)
            listening = mediaItem?.let(TrackMediaItems::toSong)
            listenedMs = 0L
            fadeInStartedAtMs = if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) System.currentTimeMillis() else 0L
            player?.volume = if (fadeInStartedAtMs > 0 && crossfadeMs() > 0) 0f else 1f
            recordPlay(mediaItem)
            val song = mediaItem?.let(TrackMediaItems::toSong)
            com.example.musicapp.audio.SoundEngine.get(this@PlaybackService)
                .onTrackChanged(
                    trackKey = "${mediaItem?.mediaId.orEmpty()}|${song?.title.orEmpty()}|${song?.artist.orEmpty()}",
                    trackId = mediaItem?.mediaId.orEmpty(),
                    title = song?.title.orEmpty(),
                    artist = song?.artist.orEmpty(),
                    initialPosMs = player?.currentPosition?.coerceAtLeast(0L) ?: 0L
                )
            maybeExtendWithAutoplay()
            followVideoMode(mediaItem)
            refreshMediaButtonPreferences()
            notifyQueueChanged()
            saveQueue()
            syncAutoStemQueue()
        }

        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int
        ) {
            if (reason == Player.DISCONTINUITY_REASON_SEEK || reason == Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT) {
                com.example.musicapp.audio.SoundEngine.get(this@PlaybackService)
                    .onPlaybackSeek(newPosition.mediaItem?.mediaId.orEmpty(), newPosition.positionMs.coerceAtLeast(0L))
            }
        }

        override fun onTimelineChanged(timeline: androidx.media3.common.Timeline, reason: Int) {
            val p = player
            if (p != null && p.mediaItemCount > 0 && p.playlistMetadata.title.isNullOrBlank()) {
                p.playlistMetadata = MediaMetadata.Builder().setTitle("Queue").build()
            }
            if (reason == Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED) {
                maybeExtendWithAutoplay()
                notifyQueueChanged()
                saveQueue()
                syncAutoStemQueue()
            }
        }

        override fun onRepeatModeChanged(repeatMode: Int) {
            refreshMediaButtonPreferences()
            saveQueue()
        }

        override fun onPlayerError(error: PlaybackException) = recoverFromError(error)
    }

    private fun recoverFromError(error: PlaybackException) {
        val p = player ?: return
        val item = p.currentMediaItem ?: return
        val id = item.mediaId
        android.util.Log.w("PlaybackService", "Playback error on $id: ${error.errorCodeName}", error)
        val unavailable = generateSequence<Throwable>(error) { it.cause }.any { it is TrackUnavailableException }

        val offline = !com.example.musicapp.data.network.NetworkStatus.isOnline(this)
        if (unavailable || offline) {
            // Never retry remote providers or skip blindly through un-downloaded songs when offline.
            consecutiveFailures++
            val title = item.mediaMetadata.title ?: "this song"
            if (offline) {
                val hasDownloadedNext = (p.currentMediaItemIndex + 1 until p.mediaItemCount).any { idx ->
                    MusicDownloadManager.getInstance(this).isDownloaded(p.getMediaItemAt(idx).mediaId)
                }
                if (!hasDownloadedNext || consecutiveFailures >= 5) {
                    toast("Offline: only downloaded songs can play.")
                    consecutiveFailures = 0
                    p.pause()
                    return
                }
                toast("\"$title\" isn't downloaded. Skipping.")
                p.seekToNextMediaItem()
                p.prepare()
                p.play()
                return
            }
        }

        // 1. Fresh re-extraction on same provider (fixes transient 403/timeout on YouTube-only tracks).
        if (!unavailable && !offline && refreshTried.add(id)) {
            dataSourceFactory.refreshRequested += id
            runCatching { MediaCacheProvider.getSimpleCache(this).removeResource(id) }
            p.prepare()
            p.play()
            return
        }

        // 2. Alternate provider fallback (and drop any partially cached bytes).
        if (!unavailable && !offline && fallbackTried.add(id)) {
            dataSourceFactory.fallbackRequested += id
            runCatching { MediaCacheProvider.getSimpleCache(this).removeResource(id) }
            p.prepare()
            p.play()
            return
        }

        // 3. Skip it.
        consecutiveFailures++
        val title = item.mediaMetadata.title ?: "this song"
        if (consecutiveFailures >= 5 || !p.hasNextMediaItem()) {
            toast(if (offline) "Offline: only downloaded songs can play." else "Couldn't play \"$title\".")
            consecutiveFailures = 0
            return
        }
        toast(if (offline) "\"$title\" isn't downloaded. Skipping." else "Couldn't play \"$title\". Skipping.")
        p.seekToNextMediaItem()
        p.prepare()
        p.play()
    }

    // ---------------------------------------------------------------- shuffle

    private fun setShuffle(enabled: Boolean) {
        val p = player ?: return
        if (enabled == shuffleEnabled) return
        val count = p.mediaItemCount
        val current = p.currentMediaItemIndex
        if (count > 1 && current >= 0) {
            val items = (0 until count).map { p.getMediaItemAt(it) }
            if (enabled) {
                unshuffledIds = items.map { it.mediaId }
                val others = items.filterIndexed { i, _ -> i != current }.shuffled()
                if (current > 0) p.removeMediaItems(0, current)
                p.replaceMediaItems(1, p.mediaItemCount, others)
            } else {
                val position = unshuffledIds.withIndex().associate { (i, id) -> id to i }
                val currentItem = items[current]
                // Stable sort: songs added after shuffling keep their relative order at the end.
                val ordered = items.withIndex()
                    .sortedWith(compareBy({ position[it.value.mediaId] ?: Int.MAX_VALUE }, { it.index }))
                    .map { it.value }
                val target = ordered.indexOfFirst { it === currentItem }.coerceAtLeast(0)
                if (current > 0) p.removeMediaItems(0, current)
                p.replaceMediaItems(1, p.mediaItemCount, ordered.drop(target + 1))
                if (target > 0) p.addMediaItems(0, ordered.take(target))
            }
        }
        shuffleEnabled = enabled
        publishExtras()
        refreshMediaButtonPreferences()
        saveQueue()
    }

    private fun publishExtras() {
        session?.setSessionExtras(
            Bundle().apply {
                putBoolean(EXTRA_SHUFFLE, shuffleEnabled)
                putBoolean(MediaConstants.EXTRAS_KEY_SLOT_RESERVATION_SEEK_TO_NEXT, true)
                putBoolean(MediaConstants.EXTRAS_KEY_SLOT_RESERVATION_SEEK_TO_PREV, true)
            }
        )
    }

    private fun currentQueueSnapshot(): Pair<List<SongInfo>, Int> {
        val p = player
        if (p != null && p.mediaItemCount > 0) {
            val songs = (0 until p.mediaItemCount).map { TrackMediaItems.toSong(p.getMediaItemAt(it)) }
            return songs to p.currentMediaItemIndex.coerceAtLeast(0)
        }
        val saved = queueStore.load()
        return (saved?.songs.orEmpty()) to (saved?.index ?: 0)
    }

    private fun notifyQueueChanged() {
        val count = player?.mediaItemCount ?: 0
        session?.notifyChildrenChanged(MediaLibraryTree.QUEUE, count, null)
    }

    private fun updateAutoConnectionState() {
        val s = session
        val auto = s?.connectedControllers?.any { controller ->
            s.isAutomotiveController(controller) ||
                s.isAutoCompanionController(controller) ||
                controller.packageName.contains("gearhead", ignoreCase = true) ||
                controller.packageName.contains("android.car", ignoreCase = true)
        } == true
        if (auto != isAndroidAutoConnected) {
            isAndroidAutoConnected = auto
            runCatching { com.example.musicapp.ui.util.AudioDeviceManager.getInstance(this).refreshDevices() }
        }
    }

    // ---------------------------------------------------------------- Android Auto controls & live sync

    private fun buildMediaButtonPreferences(): ImmutableList<CommandButton> {
        val currentId = player?.currentMediaItem?.mediaId.orEmpty()
        val liked = currentId.isNotBlank() && PlaylistManager.getInstance(this).isLiked(currentId)
        val repeatMode = player?.repeatMode ?: Player.REPEAT_MODE_OFF

        val shuffleBtn = CommandButton.Builder(
            if (shuffleEnabled) CommandButton.ICON_SHUFFLE_ON else CommandButton.ICON_SHUFFLE_OFF
        )
            .setDisplayName(if (shuffleEnabled) "Shuffle on" else "Shuffle")
            .setSessionCommand(SessionCommand(ACTION_TOGGLE_SHUFFLE, Bundle.EMPTY))
            .setSlots(CommandButton.SLOT_BACK_SECONDARY)
            .build()

        val likeBtn = CommandButton.Builder(
            if (liked) CommandButton.ICON_HEART_FILLED else CommandButton.ICON_HEART_UNFILLED
        )
            .setDisplayName(if (liked) "Liked" else "Like")
            .setSessionCommand(SessionCommand(ACTION_TOGGLE_LIKE, Bundle.EMPTY))
            .setSlots(CommandButton.SLOT_FORWARD_SECONDARY)
            .build()

        val repeatIcon = when (repeatMode) {
            Player.REPEAT_MODE_ONE -> CommandButton.ICON_REPEAT_ONE
            Player.REPEAT_MODE_ALL -> CommandButton.ICON_REPEAT_ALL
            else -> CommandButton.ICON_REPEAT_OFF
        }
        val repeatLabel = when (repeatMode) {
            Player.REPEAT_MODE_ONE -> "Repeat one"
            Player.REPEAT_MODE_ALL -> "Repeat all"
            else -> "Repeat off"
        }
        val repeatBtn = CommandButton.Builder(repeatIcon)
            .setDisplayName(repeatLabel)
            .setSessionCommand(SessionCommand(ACTION_CYCLE_REPEAT, Bundle.EMPTY))
            .setSlots(CommandButton.SLOT_OVERFLOW)
            .build()

        return ImmutableList.of(shuffleBtn, likeBtn, repeatBtn)
    }

    private fun refreshMediaButtonPreferences() {
        val s = session ?: return
        s.setMediaButtonPreferences(buildMediaButtonPreferences())
    }

    private fun toggleCurrentLike() {
        val item = player?.currentMediaItem ?: return
        val song = TrackMediaItems.toSong(item)
        if (UserManager.getInstance(this).currentUser.value.isGuest) {
            toast("Sign in to like songs")
            return
        }
        val nowLiked = PlaylistManager.getInstance(this).toggleLike(song)
        refreshMediaButtonPreferences()
        toast(if (nowLiked) "Added to Liked Songs" else "Removed from Liked Songs")
    }

    private fun cycleRepeatMode() {
        val p = player ?: return
        val next = when (p.repeatMode) {
            Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
            Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
            else -> Player.REPEAT_MODE_OFF
        }
        p.repeatMode = next
        refreshMediaButtonPreferences()
    }

    private fun observeLibraryForAuto() {
        val pm = PlaylistManager.getInstance(this)
        val dm = MusicDownloadManager.getInstance(this)
        scope.launch {
            pm.likedSongs.collect { list ->
                refreshMediaButtonPreferences()
                session?.notifyChildrenChanged(MediaLibraryTree.LIKED, list.size, null)
            }
        }
        scope.launch {
            pm.playlists.collect { list ->
                session?.notifyChildrenChanged(MediaLibraryTree.PLAYLISTS, list.size + 1, null)
            }
        }
        scope.launch {
            dm.downloadedSongs.collect { list ->
                session?.notifyChildrenChanged(MediaLibraryTree.DOWNLOADED, list.size, null)
                syncAutoStemQueue()
            }
        }
        scope.launch {
            var lastBeta = SoundEngine.get(this@PlaybackService).settings.value.experimentalStageBetaEnabled
            syncAutoStemQueue()
            SoundEngine.get(this@PlaybackService).settings.collect { st ->
                if (st.experimentalStageBetaEnabled != lastBeta) {
                    lastBeta = st.experimentalStageBetaEnabled
                    syncAutoStemQueue()
                }
            }
        }
        scope.launch {
            StemConsentSettings.getInstance(this@PlaybackService).consentGranted.collect { granted ->
                if (granted) syncAutoStemQueue()
            }
        }
        scope.launch {
            StemModelManager.getInstance(this@PlaybackService).state.collect { st ->
                if (st is ModelDownloadState.Ready) syncAutoStemQueue()
            }
        }
    }

    private fun syncAutoStemQueue() {
        val (songs, idx) = currentQueueSnapshot()
        val current = songs.getOrNull(idx)
        val upcoming = if (idx + 1 < songs.size) songs.subList(idx + 1, songs.size) else emptyList()
        val beta = SoundEngine.get(this).settings.value.experimentalStageBetaEnabled
        StemSeparationScheduler.updatePlaybackContext(this, beta, current, upcoming)
    }

    // ---------------------------------------------------------------- autoplay

    private fun maybeExtendWithAutoplay() {
        val p = player ?: return
        val settings = SettingsManager.getInstance(this)
        if (!settings.autoplay.value || !com.example.musicapp.data.network.NetworkStatus.isOnline(this)) return
        if (p.repeatMode != Player.REPEAT_MODE_OFF || p.mediaItemCount == 0) return
        // Seed queue immediately for single-track playback (e.g. from search or recents), or extend near end.
        if (p.mediaItemCount > 1 && p.currentMediaItemIndex < p.mediaItemCount - 2) return
        if (autoplayJob?.isActive == true) return

        val queue = (0 until p.mediaItemCount).map { TrackMediaItems.toSong(p.getMediaItemAt(it)) }
        autoplayJob = scope.launch {
            val more = withContext(Dispatchers.IO) {
                runCatching { AutoplaySource.nextSongs(applicationContext, queue.takeLast(5), queue.map { it.videoId }.toSet(), 15) }
                    .getOrDefault(emptyList())
            }
            val current = player ?: return@launch
            if (more.isNotEmpty() && current.repeatMode == Player.REPEAT_MODE_OFF) {
                current.addMediaItems(more.map { TrackMediaItems.toMediaItem(it) })
            }
        }
    }

    // ---------------------------------------------------------------- fades, history, persistence

    private fun crossfadeMs(): Long = SettingsManager.getInstance(this).crossfadeSeconds.value * 1000L

    /** Fades out the end of each song and back in on the next when "Fade between songs" is set. */
    private fun startTicker() {
        tickerJob = scope.launch {
            var sinceSave = 0L
            var sinceStemNudge = 0L
            while (isActive) {
                delay(100)
                val p = player ?: continue
                val fadeMs = crossfadeMs()
                if (p.isPlaying && fadeMs > 0) {
                    val remaining = p.duration - p.currentPosition
                    val fadeOut = if (p.duration > fadeMs * 2 && p.hasNextMediaItem() && remaining in 0..fadeMs) {
                        (remaining.toFloat() / fadeMs).coerceIn(0f, 1f)
                    } else 1f
                    val fadeIn = if (fadeInStartedAtMs > 0) {
                        ((System.currentTimeMillis() - fadeInStartedAtMs).toFloat() / (fadeMs / 2f)).coerceIn(0f, 1f)
                    } else 1f
                    p.volume = minOf(fadeOut, fadeIn)
                    if (fadeIn >= 1f) fadeInStartedAtMs = 0L
                } else if (p.volume != 1f && fadeMs == 0L) {
                    p.volume = 1f
                }
                if (p.isPlaying) {
                    listenedMs += 100
                    SoundEngine.get(this@PlaybackService).updatePlaybackPosition(p.currentPosition.coerceAtLeast(0L))
                }
                sinceSave += 100
                sinceStemNudge += 100
                if (p.isPlaying && sinceSave >= 15_000) {
                    sinceSave = 0
                    saveQueue()
                }
                if (sinceStemNudge >= 60_000) {
                    sinceStemNudge = 0
                    StemSeparationScheduler.nudgeResume(this@PlaybackService)
                }
            }
        }
    }

    /** Logs how the previous song went: finished, skipped early, or partly heard. */
    private fun finishListen(transitionReason: Int?) {
        val song = listening ?: return
        val durationMs = song.durationSeconds * 1000
        val completed = transitionReason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO ||
            transitionReason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT ||
            (durationMs > 0 && listenedMs >= durationMs * 9 / 10)
        val skipped = !completed && transitionReason == Player.MEDIA_ITEM_TRANSITION_REASON_SEEK && listenedMs < 30_000
        if (listenedMs < 3_000 && !skipped) return
        com.example.musicapp.data.recommend.ListeningLog.getInstance(this).record(
            com.example.musicapp.data.recommend.ListenEvent(
                userId = UserManager.getInstance(this).currentUser.value.id,
                videoId = song.videoId,
                title = song.title,
                artist = song.artist,
                language = song.language,
                atMs = System.currentTimeMillis(),
                listenedMs = listenedMs,
                durationMs = durationMs,
                completed = completed,
                skipped = skipped
            )
        )
        com.example.musicapp.data.recommend.RecommendationEngine.getInstance(this).invalidateTaste()
    }

    private fun recordPlay(item: MediaItem?) {
        item ?: return
        val uid = "${item.mediaId}@${System.identityHashCode(item)}"
        if (uid == lastRecordedItemUid) return
        lastRecordedItemUid = uid
        val song = TrackMediaItems.toSong(item)
        val userId = UserManager.getInstance(this).currentUser.value.id
        PlayHistoryManager.getInstance(this).recordPlay(song, userId)
    }

    private fun saveQueue() {
        val p = player ?: return
        if (p.mediaItemCount == 0) {
            queueStore.clear()
            return
        }
        val songs = (0 until p.mediaItemCount).map { TrackMediaItems.toSong(p.getMediaItemAt(it)) }
        queueStore.save(
            SavedQueue(
                songs = songs,
                index = p.currentMediaItemIndex.coerceAtLeast(0),
                positionMs = p.currentPosition.coerceAtLeast(0),
                repeatMode = p.repeatMode,
                shuffle = shuffleEnabled,
                unshuffledIds = unshuffledIds
            )
        )
    }

    private fun restoreQueue(p: ExoPlayer) {
        val saved = queueStore.load()
        if (saved != null && saved.songs.isNotEmpty()) {
            shuffleEnabled = saved.shuffle
            unshuffledIds = saved.unshuffledIds
            p.repeatMode = saved.repeatMode
            p.playlistMetadata = MediaMetadata.Builder().setTitle("Queue").build()
            p.setMediaItems(saved.songs.map { TrackMediaItems.toMediaItem(it) }, saved.index.coerceIn(0, saved.songs.lastIndex), saved.positionMs)
            return
        }
        // Fallback seed so Android Auto / external controllers never connect to an empty player.
        val fallback = PlaylistManager.getInstance(this).likedSongs.value.take(20)
            .ifEmpty { MusicDownloadManager.getInstance(this).downloadedSongs.value.take(20).map { it.toSongInfo() } }
            .ifEmpty {
                val uid = UserManager.getInstance(this).currentUser.value.id
                PlayHistoryManager.getInstance(this).getUserHistory(uid).distinctBy { it.videoId }.take(20)
                    .map { SongInfo(it.videoId, it.title, it.artist, it.albumArtUrl) }
            }
        if (fallback.isNotEmpty()) {
            p.playlistMetadata = MediaMetadata.Builder().setTitle("Queue").build()
            p.setMediaItems(fallback.map { TrackMediaItems.toMediaItem(it) }, 0, 0L)
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        val p = player
        if ((p == null || !p.playWhenReady || p.mediaItemCount == 0) && !isAndroidAutoConnected) {
            stopSelf()
        }
    }

    private fun toast(message: String) {
        mainHandler.post { android.widget.Toast.makeText(applicationContext, message, android.widget.Toast.LENGTH_SHORT).show() }
    }

    override fun onDestroy() {
        finishListen(null)
        saveQueue()
        scope.cancel()
        if (currentInstance === this) currentInstance = null
        session?.run {
            player.release()
            release()
        }
        session = null
        player = null
        super.onDestroy()
    }
}

/** Picks songs to keep playing after the queue ends. Replaced by the recommendation engine. */
object AutoplaySource {
    @Volatile
    var provider: (suspend (android.content.Context, List<SongInfo>, Set<String>, Int) -> List<SongInfo>)? = null

    suspend fun nextSongs(context: android.content.Context, seeds: List<SongInfo>, exclude: Set<String>, count: Int): List<SongInfo> {
        provider?.let { return it(context, seeds, exclude, count) }
        // Basic fallback: more from the last song's artist.
        val seed = seeds.lastOrNull() ?: return emptyList()
        val artist = seed.artist.split(",", "&").first().trim()
        if (artist.isBlank()) return emptyList()
        return com.example.musicapp.data.provider.ProviderRouter.shared.search(artist)
            .filter { it.videoId !in exclude && it.artist.contains(artist, ignoreCase = true) }
            .distinctBy { it.title.lowercase() }
            .take(count)
    }
}

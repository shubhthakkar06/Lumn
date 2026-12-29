package com.example.musicapp.audio

import com.example.musicapp.data.network.SongInfo
import kotlinx.coroutines.flow.StateFlow

enum class RepeatMode {
    OFF,
    ALL,
    ONE
}

data class AudioOutputDevice(
    val id: String,
    val name: String,
    val kind: OutputKind,
    val isDefault: Boolean = false
)

data class PlaybackSnapshot(
    val currentSong: SongInfo? = null,
    val isPlaying: Boolean = false,
    val isBuffering: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val volume: Float = 0.85f,
    val isMuted: Boolean = false,
    val playbackSpeed: Float = 1.0f,
    val queue: List<SongInfo> = emptyList(),
    val currentIndex: Int = -1,
    val shuffleEnabled: Boolean = false,
    val repeatMode: RepeatMode = RepeatMode.OFF,
    val activeDeviceId: String = "default",
    val activeDeviceName: String = "System Default",
    val backendName: String = "ffmpeg",
    val lastError: String? = null
)

/**
 * Platform-neutral playback engine contract implemented by audio backends on Desktop (and testable
 * via contract tests in `:core`).
 */
interface PlaybackEngine {
    val snapshot: StateFlow<PlaybackSnapshot>
    val outputDevices: StateFlow<List<AudioOutputDevice>>

    fun play(song: SongInfo, startPositionMs: Long = 0L, queueContext: List<SongInfo>? = null)
    fun pause()
    fun resume()
    fun togglePlayPause()
    fun seekTo(positionMs: Long)
    fun skipNext()
    fun skipPrevious()

    fun setVolume(volume: Float)
    fun toggleMute()
    fun setPlaybackSpeed(speed: Float)
    fun toggleShuffle()
    fun cycleRepeatMode()
    fun setRepeatMode(mode: RepeatMode)

    fun setQueue(songs: List<SongInfo>, startIndex: Int = 0)
    fun addToQueue(song: SongInfo)
    fun playNextInQueue(song: SongInfo)
    fun reorderQueue(fromIndex: Int, toIndex: Int)
    fun removeFromQueue(index: Int)

    fun setOutputDevice(deviceId: String)
    fun refreshOutputDevices()
    fun release()
}

/**
 * Deterministic queue state helper used by desktop playback and tested directly in `:core:test`.
 */
class PlaybackQueueController {
    private var _queue: List<SongInfo> = emptyList()
    private var _currentIndex: Int = -1
    private var _shuffle: Boolean = false
    private var _repeatMode: RepeatMode = RepeatMode.OFF

    val queue: List<SongInfo> get() = _queue
    val currentIndex: Int get() = _currentIndex
    val currentSong: SongInfo? get() = _queue.getOrNull(_currentIndex)
    val shuffleEnabled: Boolean get() = _shuffle
    val repeatMode: RepeatMode get() = _repeatMode

    fun setQueue(songs: List<SongInfo>, activeSongId: String? = null, startIndex: Int = 0) {
        _queue = songs.toList()
        _currentIndex = when {
            _queue.isEmpty() -> -1
            activeSongId != null -> _queue.indexOfFirst { it.videoId == activeSongId }
                .takeIf { it >= 0 } ?: startIndex.coerceIn(0, _queue.lastIndex)
            else -> startIndex.coerceIn(0, _queue.lastIndex)
        }
    }

    fun selectOrInsert(song: SongInfo, queueContext: List<SongInfo>? = null) {
        if (!queueContext.isNullOrEmpty()) {
            _queue = queueContext.toList()
            val found = _queue.indexOfFirst { it.videoId == song.videoId }
            if (found >= 0) {
                _currentIndex = found
            } else {
                _queue = listOf(song) + _queue
                _currentIndex = 0
            }
            return
        }
        val existing = _queue.indexOfFirst { it.videoId == song.videoId }
        if (existing >= 0) {
            _currentIndex = existing
        } else {
            _queue = listOf(song) + _queue
            _currentIndex = 0
        }
    }

    fun addToEnd(song: SongInfo): Boolean {
        if (_queue.any { it.videoId == song.videoId }) return false
        _queue = _queue + song
        if (_currentIndex < 0) _currentIndex = 0
        return true
    }

    fun insertNext(song: SongInfo) {
        val currentId = currentSong?.videoId
        val mutable = _queue.toMutableList()
        mutable.removeAll { it.videoId == song.videoId }
        val anchor = currentId?.let { id -> mutable.indexOfFirst { it.videoId == id } } ?: -1
        val target = if (anchor >= 0) (anchor + 1).coerceAtMost(mutable.size) else 0
        mutable.add(target, song)
        _queue = mutable
        _currentIndex = if (currentId != null) {
            mutable.indexOfFirst { it.videoId == currentId }.coerceAtLeast(0)
        } else {
            0
        }
    }

    fun reorder(fromIndex: Int, toIndex: Int): Boolean {
        if (fromIndex !in _queue.indices || toIndex !in _queue.indices || fromIndex == toIndex) return false
        val activeId = currentSong?.videoId
        val mutable = _queue.toMutableList()
        val moved = mutable.removeAt(fromIndex)
        mutable.add(toIndex, moved)
        _queue = mutable
        _currentIndex = activeId?.let { id -> mutable.indexOfFirst { it.videoId == id } } ?: _currentIndex
        return true
    }

    fun removeAt(index: Int): SongInfo? {
        if (index !in _queue.indices) return null
        val mutable = _queue.toMutableList()
        val removed = mutable.removeAt(index)
        _queue = mutable
        _currentIndex = when {
            mutable.isEmpty() -> -1
            index < _currentIndex -> (_currentIndex - 1).coerceAtLeast(0)
            index == _currentIndex -> _currentIndex.coerceAtMost(mutable.lastIndex)
            else -> _currentIndex
        }
        return removed
    }

    fun setShuffle(enabled: Boolean) {
        _shuffle = enabled
    }

    fun setRepeatMode(mode: RepeatMode) {
        _repeatMode = mode
    }

    fun nextSong(isPlayable: (SongInfo) -> Boolean = { true }, autoAdvance: Boolean = false): SongInfo? {
        if (_queue.isEmpty()) return null
        if (autoAdvance && _repeatMode == RepeatMode.ONE) {
            return currentSong
        }
        val candidates = _queue.filter(isPlayable).ifEmpty { _queue }
        if (_shuffle && candidates.size > 1) {
            val pool = candidates.filter { it.videoId != currentSong?.videoId }
            val picked = pool.randomOrNull() ?: candidates.first()
            _currentIndex = _queue.indexOfFirst { it.videoId == picked.videoId }
            return picked
        }
        val curInCandidates = candidates.indexOfFirst { it.videoId == currentSong?.videoId }
        val nextCandidateIndex = when {
            curInCandidates >= 0 && curInCandidates + 1 < candidates.size -> curInCandidates + 1
            _repeatMode == RepeatMode.ALL || !autoAdvance -> 0
            else -> return null
        }
        val nextSong = candidates[nextCandidateIndex]
        _currentIndex = _queue.indexOfFirst { it.videoId == nextSong.videoId }
        return nextSong
    }

    fun previousSong(isPlayable: (SongInfo) -> Boolean = { true }): SongInfo? {
        if (_queue.isEmpty()) return null
        val candidates = _queue.filter(isPlayable).ifEmpty { _queue }
        val curInCandidates = candidates.indexOfFirst { it.videoId == currentSong?.videoId }
        val prevCandidateIndex = if (curInCandidates > 0) curInCandidates - 1 else candidates.lastIndex
        val prevSong = candidates[prevCandidateIndex]
        _currentIndex = _queue.indexOfFirst { it.videoId == prevSong.videoId }
        return prevSong
    }
}

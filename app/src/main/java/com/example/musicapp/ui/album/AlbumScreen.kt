package com.example.musicapp.ui.album

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import com.example.musicapp.data.catalog.SaavnCatalog
import com.example.musicapp.data.catalog.YouTubeMusic
import com.example.musicapp.data.network.SongInfo
import com.example.musicapp.data.provider.ProviderRouter
import com.example.musicapp.ui.components.TrackListPage
import com.example.musicapp.ui.main.MainScreenViewModel
import com.example.musicapp.ui.navigation.Screen

/** A real album or movie soundtrack from Saavn or YouTube Music, with every track playable. */
@Composable
fun AlbumScreen(
    screen: Screen.Album,
    viewModel: MainScreenViewModel,
    onBack: () -> Unit,
    onNavigate: (Screen) -> Unit
) {
    var songs by androidx.compose.runtime.remember(screen.effectiveId, screen.title) { mutableStateOf<List<SongInfo>?>(null) }
    var year by rememberSaveable(screen.effectiveId, screen.title) { mutableStateOf("") }
    var resolvedCover by androidx.compose.runtime.remember(screen.effectiveId, screen.title) { mutableStateOf(screen.coverUrl) }
    var resolvedArtist by androidx.compose.runtime.remember(screen.effectiveId, screen.title) { mutableStateOf(screen.artist) }
    LaunchedEffect(screen.effectiveId, screen.title) {
        val id = screen.effectiveId
        var detail = when {
            id.startsWith("MPRE", ignoreCase = true) || id.startsWith("VL", ignoreCase = true) ->
                runCatching { YouTubeMusic.album(id) }.getOrNull()
            id.toLongOrNull() != null && id.toLong() > 0L ->
                runCatching { SaavnCatalog.album(id) }.getOrNull()
                    ?: runCatching { YouTubeMusic.album(id) }.getOrNull()
            else -> null
        }
        if (detail == null && screen.title.isNotBlank()) {
            val q = listOf(screen.title, screen.artist.split(",", "&").first().trim())
                .filter { it.isNotBlank() }.joinToString(" ")
            val saavnHit = runCatching { SaavnCatalog.searchAlbums(q, 5) }.getOrDefault(emptyList())
                .firstOrNull { it.title.equals(screen.title, true) || it.title.contains(screen.title, true) }
            detail = saavnHit?.id?.let { runCatching { SaavnCatalog.album(it) }.getOrNull() }
                ?: runCatching { YouTubeMusic.searchAlbums(q, 5) }.getOrDefault(emptyList())
                    .firstOrNull { it.title.equals(screen.title, true) || it.title.contains(screen.title, true) }
                    ?.id?.let { runCatching { YouTubeMusic.album(it) }.getOrNull() }
        }
        if (detail != null && detail.songs.isNotEmpty()) {
            songs = detail.songs
            year = detail.ref.year
            if (resolvedCover.isBlank()) resolvedCover = detail.ref.imageUrl
            if (resolvedArtist.isBlank()) resolvedArtist = detail.artist
        } else {
            val fallbackQuery = "${screen.title} ${screen.artist.split(",", "&").first().trim()}".trim()
            val found = runCatching { ProviderRouter.shared.search(fallbackQuery) }.getOrDefault(emptyList())
            val titleKey = screen.title.trim()
            songs = found.filter { it.albumName.contains(titleKey, ignoreCase = true) }.ifEmpty { found }
        }
    }
    TrackListPage(
        title = screen.title,
        subtitle = listOf(resolvedArtist, year).filter { it.isNotBlank() }.joinToString(" • "),
        coverUrl = resolvedCover,
        songs = songs,
        viewModel = viewModel,
        onBack = onBack,
        onNavigate = onNavigate,
        numbered = true,
        artistName = resolvedArtist,
        yearSuffix = year
    )
}

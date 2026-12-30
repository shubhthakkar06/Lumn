package com.example.musicapp.ui.search

import kotlinx.coroutines.async
import kotlinx.coroutines.launch

import androidx.compose.foundation.Image
import androidx.compose.ui.res.painterResource
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.musicapp.data.network.SongInfo
import com.example.musicapp.ui.components.TrackArtwork
import com.example.musicapp.ui.main.MainScreenUiState
import com.example.musicapp.ui.main.MainScreenViewModel
import com.example.musicapp.ui.navigation.Screen

@Composable
fun SearchScreen(
    viewModel: MainScreenViewModel,
    onOpenDrawer: () -> Unit,
    onNavigate: (Screen) -> Unit,
    onSongSelected: (SongInfo) -> Unit = {},
    onOpenPlayer: () -> Unit = {}
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val settingsManager = remember { com.example.musicapp.data.settings.SettingsManager.getInstance(context) }
    val appTheme by settingsManager.appTheme.collectAsStateWithLifecycle()
    val themeAccent = remember(appTheme) { com.example.musicapp.theme.AppThemeHelper.getThemeAccent(appTheme) }
    val userManager = remember { com.example.musicapp.data.auth.UserManager.getInstance(context) }
    val currentUser by userManager.currentUser.collectAsStateWithLifecycle()
    val avatarColor = remember(currentUser.avatarColorHex) {
        try { Color(android.graphics.Color.parseColor(currentUser.avatarColorHex)) }
        catch (e: Exception) { Color(0xFFFF5722) }
    }

    val uiState = viewModel.uiState.collectAsStateWithLifecycle().value
    val searchQuery = viewModel.searchQuery.collectAsStateWithLifecycle().value
    val loadingSongVideoId by viewModel.loadingSongVideoId.collectAsStateWithLifecycle()
    val currentSong by viewModel.currentSong.collectAsStateWithLifecycle()
    var selectedFilterChip by remember { mutableStateOf(0) }
    var selectedSongForOptions by remember { mutableStateOf<SongInfo?>(null) }
    val filterChips = listOf("All", "Shows & Episodes", "Artists", "Songs", "Playlists", "Albums", "Genres & Moods")

    // Browse grid: real mood and genre channels.
    var channels by remember { mutableStateOf<List<com.example.musicapp.data.catalog.ChannelRef>>(emptyList()) }
    LaunchedEffect(Unit) {
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            com.example.musicapp.data.provider.ProviderRouter.shared.warmupAsync()
        }
        channels = runCatching { com.example.musicapp.data.catalog.SaavnCatalog.moodChannels() }.getOrDefault(emptyList())
    }
    val categoryPalette = listOf(
        listOf(Color(0xFFE65100), Color(0xFF6A1B9A)), listOf(Color(0xFFC31010), Color(0xFF6B0808)),
        listOf(Color(0xFF1E88E5), Color(0xFF0D47A1)), listOf(Color(0xFF00897B), Color(0xFF004D40)),
        listOf(Color(0xFFD81B60), Color(0xFF880E4F)), listOf(Color(0xFF7E57C2), Color(0xFF311B92))
    )
    val categories = remember(channels) {
        listOf(SearchCategory("Podcasts", "Shows and episodes", categoryPalette[0], "")) +
            channels.mapIndexed { i, ch ->
                SearchCategory(ch.title, ch.kind.replaceFirstChar(Char::titlecase), categoryPalette[(i + 1) % categoryPalette.size], ch.imageUrl)
            }
    }

    // Typed results (artists, albums, playlists, podcasts) for the current query.
    var artistResults by remember { mutableStateOf<List<com.example.musicapp.data.catalog.ArtistRef>>(emptyList()) }
    var albumResults by remember { mutableStateOf<List<com.example.musicapp.data.catalog.AlbumRef>>(emptyList()) }
    var playlistResults by remember { mutableStateOf<List<com.example.musicapp.data.catalog.PlaylistRef>>(emptyList()) }
    var podcastResults by remember { mutableStateOf<List<com.example.musicapp.data.catalog.ShowRef>>(emptyList()) }
    var episodeResults by remember { mutableStateOf<List<com.example.musicapp.data.network.SongInfo>>(emptyList()) }
    LaunchedEffect(searchQuery, selectedFilterChip) {
        val q = searchQuery.trim()
        if (q.isBlank()) {
            artistResults = emptyList()
            albumResults = emptyList()
            playlistResults = emptyList()
            podcastResults = emptyList()
            episodeResults = emptyList()
            return@LaunchedEffect
        }
        if (!com.example.musicapp.data.network.NetworkStatus.isOnline(context)) {
            artistResults = emptyList()
            albumResults = emptyList()
            playlistResults = emptyList()
            podcastResults = emptyList()
            episodeResults = emptyList()
            return@LaunchedEffect
        }
        kotlinx.coroutines.delay(320)
        val qLower = q.lowercase()
        val qJoined = qLower.replace(" ", "")
        kotlinx.coroutines.coroutineScope {
            launch {
                val saavnJob = async {
                    kotlinx.coroutines.withTimeoutOrNull(1_400L) {
                        runCatching { com.example.musicapp.data.catalog.SaavnCatalog.searchArtists(q, 10) }.getOrNull()
                    }.orEmpty()
                }
                val ytJob = async {
                    kotlinx.coroutines.withTimeoutOrNull(3_800L) {
                        runCatching { com.example.musicapp.data.catalog.YouTubeMusic.searchArtists(q, 8) }.getOrNull()
                    }.orEmpty()
                }
                val merged = (ytJob.await() + saavnJob.await())
                    .distinctBy { it.name.trim().lowercase() }
                    .sortedByDescending { a ->
                        val n = a.name.trim().lowercase()
                        val nj = n.replace(" ", "")
                        when {
                            n == qLower || nj == qJoined -> 3
                            n.startsWith(qLower) || qJoined.contains(nj) && nj.length >= 4 -> 2
                            n.contains(qLower) || qLower.contains(n) -> 1
                            else -> 0
                        }
                    }
                artistResults = merged
            }
            launch {
                val saavnJob = async {
                    kotlinx.coroutines.withTimeoutOrNull(1_400L) {
                        runCatching { com.example.musicapp.data.catalog.SaavnCatalog.searchAlbums(q, 12) }.getOrNull()
                    }.orEmpty()
                }
                val ytJob = async {
                    kotlinx.coroutines.withTimeoutOrNull(3_800L) {
                        runCatching { com.example.musicapp.data.catalog.YouTubeMusic.searchAlbums(q, 10) }.getOrNull()
                    }.orEmpty()
                }
                albumResults = (saavnJob.await() + ytJob.await())
                    .distinctBy { "${it.title.trim().lowercase()}|${it.subtitle.trim().lowercase()}" }
            }
            launch {
                playlistResults = kotlinx.coroutines.withTimeoutOrNull(1_300L) {
                    runCatching { com.example.musicapp.data.catalog.SaavnCatalog.searchPlaylists(q, 12) }.getOrNull()
                }.orEmpty()
            }
            launch {
                // Only fetch podcast/show directory & channel episodes when on the Shows tab or when
                // the query looks explicitly podcast/show-oriented, avoiding YouTube channel bursts on song typing.
                val qWords = qLower.split(Regex("\\s+")).filter { it.length > 1 }
                val shouldFetchShows = selectedFilterChip == 1 ||
                    qLower.contains("podcast") || qLower.contains("satsang") || qLower.contains("katha") || qWords.size >= 2
                if (!shouldFetchShows) {
                    podcastResults = emptyList()
                    episodeResults = emptyList()
                    return@launch
                }
                val shows = kotlinx.coroutines.withTimeoutOrNull(1_500L) {
                    runCatching { com.example.musicapp.data.catalog.Shows.search(q, 12) }.getOrNull()
                }.orEmpty()
                podcastResults = shows
                val topLooksLikeShow = shows.firstOrNull()?.title?.lowercase()?.let { t ->
                    qWords.isNotEmpty() && qWords.all { t.contains(it) }
                } == true
                episodeResults = if (selectedFilterChip == 1 || topLooksLikeShow) {
                    shows.firstOrNull()?.let { top ->
                        kotlinx.coroutines.withTimeoutOrNull(1_400L) {
                            runCatching { com.example.musicapp.data.catalog.Shows.detail(top)?.episodes?.take(5) }.getOrNull()
                        }
                    }.orEmpty()
                } else emptyList()
            }
        }
    }
    val keyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    val isPlayingNow by viewModel.isPlaying.collectAsStateWithLifecycle()
    // Shows come before songs only when the search clearly names a show ("baps satsang").
    val showsFirst = remember(podcastResults, searchQuery) {
        val words = searchQuery.trim().lowercase().split(Regex("\\s+")).filter { it.length > 1 }
        val top = podcastResults.firstOrNull()?.title?.lowercase().orEmpty()
        words.isNotEmpty() && words.all { top.contains(it) } && !top.contains("song") && !top.contains("topic")
    }
    val showSection: androidx.compose.foundation.lazy.LazyListScope.() -> Unit = {
                        item(key = "show-shelf") {
                            com.example.musicapp.ui.components.Shelf("Shows", podcastResults.take(8), key = { it.id }) { show ->
                                com.example.musicapp.ui.components.MediaCard(show.title, show.subtitle.ifBlank { show.author }, show.imageUrl, onClick = {
                                    onNavigate(Screen.Show(show.id, show.title, show.author, show.imageUrl))
                                }, size = 132.dp)
                            }
                        }
                        if (episodeResults.isNotEmpty()) {
                            item(key = "all-eps-title") {
                                Text("Episodes", style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold), color = Color.White, modifier = Modifier.padding(bottom = 4.dp))
                            }
                            items(episodeResults.take(3), key = { "all-ep-${it.videoId}" }) { ep ->
                                com.example.musicapp.ui.show.EpisodeRow(
                                    episode = ep,
                                    isCurrent = currentSong?.videoId == ep.videoId,
                                    isPlaying = currentSong?.videoId == ep.videoId && isPlayingNow,
                                    isLoading = loadingSongVideoId == ep.videoId,
                                    accent = MaterialTheme.colorScheme.primary,
                                    onPlay = { viewModel.playSong(ep, episodeResults) },
                                    onQueue = { viewModel.addToQueue(ep) },
                                    onDownload = { com.example.musicapp.data.download.MusicDownloadManager.getInstance(context).downloadSong(ep) }
                                )
                            }
                            item(key = "all-eps-gap") { Spacer(Modifier.height(16.dp)) }
                        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp),
        contentPadding = PaddingValues(top = 44.dp, bottom = 120.dp)
    ) {
        // Header
        item {
            // Top Row (Avatar + Search Title + Camera icon)
            if (searchQuery.isBlank()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 16.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            modifier = Modifier
                                .size(36.dp)
                                .clip(CircleShape)
                                .background(avatarColor)
                                .clickable { onOpenDrawer() },
                            contentAlignment = Alignment.Center
                        ) {
                            com.example.musicapp.ui.components.AvatarContent(currentUser, 18.sp)
                        }
                        Spacer(modifier = Modifier.width(16.dp))
                        Text(
                            text = "Search",
                            style = MaterialTheme.typography.headlineMedium.copy(fontWeight = FontWeight.Bold),
                            color = Color.White
                        )
                    }
                }
            }

            // Single Persistent Search Bar
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(Color(0xFF141922))
                    .border(1.dp, Color(0xFF232B3A), RoundedCornerShape(16.dp))
                    .padding(horizontal = 12.dp),
                contentAlignment = Alignment.CenterStart
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    if (searchQuery.isNotBlank()) {
                        IconButton(
                            onClick = { viewModel.updateSearchQuery("") },
                            modifier = Modifier.size(28.dp)
                        ) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back", tint = Color(0xFF909AAB))
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                    } else {
                        Icon(
                            imageVector = Icons.Default.Search,
                            contentDescription = null,
                            tint = Color(0xFF909AAB),
                            modifier = Modifier.size(24.dp).padding(start = 4.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                    }

                    TextField(
                        value = searchQuery,
                        onValueChange = { viewModel.updateSearchQuery(it) },
                        placeholder = {
                            Text(
                                "What do you want to listen to?",
                                color = Color(0xFF5E687A),
                                fontSize = 15.sp,
                                maxLines = 1
                            )
                        },
                        singleLine = true,
                        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(imeAction = androidx.compose.ui.text.input.ImeAction.Search),
                        keyboardActions = androidx.compose.foundation.text.KeyboardActions(onSearch = { viewModel.search(); keyboard?.hide() }),
                        colors = TextFieldDefaults.colors(
                            focusedContainerColor = Color.Transparent,
                            unfocusedContainerColor = Color.Transparent,
                            focusedTextColor = Color(0xFFF0F3F8),
                            unfocusedTextColor = Color(0xFFF0F3F8),
                            focusedIndicatorColor = Color.Transparent,
                            unfocusedIndicatorColor = Color.Transparent
                        ),
                        modifier = Modifier.weight(1f)
                    )

                    if (searchQuery.isNotBlank()) {
                        IconButton(
                            onClick = { viewModel.updateSearchQuery("") },
                            modifier = Modifier.size(28.dp)
                        ) {
                            Icon(Icons.Default.Close, contentDescription = "Clear", tint = Color(0xFF909AAB))
                        }
                    }
                }
            }

            if (searchQuery.isNotBlank()) {
                Spacer(modifier = Modifier.height(14.dp))
                // Scrollable Filter Chips
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    filterChips.forEachIndexed { i, chip ->
                        val isSelected = selectedFilterChip == i
                        Box(
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(if (isSelected) themeAccent else Color(0xFF141922))
                                .border(
                                    1.dp,
                                    if (isSelected) themeAccent else Color(0xFF232B3A),
                                    CircleShape
                                )
                                .clickable { selectedFilterChip = i }
                                .padding(horizontal = 16.dp, vertical = 8.dp)
                        ) {
                            Text(
                                text = chip,
                                color = if (isSelected) Color(0xFF0B0E14) else Color(0xFF909AAB),
                                style = MaterialTheme.typography.bodySmall.copy(
                                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium
                                )
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(20.dp))
        }

        // Content
        if (searchQuery.isBlank()) {
            // 2-Column Categories Grid with angled covers
            item {
                Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    for (i in categories.indices step 2) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(16.dp)
                        ) {
                            val cat1 = categories[i]
                            CategoryCard(
                                category = cat1,
                                modifier = Modifier.weight(1f),
                                onClick = {
                                    val channel = channels.firstOrNull { it.title == cat1.title }
                                    if (channel != null) {
                                        onNavigate(Screen.Mix("channel:${channel.id}", channel.title, "", channel.imageUrl))
                                    } else {
                                        selectedFilterChip = 1
                                        viewModel.updateSearchQuery("podcast")
                                        viewModel.search()
                                    }
                                }
                            )

                            if (i + 1 < categories.size) {
                                val cat2 = categories[i + 1]
                                CategoryCard(
                                    category = cat2,
                                    modifier = Modifier.weight(1f),
                                    onClick = {
                                        val channel = channels.firstOrNull { it.title == cat2.title }
                                        if (channel != null) {
                                            onNavigate(Screen.Mix("channel:${channel.id}", channel.title, "", channel.imageUrl))
                                        } else {
                                            selectedFilterChip = 1
                                            viewModel.updateSearchQuery("podcast")
                                            viewModel.search()
                                        }
                                    }
                                )
                            }
                        }
                    }
                }
                Spacer(modifier = Modifier.height(32.dp))
            }
        } else {
            // Search Results
            when (val state = uiState) {
                is MainScreenUiState.Idle -> {}
                is MainScreenUiState.Loading -> {
                    item {
                        Box(
                            modifier = Modifier.fillMaxWidth().height(200.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            CircularProgressIndicator(color = themeAccent)
                        }
                    }
                }
                is MainScreenUiState.Error -> {
                    item {
                        Text("Error: ${state.message}", color = MaterialTheme.colorScheme.error)
                    }
                }
                is MainScreenUiState.Success -> {
                    val derivedArtists = if (artistResults.isNotEmpty()) artistResults else {
                        val qTokens = searchQuery.trim().lowercase().replace(" ", "")
                        state.songs.flatMap { song ->
                            splitArtistCredits(song.artist).map { name ->
                                com.example.musicapp.data.catalog.ArtistRef(
                                    id = "song:${name.lowercase()}",
                                    name = name,
                                    imageUrl = song.albumArtUrl
                                )
                            }
                        }.distinctBy { it.name.lowercase() }
                            .sortedByDescending { a ->
                                val aj = a.name.lowercase().replace(" ", "")
                                if (qTokens.contains(aj) && aj.length >= 3) 2 else 0
                            }
                            .take(8)
                    }
                    val derivedAlbums = if (albumResults.isNotEmpty()) albumResults else {
                        state.songs.filter { it.albumName.isNotBlank() && !it.albumName.equals(it.title, true) }
                            .distinctBy { it.albumName.lowercase() }
                            .map { s ->
                                com.example.musicapp.data.catalog.AlbumRef(
                                    id = "search:${s.albumName}",
                                    title = s.albumName,
                                    subtitle = s.artist,
                                    imageUrl = s.albumArtUrl,
                                    year = s.releaseDate
                                )
                            }
                            .take(10)
                    }
                    if (selectedFilterChip == 0) {
                        derivedArtists.firstOrNull()?.let { top ->
                            item(key = "top-artist") {
                                Text("Top result", style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold), color = Color.White)
                                Spacer(Modifier.height(8.dp))
                                SearchResultRow(top.name, "Artist", top.imageUrl, circle = true) { onNavigate(Screen.Artist(top.name, top.imageUrl)) }
                                Spacer(Modifier.height(16.dp))
                            }
                        }
                        item(key = "album-shelf") {
                            com.example.musicapp.ui.components.Shelf("Albums", derivedAlbums, key = { it.id }) { a ->
                                com.example.musicapp.ui.components.MediaCard(a.title, listOf(a.subtitle, a.year).filter { it.isNotBlank() }.joinToString(" • "), a.imageUrl, onClick = {
                                    onNavigate(Screen.Album(a.id.toLongOrNull() ?: 0L, a.title, a.subtitle, a.imageUrl, a.id))
                                })
                            }
                        }
                        item(key = "playlist-shelf") {
                            com.example.musicapp.ui.components.Shelf("Playlists", playlistResults, key = { it.id }) { pl ->
                                com.example.musicapp.ui.components.MediaCard(pl.title, pl.subtitle, pl.imageUrl, onClick = {
                                    onNavigate(Screen.Mix("playlist:${pl.id}", pl.title, pl.subtitle, pl.imageUrl))
                                })
                            }
                        }
                        if (showsFirst) showSection()
                        item(key = "songs-title") {
                            Text("Songs", style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold), color = Color.White, modifier = Modifier.padding(bottom = 4.dp))
                        }
                    }
                    when (selectedFilterChip) {
                        1 -> if (podcastResults.isEmpty()) item { Text("No shows found for \"$searchQuery\".", color = Color(0xFF909AAB), modifier = Modifier.padding(vertical = 24.dp)) }
                        else {
                            items(podcastResults, key = { "show-${it.id}" }) { show ->
                                SearchResultRow(show.title, show.subtitle.ifBlank { show.author }, show.imageUrl, circle = show.isYouTube) {
                                    onNavigate(Screen.Show(show.id, show.title, show.author, show.imageUrl))
                                }
                            }
                            if (episodeResults.isNotEmpty()) {
                                item(key = "eps-title") {
                                    Text("Episodes", style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold), color = Color.White, modifier = Modifier.padding(top = 16.dp, bottom = 4.dp))
                                }
                                items(episodeResults, key = { "ep-${it.videoId}" }) { ep ->
                                    com.example.musicapp.ui.show.EpisodeRow(
                                        episode = ep,
                                        isCurrent = currentSong?.videoId == ep.videoId,
                                        isPlaying = currentSong?.videoId == ep.videoId && isPlayingNow,
                                        isLoading = loadingSongVideoId == ep.videoId,
                                        accent = MaterialTheme.colorScheme.primary,
                                        onPlay = { viewModel.playSong(ep, episodeResults) },
                                        onQueue = { viewModel.addToQueue(ep) },
                                        onDownload = { com.example.musicapp.data.download.MusicDownloadManager.getInstance(context).downloadSong(ep) }
                                    )
                                }
                            }
                        }
                        2 -> if (derivedArtists.isEmpty()) item { Text("No artists found", color = Color(0xFF909AAB), modifier = Modifier.padding(vertical = 24.dp)) }
                        else items(derivedArtists, key = { "artist-${it.id}-${it.name}" }) { a ->
                            SearchResultRow(a.name, "Artist", a.imageUrl, circle = true) { onNavigate(Screen.Artist(a.name, a.imageUrl)) }
                        }
                        4 -> if (playlistResults.isEmpty()) item { Text("No playlists found", color = Color(0xFF909AAB), modifier = Modifier.padding(vertical = 24.dp)) }
                        else items(playlistResults, key = { "pl-${it.id}" }) { pl ->
                            SearchResultRow(pl.title, "Playlist • ${pl.subtitle}", pl.imageUrl) {
                                onNavigate(Screen.Mix("playlist:${pl.id}", pl.title, pl.subtitle, pl.imageUrl))
                            }
                        }
                        5 -> if (derivedAlbums.isEmpty()) item { Text("No albums found", color = Color(0xFF909AAB), modifier = Modifier.padding(vertical = 24.dp)) }
                        else items(derivedAlbums, key = { "al-${it.id}-${it.title}" }) { a ->
                            SearchResultRow(a.title, listOf("Album", a.subtitle, a.year).filter { it.isNotBlank() }.joinToString(" • "), a.imageUrl) {
                                onNavigate(Screen.Album(a.id.toLongOrNull() ?: 0L, a.title, a.subtitle, a.imageUrl, a.id))
                            }
                        }
                        6 -> {
                            val matching = channels.filter { it.title.contains(searchQuery.trim(), ignoreCase = true) }.ifEmpty { channels }
                            items(matching, key = { "ch-${it.id}" }) { ch ->
                                SearchResultRow(ch.title, ch.kind.replaceFirstChar(Char::titlecase).ifBlank { "Mood" }, ch.imageUrl) {
                                    onNavigate(Screen.Mix("channel:${ch.id}", ch.title, "", ch.imageUrl))
                                }
                            }
                        }
                        else -> Unit
                    }

                    // Filter tracks based on chip: All (0), Podcasts & Shows (1), Songs (3)
                    val tracksToShow = when (selectedFilterChip) {
                        0, 3 -> state.songs
                        else -> emptyList()
                    }

                    if ((selectedFilterChip in listOf(0, 3)) && tracksToShow.isEmpty()) {
                        item { Text("No songs found for \"$searchQuery\".", color = Color(0xFF909AAB), modifier = Modifier.padding(vertical = 24.dp)) }
                    } else if (selectedFilterChip in listOf(0, 3)) {
                        itemsIndexed(tracksToShow, key = { index, song -> "${song.videoId}-$index" }) { _, song ->
                            val isLoading = loadingSongVideoId == song.videoId
                            val isCurrent = currentSong?.videoId == song.videoId

                            if (song.isEpisode) {
                                // Full Spotify-style Episode Card matching user screenshot
                                Card(
                                    shape = RoundedCornerShape(12.dp),
                                    colors = CardDefaults.cardColors(containerColor = if (isCurrent) Color(0xFF142419) else Color(0xFF131A15)),
                                    border = androidx.compose.foundation.BorderStroke(1.dp, if (isCurrent) Color(0xFF1ED760).copy(alpha = 0.5f) else Color(0xFF223026)),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable {
                                            if (currentSong?.videoId == song.videoId) onOpenPlayer()
                                            else viewModel.playSongFromSearch(song, searchQuery)
                                        }
                                        .padding(vertical = 6.dp)
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(14.dp),
                                        verticalAlignment = Alignment.Top
                                    ) {
                                        // Left: Wide Thumbnail (16:9)
                                        val localDrawableRes = when {
                                            song.videoId == "baps_ep_aksharatitdas" || song.title.contains("અક્ષરાતીતદાસ") -> com.example.musicapp.R.drawable.aksharatitdas_episode
                                            song.videoId == "baps_ep_uttamcharan" || song.title.contains("ઉત્તમયોગીદાસ") -> com.example.musicapp.R.drawable.uttamyogidas_episode
                                            song.videoId == "baps_ep_atmatruptdas" || song.title.contains("આત્મતૃપ્તદાસ") || song.title.contains("Atmatruptdas") -> com.example.musicapp.R.drawable.atmatruptdas_episode
                                            song.videoId == "baps_ep_1" || song.title.contains("Somprakashdas", ignoreCase = true) || song.title.contains("સોમપ્રકાશદાસ") -> com.example.musicapp.R.drawable.somprakashdas_episode
                                            else -> null
                                        }

                                        Box(
                                            modifier = Modifier
                                                .size(width = 118.dp, height = 76.dp)
                                                .clip(RoundedCornerShape(8.dp))
                                                .background(Color(0xFF222622)),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            if (localDrawableRes != null) {
                                                androidx.compose.foundation.Image(
                                                    painter = androidx.compose.ui.res.painterResource(localDrawableRes),
                                                    contentDescription = song.title,
                                                    contentScale = ContentScale.Crop,
                                                    modifier = Modifier.fillMaxSize()
                                                )
                                            } else {
                                                TrackArtwork(
                                                    model = song.albumArtUrl,
                                                    contentDescription = null,
                                                    contentScale = ContentScale.Crop,
                                                    modifier = Modifier.fillMaxSize()
                                                )
                                            }
                                        }

                                        Spacer(modifier = Modifier.width(12.dp))

                                        Column(modifier = Modifier.weight(1f)) {
                                            // Line 1: 2-line Title
                                            Text(
                                                text = song.title,
                                                style = MaterialTheme.typography.bodyMedium.copy(
                                                    fontWeight = FontWeight.Bold,
                                                    fontSize = 14.5.sp,
                                                    lineHeight = 19.sp
                                                ),
                                                color = if (isCurrent) Color(0xFF1ED760) else Color.White,
                                                maxLines = 2,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                            Spacer(modifier = Modifier.height(3.dp))
                                            // Line 2: Subtitle
                                            Text(
                                                text = song.albumName.ifBlank { "Episode • ${song.artist}" },
                                                style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp),
                                                color = Color(0xFFA7A7A7),
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                            Spacer(modifier = Modifier.height(4.dp))
                                            // Line 3: Description in Gujarati
                                            val desc = song.description.ifBlank {
                                                "આપણું જીવન સુખ અને દુઃખ બંનેથી ભરેલું છે. જ્યારે મુશ્કેલીઓ આવે છે, ત્યારે આપણે ઘણીવાર નિરાશ થઈ જઈએ છીએ અથવા ખોટી જગ્યાએ ઉકેલ શોધીએ છીએ. પૂજ્ય સોમપ્રકાશદાસ સ્વામી આ કથામાં સમજાવે છે કે સુખ અને..."
                                            }
                                            Text(
                                                text = desc,
                                                style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.5.sp, lineHeight = 16.sp),
                                                color = Color(0xFFA0A5A0),
                                                maxLines = 3,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                            Spacer(modifier = Modifier.height(6.dp))
                                            // Line 4: Date & Duration
                                            val m = song.durationSeconds / 60
                                            val s = song.durationSeconds % 60
                                            val durationText = if (m >= 60) "${m / 60} hr ${m % 60} min" else "$m min $s sec"
                                            val dateText = song.releaseDate.ifBlank { "Oct 12" }
                                            Text(
                                                text = "$dateText • $durationText",
                                                style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp),
                                                color = Color(0xFF8E948E)
                                            )
                                            Spacer(modifier = Modifier.height(10.dp))

                                            // Line 5: Spotify-style Action Row: Green Checkmark + 3-dots on left, White Circle Play Button on right
                                            Row(
                                                modifier = Modifier.fillMaxWidth(),
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                // Green Checkmark Badge
                                                Box(
                                                    modifier = Modifier
                                                        .size(24.dp)
                                                        .clip(CircleShape)
                                                        .background(Color(0xFF1ED760)),
                                                    contentAlignment = Alignment.Center
                                                ) {
                                                    Icon(
                                                        imageVector = Icons.Default.Check,
                                                        contentDescription = "Saved",
                                                        tint = Color.Black,
                                                        modifier = Modifier.size(16.dp)
                                                    )
                                                }

                                                Spacer(modifier = Modifier.width(14.dp))

                                                IconButton(
                                                    onClick = { selectedSongForOptions = song },
                                                    modifier = Modifier.size(24.dp)
                                                ) {
                                                    Icon(
                                                        Icons.Default.MoreVert,
                                                        contentDescription = "Options",
                                                        tint = Color(0xFFAAAAAA),
                                                        modifier = Modifier.size(20.dp)
                                                    )
                                                }

                                                Spacer(modifier = Modifier.weight(1f))

                                                // White Circular Play Button
                                                Box(
                                                    modifier = Modifier
                                                        .size(36.dp)
                                                        .clip(CircleShape)
                                                        .background(Color.White)
                                                        .clickable {
                                                            if (currentSong?.videoId == song.videoId) onOpenPlayer()
                                                            else viewModel.playSongFromSearch(song, searchQuery)
                                                        },
                                                    contentAlignment = Alignment.Center
                                                ) {
                                                    Icon(
                                                        imageVector = if (isCurrent) Icons.Default.Pause else Icons.Default.PlayArrow,
                                                        contentDescription = "Play",
                                                        tint = Color.Black,
                                                        modifier = Modifier.size(22.dp)
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            } else {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(8.dp))
                                        .clickable {
                                            if (currentSong?.videoId == song.videoId) onOpenPlayer()
                                            else viewModel.playSongFromSearch(song, searchQuery)
                                        }
                                        .padding(vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    TrackArtwork(
                                        model = song.albumArtUrl,
                                        contentDescription = null,
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier.size(52.dp).clip(RoundedCornerShape(8.dp))
                                    )
                                    Spacer(modifier = Modifier.width(14.dp))
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = song.title,
                                            style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold),
                                            color = if (isCurrent) themeAccent else Color.White,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            text = "Song • ${song.artist}",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = Color(0xFF909AAB),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    if (isLoading) {
                                        CircularProgressIndicator(
                                            modifier = Modifier.size(20.dp),
                                            color = themeAccent,
                                            strokeWidth = 2.dp
                                        )
                                        Spacer(modifier = Modifier.width(8.dp))
                                    } else if (isCurrent) {
                                        Icon(
                                            imageVector = Icons.Default.GraphicEq,
                                            contentDescription = "Playing",
                                            tint = themeAccent,
                                            modifier = Modifier.size(20.dp)
                                        )
                                        Spacer(modifier = Modifier.width(8.dp))
                                    }
                                    IconButton(
                                        onClick = { selectedSongForOptions = song },
                                        modifier = Modifier.size(36.dp)
                                    ) {
                                        Icon(
                                            Icons.Default.MoreVert,
                                            contentDescription = "Song options",
                                            tint = Color(0xFF909AAB),
                                            modifier = Modifier.size(20.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                    if (selectedFilterChip == 0 && !showsFirst) showSection()
                }
            }
        }
    }

    if (selectedSongForOptions != null) {
        val targetSong = selectedSongForOptions!!
        com.example.musicapp.ui.player.PlayerOptionsSheet(
            song = targetSong,
            onDismiss = { selectedSongForOptions = null },
            onPlayNext = {
                viewModel.playNext(targetSong)
                android.widget.Toast.makeText(context, "Playing next: ${targetSong.title}", android.widget.Toast.LENGTH_SHORT).show()
                selectedSongForOptions = null
            },
            onAddToQueue = {
                viewModel.addToQueue(targetSong)
                android.widget.Toast.makeText(context, "Added to queue: ${targetSong.title}", android.widget.Toast.LENGTH_SHORT).show()
                selectedSongForOptions = null
            },
            onViewArtist = { artistName ->
                selectedSongForOptions = null
                onNavigate(Screen.Artist(artistName))
            },
            onViewAlbum = { albumTitle, artistName, coverUrl ->
                selectedSongForOptions = null
                onNavigate(Screen.Album(0L, albumTitle, artistName, coverUrl))
            }
        )
    }
}

private fun splitArtistCredits(credit: String): List<String> = credit
    .replace(Regex("(?i)\\s+(feat\\.?|featuring|with)\\s+"), ",")
    .split(Regex("\\s*,\\s*|\\s+&\\s+|\\s+and\\s+", RegexOption.IGNORE_CASE))
    .map { it.trim() }
    .filter { it.isNotEmpty() }

data class SearchCategory(
    val title: String,
    val topSong: String,
    val gradientColors: List<Color>,
    val imageUrl: String
)

@Composable
fun CategoryCard(
    category: SearchCategory,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Box(
        modifier = modifier
            .height(108.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(
                Brush.linearGradient(category.gradientColors)
            )
            .border(1.dp, Color(0x33FFFFFF), RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
    ) {
        Column(
            modifier = Modifier
                .align(Alignment.TopStart)
                .padding(12.dp)
        ) {
            Text(
                text = category.title,
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                color = Color.White
            )
            Spacer(modifier = Modifier.height(4.dp))
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(4.dp))
                    .background(Color(0x33000000))
                    .padding(horizontal = 6.dp, vertical = 2.dp)
            ) {
                Text(
                    text = "Top: ${category.topSong}",
                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp, fontWeight = FontWeight.SemiBold),
                    color = Color(0xFFE2E8F0),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        TrackArtwork(
            model = category.imageUrl,
            contentDescription = category.topSong,
            contentScale = ContentScale.Crop,
            modifier = Modifier
                .size(68.dp)
                .align(Alignment.BottomEnd)
                .offset(x = 10.dp, y = 6.dp)
                .rotate(22f)
                .clip(RoundedCornerShape(6.dp))
                .border(1.dp, Color(0x44FFFFFF), RoundedCornerShape(6.dp))
        )
    }
}


@Composable
private fun SearchResultRow(title: String, subtitle: String, imageUrl: String, circle: Boolean = false, onClick: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        TrackArtwork(
            model = imageUrl,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.size(56.dp).clip(if (circle) CircleShape else RoundedCornerShape(6.dp))
        )
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(title, color = Color.White, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
            Text(subtitle, color = Color(0xFF909AAB), style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
        }
    }
}

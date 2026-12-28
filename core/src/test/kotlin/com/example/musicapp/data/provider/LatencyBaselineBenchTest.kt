package com.example.musicapp.data.provider

import com.example.musicapp.audio.CinematicDsp
import com.example.musicapp.audio.OutputKind
import com.example.musicapp.audio.SoundMode
import com.example.musicapp.audio.SoundSettings
import com.example.musicapp.data.network.LatencyTelemetry
import com.example.musicapp.data.network.OkHttpDownloader
import com.example.musicapp.data.network.SongInfo
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Request
import org.junit.Assume
import org.junit.Test
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.sin

/**
 * Live 100-song search + stream resolution + first-byte benchmark + DSP CPU comparison.
 * Run with: ./gradlew --no-daemon :core:test --tests "*LatencyBaselineBenchTest" -Drivara.liveBench=true
 */
class LatencyBaselineBenchTest {

    data class BenchTrack(val title: String, val artist: String, val category: String)

    private val corpus: List<BenchTrack> = listOf(
        // User-reported problem tracks & Spotify/playlist-style collabs
        BenchTrack("Counting Stars", "OneRepublic", "Pop"),
        BenchTrack("Ignite", "K-391, Alan Walker, Julie Bergan, SEUNGRI", "EDM/Collab"),
        BenchTrack("Faded", "Alan Walker", "EDM"),
        BenchTrack("Alone", "Alan Walker", "EDM"),
        BenchTrack("Hona Tha Pyar", "Atif Aslam, Hadiqa Kiani", "Pakistani"),
        BenchTrack("Jag Ghoomeya", "Rahat Fateh Ali Khan", "Bollywood/Sufi"),
        BenchTrack("Tetudo 2", "Geeta Rabari", "Gujarati"),
        BenchTrack("Chaniyacholi", "Jigardan Gadhavi", "Gujarati"),
        BenchTrack("Kiss Me More", "Doja Cat, SZA", "Pop"),
        BenchTrack("A Sky Full of Stars", "Coldplay", "Pop/Rock"),
        // English Pop / Hits
        BenchTrack("Blinding Lights", "The Weeknd", "Pop"),
        BenchTrack("Shape of You", "Ed Sheeran", "Pop"),
        BenchTrack("Cruel Summer", "Taylor Swift", "Pop"),
        BenchTrack("Levitating", "Dua Lipa", "Pop"),
        BenchTrack("As It Was", "Harry Styles", "Pop"),
        BenchTrack("Birds of a Feather", "Billie Eilish", "Pop"),
        BenchTrack("Uptown Funk", "Mark Ronson, Bruno Mars", "Pop"),
        BenchTrack("STAY", "The Kid LAROI, Justin Bieber", "Pop/Collab"),
        BenchTrack("Senorita", "Shawn Mendes, Camila Cabello", "Pop/Collab"),
        BenchTrack("Perfect", "Ed Sheeran", "Pop"),
        BenchTrack("Someone Like You", "Adele", "Pop"),
        BenchTrack("Rolling in the Deep", "Adele", "Pop"),
        BenchTrack("Memories", "Maroon 5", "Pop"),
        BenchTrack("Sunflower", "Post Malone, Swae Lee", "Pop/Collab"),
        BenchTrack("Heat Waves", "Glass Animals", "Indie/Pop"),
        // Rock / Alternative
        BenchTrack("Viva La Vida", "Coldplay", "Rock"),
        BenchTrack("Believer", "Imagine Dragons", "Rock"),
        BenchTrack("Demons", "Imagine Dragons", "Rock"),
        BenchTrack("Numb", "Linkin Park", "Rock"),
        BenchTrack("In the End", "Linkin Park", "Rock"),
        BenchTrack("Bohemian Rhapsody", "Queen", "Classic Rock"),
        BenchTrack("Smells Like Teen Spirit", "Nirvana", "Rock"),
        BenchTrack("Wonderwall", "Oasis", "Rock"),
        BenchTrack("Hotel California", "Eagles", "Classic Rock"),
        BenchTrack("Sweet Child O' Mine", "Guns N' Roses", "Classic Rock"),
        // Hip-Hop / R&B
        BenchTrack("Lose Yourself", "Eminem", "Hip-Hop"),
        BenchTrack("Mockingbird", "Eminem", "Hip-Hop"),
        BenchTrack("HUMBLE.", "Kendrick Lamar", "Hip-Hop"),
        BenchTrack("Not Like Us", "Kendrick Lamar", "Hip-Hop"),
        BenchTrack("God's Plan", "Drake", "Hip-Hop"),
        BenchTrack("SICKO MODE", "Travis Scott", "Hip-Hop"),
        BenchTrack("Starboy", "The Weeknd, Daft Punk", "R&B"),
        BenchTrack("Die For You", "The Weeknd", "R&B"),
        BenchTrack("Snooze", "SZA", "R&B"),
        BenchTrack("Lucid Dreams", "Juice WRLD", "Hip-Hop"),
        // Electronic / Dance
        BenchTrack("Get Lucky", "Daft Punk, Pharrell Williams", "Electronic"),
        BenchTrack("Wake Me Up", "Avicii", "EDM"),
        BenchTrack("Levels", "Avicii", "EDM"),
        BenchTrack("Titanium", "David Guetta, Sia", "EDM"),
        BenchTrack("Closer", "The Chainsmokers, Halsey", "EDM"),
        BenchTrack("Happier", "Marshmello, Bastille", "EDM"),
        BenchTrack("Spectre", "Alan Walker", "EDM"),
        BenchTrack("Summer", "Calvin Harris", "EDM"),
        // Bollywood / Hindi
        BenchTrack("Tum Hi Ho", "Arijit Singh", "Bollywood"),
        BenchTrack("Kesariya", "Arijit Singh, Pritam", "Bollywood"),
        BenchTrack("Chaleya", "Arijit Singh, Shilpa Rao", "Bollywood"),
        BenchTrack("Apna Bana Le", "Arijit Singh, Sachin-Jigar", "Bollywood"),
        BenchTrack("Channa Mereya", "Arijit Singh, Pritam", "Bollywood"),
        BenchTrack("Raataan Lambiyan", "Jubin Nautiyal, Asees Kaur", "Bollywood"),
        BenchTrack("Shayad", "Arijit Singh, Pritam", "Bollywood"),
        BenchTrack("Kal Ho Naa Ho", "Sonu Nigam", "Bollywood"),
        BenchTrack("Kun Faya Kun", "A.R. Rahman, Javed Ali, Mohit Chauhan", "Bollywood/Sufi"),
        BenchTrack("Chaiyya Chaiyya", "Sukhwinder Singh, Sapna Awasthi", "Bollywood"),
        BenchTrack("Tere Sang Yaara", "Atif Aslam", "Bollywood"),
        BenchTrack("Jeene Laga Hoon", "Atif Aslam, Shreya Ghoshal", "Bollywood"),
        BenchTrack("Pehli Nazar Mein", "Atif Aslam", "Bollywood"),
        BenchTrack("Ghungroo", "Arijit Singh, Shilpa Rao", "Bollywood"),
        BenchTrack("Agar Tum Saath Ho", "Alka Yagnik, Arijit Singh", "Bollywood"),
        // Pakistani / Sufi / Coke Studio
        BenchTrack("Tajdar-e-Haram", "Atif Aslam", "Pakistani"),
        BenchTrack("Afreen Afreen", "Rahat Fateh Ali Khan, Momina Mustehsan", "Pakistani"),
        BenchTrack("Aadat", "Atif Aslam", "Pakistani"),
        BenchTrack("Tere Bin", "Atif Aslam", "Pakistani"),
        BenchTrack("Pasoori", "Ali Sethi, Shae Gill", "Pakistani"),
        BenchTrack("Jhol", "Maanu, Annural Khalid", "Pakistani"),
        BenchTrack("Woh Lamhe Woh Baatein", "Atif Aslam", "Pakistani"),
        BenchTrack("O Re Piya", "Rahat Fateh Ali Khan", "Sufi"),
        // Punjabi
        BenchTrack("295", "Sidhu Moose Wala", "Punjabi"),
        BenchTrack("Excuses", "AP Dhillon, Intense", "Punjabi"),
        BenchTrack("Brown Munde", "AP Dhillon", "Punjabi"),
        BenchTrack("Lover", "Diljit Dosanjh", "Punjabi"),
        BenchTrack("Born to Shine", "Diljit Dosanjh", "Punjabi"),
        BenchTrack("Softly", "Karan Aujla", "Punjabi"),
        BenchTrack("Tauba Tauba", "Karan Aujla", "Punjabi"),
        // Gujarati
        BenchTrack("Khalasi", "Aditya Gadhvi", "Gujarati"),
        BenchTrack("Moti Veraana", "Amit Trivedi, Osman Mir", "Gujarati"),
        BenchTrack("Nagar Nandji Na Lal", "Aditya Gadhvi", "Gujarati"),
        // Latin / Global / K-Pop / Soundtrack / Classical
        BenchTrack("Despacito", "Luis Fonsi, Daddy Yankee", "Latin"),
        BenchTrack("Bailando", "Enrique Iglesias", "Latin"),
        BenchTrack("Danza Kuduro", "Don Omar, Lucenzo", "Latin"),
        BenchTrack("Dynamite", "BTS", "K-Pop"),
        BenchTrack("APT.", "ROSÉ, Bruno Mars", "K-Pop"),
        BenchTrack("How You Like That", "BLACKPINK", "K-Pop"),
        BenchTrack("Idol", "YOASOBI", "J-Pop"),
        BenchTrack("Night Dancer", "imase", "J-Pop"),
        BenchTrack("Cornfield Chase", "Hans Zimmer", "Soundtrack"),
        BenchTrack("Time", "Hans Zimmer", "Soundtrack"),
        BenchTrack("River Flows in You", "Yiruma", "Instrumental"),
        BenchTrack("Experience", "Ludovico Einaudi", "Classical"),
        BenchTrack("Clair de Lune", "Claude Debussy", "Classical"),
        // Acoustic / Indie / Playlist variant formatting
        BenchTrack("Riptide", "Vance Joy", "Indie")
    )

    private val probeClient = OkHttpDownloader.SHARED_CLIENT.newBuilder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .callTimeout(8, TimeUnit.SECONDS)
        .build()

    private fun checkPlayableFirstByte(url: String): Pair<Boolean, String> {
        val t0 = System.currentTimeMillis()
        val ua = if (url.contains("googlevideo", true)) OkHttpDownloader.DESKTOP_USER_AGENT
        else "Mozilla/5.0 (Linux; Android 14; Mobile)"
        return try {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", ua)
                .header("Accept", "*/*")
                .header("Range", "bytes=0-1023")
                .build()
            probeClient.newCall(req).execute().use { resp ->
                val ct = resp.body?.contentType()?.let { "${it.type}/${it.subtype}" }.orEmpty().lowercase()
                val first = resp.body?.byteStream()?.use { inp ->
                    val b = ByteArray(256)
                    inp.read(b)
                } ?: 0
                val dt = System.currentTimeMillis() - t0
                val ok = resp.isSuccessful && !ct.startsWith("text/") && !ct.contains("html") && !ct.contains("json") && first > 0
                val reason = if (ok) "ok_http_${resp.code}_${dt}ms" else "http_${resp.code}_ct_${ct}_bytes_${first}"
                ok to reason
            }
        } catch (e: Exception) {
            false to "${e.javaClass.simpleName}:${e.message}"
        }
    }

    private fun normalizeStripFeatures(artist: String): String =
        artist.split(",", "&", "feat.", "ft.", "featuring", " x ", " with ")
            .firstOrNull()?.trim().orEmpty()

    private fun matchesTrack(wanted: BenchTrack, hit: SongInfo): Boolean {
        val wt = TrackMatching.normalize(wanted.title)
        val at = TrackMatching.normalize(hit.title)
        if (wt.isBlank() || at.isBlank()) return false
        val titleOk = at == wt || at.contains(wt) || wt.contains(at) ||
            wt.split(" ").filter { it.length > 1 }.let { tokens ->
                tokens.isNotEmpty() && tokens.count { t -> at.contains(t) } >= (tokens.size + 1) / 2
            }
        val wa = TrackMatching.normalize(normalizeStripFeatures(wanted.artist))
        val aa = TrackMatching.normalize(hit.artist)
        val artistOk = wa.isBlank() || aa.contains(wa) ||
            wa.split(" ").filter { it.length > 2 }.any { aa.contains(it) } ||
            !TrackMatching.hasConflictingPerformerSegment(wanted.artist, hit.artist)
        return titleOk && artistOk
    }

    @Test
    fun benchmarkDspCpuAndLive100Songs() = runBlocking {
        val enabled = System.getenv("RIVARA_LIVE_BENCH") == "true" || System.getProperty("rivara.liveBench") == "true"
        Assume.assumeTrue("Run with RIVARA_LIVE_BENCH=true", enabled)
        assert(corpus.size == 100) { "Expected 100 songs, had ${corpus.size}" }

        val logFile = java.io.File("build/bench_baseline.log").apply { parentFile?.mkdirs(); writeText("") }
        fun log(msg: String) {
            println(msg)
            logFile.appendText(msg + "\n")
        }

        // 1. Measure clean non-STFT DSP CPU time (60s stereo @ 48kHz)
        log("=== DSP CPU BENCHMARK (60s stereo @ 48kHz) ===")
        val frames = 48_000 * 60
        val input = FloatArray(frames * 2) { i -> 0.3f * sin(2.0 * PI * (if (i % 2 == 0) 440.0 else 660.0) * (i / 2) / 48000.0).toFloat() }
        run {
            val dsp = CinematicDsp(48000)
            dsp.setParams(SoundSettings.preset(SoundMode.CINEMATIC).effective(OutputKind.HEADPHONES))
            val warm = input.copyOf(48000 * 2)
            dsp.process(warm, 48000)
            val buf = input.copyOf()
            val t0 = System.nanoTime()
            var off = 0
            val block = 1024
            while (off < frames) {
                val n = minOf(block, frames - off)
                val slice = buf.copyOfRange(off * 2, (off + n) * 2)
                dsp.process(slice, n)
                off += n
            }
            val elapsedMs = (System.nanoTime() - t0) / 1_000_000.0
            val rtf = (elapsedMs / 60_000.0) * 100.0
            log("DSP[Clean_CINEMATIC]: elapsedMs=%.1f for 60s audio (%.2f%% single-core CPU)".format(elapsedMs, rtf))
        }
        com.example.musicapp.data.network.PersistentCacheStore.clearAllMemory()

        // 2. Per-source 100-song live benchmark (bounded concurrency=4 per source, timing measured strictly per-track)
        val saavn = SaavnProvider()
        val youtube = YoutubeProvider()
        val audius = AudiusProvider()
        val jamendo = JamendoProvider()

        // Check playlist import baseline on 20 messy tracks without re-running all 500 provider calls?
        // Only run full 4-provider matrix when RIVARA_BENCH_FULL=true, else skip straight to strict Router + Playlist + Strict Match!
        if (System.getenv("RIVARA_BENCH_FULL") == "true") {
        log("\n=== PER-PROVIDER 100-SONG BASELINE ===")
        for (provider in listOf(saavn, youtube, audius, jamendo)) {
            LatencyTelemetry.clear()
            val searchLatencies = java.util.Collections.synchronizedList(mutableListOf<Long>())
            val playLatencies = java.util.Collections.synchronizedList(mutableListOf<Long>())
            val found = java.util.concurrent.atomic.AtomicInteger(0)
            val playable = java.util.concurrent.atomic.AtomicInteger(0)
            val reasons = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>()
            fun inc(reason: String) { reasons.computeIfAbsent(reason) { java.util.concurrent.atomic.AtomicInteger(0) }.incrementAndGet() }

            val sem = kotlinx.coroutines.sync.Semaphore(4)
            kotlinx.coroutines.coroutineScope {
                corpus.mapIndexed { idx, track ->
                    async(kotlinx.coroutines.Dispatchers.IO) {
                        sem.acquire()
                        try {
                            val q = "${track.title} ${normalizeStripFeatures(track.artist)}"
                            val s0 = System.currentTimeMillis()
                            val hits = withTimeoutOrNull(6_000L) {
                                runCatching { provider.search(q) }.getOrNull()
                            }
                            val sMs = System.currentTimeMillis() - s0
                            searchLatencies += sMs

                            val best = hits?.firstOrNull { matchesTrack(track, it) } ?: hits?.firstOrNull()
                            if (best == null) {
                                inc("search:${if (hits == null) "timeout_6s" else "empty_results"}")
                            } else {
                                found.incrementAndGet()
                                val p0 = System.currentTimeMillis()
                                val directUrl = best.audioStreamUrl?.takeIf { it.startsWith("http") }
                                val streamRes = if (directUrl != null && provider.name != "YouTube") {
                                    StreamResult.Success(directUrl, provider.name)
                                } else {
                                    withTimeoutOrNull(8_500L) {
                                        provider.resolveStream(best.videoId, best.title, best.artist, best.durationSeconds, StreamQuality.HIGH)
                                    } ?: StreamResult.Failure("timeout_resolve")
                                }
                                when (streamRes) {
                                    is StreamResult.Failure -> inc("resolve:${streamRes.reason.take(45)}")
                                    is StreamResult.Success -> {
                                        val (ok, why) = checkPlayableFirstByte(streamRes.streamUrl)
                                        playLatencies += (System.currentTimeMillis() - p0)
                                        if (ok) playable.incrementAndGet() else inc("byte:$why")
                                    }
                                }
                            }
                            if ((idx + 1) % 25 == 0) {
                                log("  [${provider.name}] progress ${idx + 1}/100 (found=${found.get()}, playable=${playable.get()})")
                            }
                        } finally {
                            sem.release()
                        }
                    }
                }.forEach { it.await() }
            }
            val sP50 = LatencyTelemetry.percentile(searchLatencies.toList(), 0.50)
            val sP95 = LatencyTelemetry.percentile(searchLatencies.toList(), 0.95)
            val pP50 = LatencyTelemetry.percentile(playLatencies.toList(), 0.50)
            val pP95 = LatencyTelemetry.percentile(playLatencies.toList(), 0.95)
            val topReasons = reasons.entries.sortedByDescending { it.value.get() }.take(6).joinToString("; ") { "${it.key}=${it.value.get()}" }
            log(
                "SOURCE[${provider.name}]: found=${found.get()}/100 playable=${playable.get()}/100 " +
                    "search_p50=${sP50}ms search_p95=${sP95}ms play_p50=${pP50}ms play_p95=${pP95}ms " +
                    "topFailures=[$topReasons]"
            )
        }
        }

        // 3. Combined ProviderRouter end-to-end (cold cache per track query)
        log("\n=== ROUTER END-TO-END 100-SONG BASELINE (COLD) ===")
        val router = ProviderRouter()
        LatencyTelemetry.clear()
        val routerSearchFirst = java.util.Collections.synchronizedList(mutableListOf<Long>())
        val routerSearchDone = java.util.Collections.synchronizedList(mutableListOf<Long>())
        val routerTapToByte = java.util.Collections.synchronizedList(mutableListOf<Long>())
        val rFound = java.util.concurrent.atomic.AtomicInteger(0)
        val rPlayable = java.util.concurrent.atomic.AtomicInteger(0)
        val rReasons = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>()
        val missingList = java.util.Collections.synchronizedList(mutableListOf<String>())
        val rSem = kotlinx.coroutines.sync.Semaphore(2)
        kotlinx.coroutines.coroutineScope {
            corpus.mapIndexed { idx, track ->
                async(kotlinx.coroutines.Dispatchers.IO) {
                    rSem.acquire()
                    kotlinx.coroutines.delay((idx % 2) * 80L)
                    try {
                        val q = "${track.title} ${track.artist}"
                        val t0 = System.currentTimeMillis()
                        var firstMs = -1L
                        var finalHits: List<SongInfo> = emptyList()
                        router.searchStream(q).collect { batch ->
                            if (firstMs < 0 && batch.isNotEmpty()) {
                                firstMs = System.currentTimeMillis() - t0
                            }
                            finalHits = batch
                        }
                        val doneMs = System.currentTimeMillis() - t0
                        routerSearchFirst += (if (firstMs >= 0) firstMs else doneMs)
                        routerSearchDone += doneMs

                        val strictChosen = finalHits.firstOrNull { matchesTrack(track, it) }
                        val chosen = strictChosen ?: finalHits.firstOrNull()
                        if (strictChosen != null) rFound.incrementAndGet()
                        else missingList += "${track.title} - ${track.artist} [strict_miss top=${finalHits.firstOrNull()?.let { "${it.title}/${it.artist}" }}]"
                        if (chosen == null) {
                            rReasons.computeIfAbsent("search_empty") { java.util.concurrent.atomic.AtomicInteger(0) }.incrementAndGet()
                        } else {
                            val p0 = System.currentTimeMillis()
                            val res = router.resolveStream(chosen.videoId, chosen.title, chosen.artist, chosen.durationSeconds, quality = StreamQuality.HIGH)
                            if (res is StreamResult.Failure) {
                                val r = res.reason.take(45)
                                rReasons.computeIfAbsent(r) { java.util.concurrent.atomic.AtomicInteger(0) }.incrementAndGet()
                                missingList += "${track.title} - ${track.artist} [${res.reason}]"
                            } else if (res is StreamResult.Success) {
                                val (ok, why) = checkPlayableFirstByte(res.streamUrl)
                                routerTapToByte += (System.currentTimeMillis() - p0)
                                if (ok) rPlayable.incrementAndGet() else {
                                    rReasons.computeIfAbsent(why) { java.util.concurrent.atomic.AtomicInteger(0) }.incrementAndGet()
                                    missingList += "${track.title} - ${track.artist} [$why]"
                                }
                            }
                        }
                        if ((idx + 1) % 25 == 0) {
                            log("  [Router] progress ${idx + 1}/100 (found=${rFound.get()}, playable=${rPlayable.get()})")
                        }
                    } finally {
                        rSem.release()
                    }
                }
            }.forEach { it.await() }
        }
        log(
            "ROUTER[baseline]: found=${rFound.get()}/100 playable=${rPlayable.get()}/100 " +
                "first_p50=${LatencyTelemetry.percentile(routerSearchFirst.toList(), 0.50)}ms first_p95=${LatencyTelemetry.percentile(routerSearchFirst.toList(), 0.95)}ms " +
                "done_p50=${LatencyTelemetry.percentile(routerSearchDone.toList(), 0.50)}ms done_p95=${LatencyTelemetry.percentile(routerSearchDone.toList(), 0.95)}ms " +
                "play_p50=${LatencyTelemetry.percentile(routerTapToByte.toList(), 0.50)}ms play_p95=${LatencyTelemetry.percentile(routerTapToByte.toList(), 0.95)}ms"
        )
        log("TOP FAILURES: ${rReasons.entries.sortedByDescending { it.value.get() }.take(8).associate { it.key to it.value.get() }}")
        // Strictly count real track matches (not wrong covers/remixes returned first!)
        val strictPlaylistTracks = listOf(
            BenchTrack("Counting Stars", "OneRepublic", "Playlist/Pop"),
            BenchTrack("Ignite", "K-391, Alan Walker, Julie Bergan, SEUNGRI", "Playlist/EDM"),
            BenchTrack("Hona Tha Pyar", "Atif Aslam, Hadiqa Kiani", "Playlist/Pakistani"),
            BenchTrack("Jag Ghoomeya (From \"Sultan\")", "Vishal-Shekhar, Rahat Fateh Ali Khan, Irshad Kamil", "Playlist/Bollywood"),
            BenchTrack("Tetudo 2", "Geeta Rabari", "Playlist/Gujarati"),
            BenchTrack("Chaniyacholi", "Jigardan Gadhavi", "Playlist/Gujarati"),
            BenchTrack("Faded (Remastered)", "Alan Walker", "Playlist/EDM"),
            BenchTrack("Blinding Lights (feat. Rosalía)", "The Weeknd", "Playlist/Pop"),
            BenchTrack("STAY (with Justin Bieber)", "The Kid LAROI, Justin Bieber", "Playlist/Pop"),
            BenchTrack("Señorita", "Shawn Mendes, Camila Cabello", "Playlist/Pop"),
            BenchTrack("Kesariya (From \"Brahmastra\")", "Pritam, Arijit Singh, Amitabh Bhattacharya", "Playlist/Hindi"),
            BenchTrack("Apna Bana Le (From \"Bhediya\")", "Sachin-Jigar, Arijit Singh, Amitabh Bhattacharya", "Playlist/Hindi"),
            BenchTrack("Kun Faya Kun", "A.R. Rahman, Javed Ali, Mohit Chauhan", "Playlist/Sufi"),
            BenchTrack("Tajdar-e-Haram", "Atif Aslam", "Playlist/Pakistani"),
            BenchTrack("Afreen Afreen (Coke Studio Season 9)", "Rahat Fateh Ali Khan, Momina Mustehsan", "Playlist/Pakistani"),
            BenchTrack("295", "Sidhu Moose Wala", "Playlist/Punjabi"),
            BenchTrack("Excuses", "AP Dhillon, Gurinder Gill, Intense", "Playlist/Punjabi"),
            BenchTrack("Viva La Vida", "Coldplay", "Playlist/Rock"),
            BenchTrack("Numb", "Linkin Park", "Playlist/Rock"),
            BenchTrack("Shape of You", "Ed Sheeran", "Playlist/Pop")
        )
        log("\n=== PLAYLIST-IMPORT STRICT MATCH BASELINE (spotify_ refs, 20 messy tracks) ===")
        val plResolveLatencies = java.util.Collections.synchronizedList(mutableListOf<Long>())
        var plPlayable = 0
        val plFailures = mutableListOf<String>()
        for ((idx, pt) in strictPlaylistTracks.withIndex()) {
            val p0 = System.currentTimeMillis()
            val res = router.resolveStream("spotify_test_$idx", pt.title, pt.artist, 0L, quality = StreamQuality.HIGH)
            val dt = System.currentTimeMillis() - p0
            if (res is StreamResult.Success) {
                val (ok, why) = checkPlayableFirstByte(res.streamUrl)
                plResolveLatencies += (System.currentTimeMillis() - p0)
                if (ok) plPlayable++ else plFailures += "${pt.title} [$why]"
            } else if (res is StreamResult.Failure) {
                plResolveLatencies += dt
                val tailEvents = LatencyTelemetry.snapshotProviderEvents().takeLast(6).joinToString(" | ") { "${it.provider}:${it.operation}:${it.elapsedMs}ms:${it.errorReason ?: "ok"}" }
                plFailures += "${pt.title} [${res.reason.take(45)} :: $tailEvents]"
            }
        }
        log(
            "PLAYLIST_BASELINE: playable=$plPlayable/${strictPlaylistTracks.size} " +
                "p50=${LatencyTelemetry.percentile(plResolveLatencies, 0.50)}ms p95=${LatencyTelemetry.percentile(plResolveLatencies, 0.95)}ms " +
                "failures=$plFailures"
        )
    }
}

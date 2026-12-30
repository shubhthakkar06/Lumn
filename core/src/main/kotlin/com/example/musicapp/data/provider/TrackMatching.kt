package com.example.musicapp.data.provider

import com.example.musicapp.data.network.SongInfo

/**
 * Shared "is this the same recording?" check used before any provider plays a search hit in
 * place of the requested song. Every fallback must pass it, so a missing song fails visibly
 * instead of quietly playing something unrelated.
 */
object TrackMatching {
    /** Minimum [confidence] for a search hit to stand in for the requested track. */
    const val MIN_CONFIDENCE = 0.76

    private val versionWords = listOf(
        "live", "remix", "slowed", "reverb", "acoustic", "instrumental", "karaoke",
        "cover", "sped", "lofi", "lo fi", "garba", "unplugged",
        "female", "male", "duet", "jhankar", "reprise", "salman", "8d"
    )

    private val artistStopWords = setOf("and", "feat", "featuring", "ft", "with", "the", "official", "music", "topic", "vevo", "records")

    fun confidence(queryTitle: String, queryArtist: String, queryDurationSeconds: Long, candidate: SongInfo): Double {
        val wantedTitle = normalize(queryTitle)
        val actualTitle = normalize(candidate.title)
        val wantedArtist = normalize(queryArtist)
        val actualArtist = normalize(candidate.artist)
        if (wantedTitle.isBlank() || actualTitle.isBlank()) return 0.0

        val titleScore = when {
            actualTitle == wantedTitle -> 1.0
            actualTitle.replace(" ", "") == wantedTitle.replace(" ", "") -> 0.96
            actualTitle.contains(wantedTitle) || wantedTitle.contains(actualTitle) -> 0.86
            else -> similarity(wantedTitle, actualTitle)
        }
        val artistScore = when {
            wantedArtist.isBlank() -> 0.72
            actualArtist == wantedArtist -> 1.0
            actualArtist.replace(" ", "") == wantedArtist.replace(" ", "") -> 0.96
            actualArtist.contains(wantedArtist) || wantedArtist.contains(actualArtist) -> 0.9
            actualArtist.replace(" ", "").contains(wantedArtist.replace(" ", "")) -> 0.88
            else -> tokenOverlap(wantedArtist, actualArtist)
        }
        if (wantedArtist.isNotBlank() && hasConflictingPerformerSegment(queryArtist, candidate.artist)) return 0.0
        val collabMatchesSinglePrimary = wantedArtist.isNotBlank() && run {
            val wantedSegs = queryArtist.split(Regex("[,&/;]|\\bfeat(?:uring)?\\.?\\b|\\bft\\.?\\b", RegexOption.IGNORE_CASE))
                .map { seg -> normalize(seg).split(Regex("\\s+")).filter { it.length > 1 && it !in artistStopWords } }
                .filter { it.isNotEmpty() }
            val candArtistTokens = actualArtist.split(Regex("\\s+")).filter { it.length > 1 && it !in artistStopWords }.toSet()
            wantedSegs.size >= 2 && candArtistTokens.isNotEmpty() && wantedSegs.any { seg ->
                seg.all { tok -> candArtistTokens.any { c -> tokenMatches(tok, c) } }
            }
        }
        val effectiveArtistScore = if (collabMatchesSinglePrimary) maxOf(artistScore, 0.72) else artistScore
        if (effectiveArtistScore < 0.45) return 0.0

        // Version words carry meaning (live/remix/slowed/female/male edits): both sides must agree.
        val wantedVersions = versionWords.filter { hasVersionWord(wantedTitle, it) }
        val candidateVersions = versionWords.filter { hasVersionWord(actualTitle, it) }
        if (candidateVersions.any { it !in wantedVersions }) return 0.0
        if (wantedVersions.any { it !in candidateVersions }) return 0.0

        val candidateDuration = candidate.durationSeconds
        val durationScore = if (queryDurationSeconds > 0 && candidateDuration > 0) {
            val difference = kotlin.math.abs(queryDurationSeconds - candidateDuration)
            if (difference > maxOf(20L, (queryDurationSeconds * 0.16).toLong())) return 0.0
            1.0 - (difference.toDouble() / maxOf(queryDurationSeconds, candidateDuration).toDouble())
        } else 0.72
        return titleScore * 0.62 + effectiveArtistScore * 0.28 + durationScore * 0.10
    }

    /** Strips edition/featured tags (`(feat. ...)`, `- Remastered`, `(From "...")`) while keeping musical version tags. */
    fun cleanTitle(value: String): String = value
        .replace(Regex("\\([^)]*\\)|\\[[^]]*]")) { match ->
            val label = match.value.lowercase()
            if (versionWords.any { hasVersionWord(label, it) }) " ${match.value}" else " "
        }
        .replace(Regex("\\s*-\\s*(?:remaster(?:ed)?|radio edit|single version|deluxe(?: edition)?|explicit|clean).*$", RegexOption.IGNORE_CASE), " ")
        .replace(Regex("\\s+"), " ")
        .trim()

    /**
     * Generates >= 3 normalized query variants for imported playlist tracks and collaborations
     * (e.g. `"Ignite"` + `"K-391, Alan Walker, Julie Bergan, SEUNGRI"` tries primary, second artist, and clean title).
     */
    fun queryVariants(title: String?, artist: String?): List<String> {
        val rawTitle = title.orEmpty().trim()
        val cleanedTitle = cleanTitle(rawTitle).ifBlank { rawTitle }
        if (cleanedTitle.isBlank()) return emptyList()
        val rawArtist = artist.orEmpty().trim()
        val segments = rawArtist
            .split(Regex("[,&/;]|\\bfeat(?:uring)?\\.?\\b|\\bft\\.?\\b|\\bwith\\b", RegexOption.IGNORE_CASE))
            .map { it.replace(Regex("\\s+"), " ").trim() }
            .filter { it.isNotBlank() }

        val variants = LinkedHashSet<String>()
        if (segments.isNotEmpty()) {
            variants += "$cleanedTitle ${segments[0]}"
            if (segments.size >= 2) {
                variants += "$cleanedTitle ${segments[1]}"
                variants += "$cleanedTitle ${segments.take(2).joinToString(" ")}"
            }
        }
        if (rawArtist.isNotBlank()) {
            variants += "$cleanedTitle $rawArtist"
        }
        variants += cleanedTitle
        return variants.toList()
    }

    /** Best playable hit that passes [MIN_CONFIDENCE], or null. */
    fun bestPlayable(title: String?, artist: String?, durationSeconds: Long, hits: List<SongInfo>): SongInfo? =
        hits.asSequence()
            .filter { !it.audioStreamUrl.isNullOrBlank() }
            .map { it to confidence(title.orEmpty(), artist.orEmpty(), durationSeconds, it) }
            .filter { (_, score) -> score >= MIN_CONFIDENCE }
            .maxByOrNull { (candidate, score) -> score + kotlin.math.ln1p(candidate.popularityScore.toDouble()) * 0.001 }
            ?.first

    private fun stripAccents(value: String): String {
        val nfd = java.text.Normalizer.normalize(value, java.text.Normalizer.Form.NFD)
        return Regex("\\p{M}+").replace(nfd, "")
    }

    fun normalize(value: String): String = stripAccents(value).lowercase()
        .replace(Regex("\\b(official|audio|video|lyrics?|lyric video|visuali[sz]er|hd|hq|4k|remaster(?:ed)?|radio edit|deluxe|single version)\\b", RegexOption.IGNORE_CASE), " ")
        .replace(Regex("\\([^)]*\\)|\\[[^]]*]")) { match ->
            val label = match.value.lowercase()
            if (versionWords.any(label::contains)) label else " "
        }
        .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
        .trim()

    private fun hasVersionWord(normalizedText: String, word: String): Boolean {
        return Regex("\\b${Regex.escape(word)}\\b", RegexOption.IGNORE_CASE).containsMatchIn(normalizedText)
    }

    /**
     * Prevents matching a female/different vocalist cover onto a male original when both share a
     * music director credit (e.g. "Vishal & Shekhar, Rahat Fateh Ali Khan" vs "Vishal & Shekhar, Neha Bhasin").
     */
    fun hasConflictingPerformerSegment(wantedRaw: String, candidateRaw: String): Boolean {
        fun segmentsOf(raw: String): List<List<String>> = raw
            .split(Regex("[,&/;]|\\band\\b|\\bfeat(?:uring)?\\.?\\b|\\bft\\.?\\b|\\bwith\\b", RegexOption.IGNORE_CASE))
            .map { seg ->
                normalize(seg).split(Regex("\\s+")).filter { it.length > 1 && it !in artistStopWords }
            }
            .filter { it.isNotEmpty() }

        val wantedSegs = segmentsOf(wantedRaw)
        val candSegs = segmentsOf(candidateRaw)
        if (wantedSegs.isEmpty() || candSegs.isEmpty()) return false
        val candTokens = candSegs.flatten().toSet()
        val candJoined = normalize(candidateRaw).replace(" ", "")
        // If any multi-word featured artist segment in the wanted credits (e.g. "Rahat Fateh Ali Khan")
        // is completely absent from candidate credits while the candidate introduces a different
        // multi-word artist (e.g. "Neha Bhasin"), reject the swap.
        val missingDistinctSinger = wantedSegs.any { seg ->
            val joinedSeg = seg.joinToString("")
            seg.size >= 3 &&
                !(joinedSeg.length >= 5 && candJoined.contains(joinedSeg)) &&
                seg.none { tok -> candTokens.any { cand -> tokenMatches(tok, cand) } }
        }
        val wantedTokens = wantedSegs.flatten().toSet()
        val extraDistinctSinger = candSegs.any { seg ->
            seg.size >= 2 && seg.none { tok -> wantedTokens.any { w -> tokenMatches(tok, w) } }
        }
        if (missingDistinctSinger && extraDistinctSinger) return true

        // Also if every multi-word artist segment in `wanted` fails to match while `candidate` has
        // unmatched singer segments, reject (covers 2-word solo lead replaced via composer overlap).
        if (wantedSegs.size >= 2) {
            val multiWanted = wantedSegs.filter { it.size >= 2 }
            if (multiWanted.isNotEmpty() &&
                multiWanted.all { seg -> seg.none { tok -> candTokens.any { c -> tokenMatches(tok, c) } } } &&
                extraDistinctSinger
            ) return true
        }
        return false
    }

    private fun tokenOverlap(a: String, b: String): Double {
        val wanted = a.split(Regex("\\s+")).filter { it.length > 1 && it !in artistStopWords }.toSet()
        val found = b.split(Regex("\\s+")).filter { it.length > 1 && it !in artistStopWords }.toSet()
        if (wanted.isEmpty() || found.isEmpty()) return 0.0
        return wanted.count { token ->
            found.any { cand -> tokenMatches(token, cand) }
        }.toDouble() / wanted.size
    }

    fun tokenMatches(token: String, cand: String): Boolean {
        if (cand == token || cand.startsWith(token) || token.startsWith(cand)) return true
        if (similarity(token, cand) >= 0.72) return true
        val pToken = phonetic(token)
        val pCand = phonetic(cand)
        return pToken.isNotEmpty() && pCand.isNotEmpty() && pToken[0] == pCand[0] &&
            (pToken == pCand || similarity(pToken, pCand) >= 0.72)
    }

    internal fun phonetic(s: String): String = s.lowercase()
        .replace("chh", "c")
        .replace(Regex("([bcdfgjkpst])h"), "$1")
        .replace("aa", "a")
        .replace("ee", "i")
        .replace("oo", "u")
        .replace('y', 'i')
        .replace('w', 'v')
        .replace('z', 'j')

    private fun similarity(a: String, b: String): Double {
        if (a.isBlank() || b.isBlank()) return 0.0
        val previous = IntArray(b.length + 1) { it }
        for (i in a.indices) {
            var diagonal = previous[0]
            previous[0] = i + 1
            for (j in b.indices) {
                val old = previous[j + 1]
                previous[j + 1] = minOf(previous[j + 1] + 1, previous[j] + 1, diagonal + if (a[i] == b[j]) 0 else 1)
                diagonal = old
            }
        }
        return 1.0 - previous[b.length].toDouble() / maxOf(a.length, b.length)
    }
}

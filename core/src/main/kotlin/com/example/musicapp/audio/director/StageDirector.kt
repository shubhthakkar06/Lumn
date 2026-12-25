package com.example.musicapp.audio.director

import com.example.musicapp.audio.hrtf.BundledResourceHrtfProvider
import com.example.musicapp.audio.stems.StemRole
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Dynamic, section-aware 3D Stage Director (Milestone 3).
 *
 * Generates a deterministic, validated [StageScore] per `(trackId, modelVersion)` using candidate
 * optimization over spectral fit, pairwise angular separation (>= 40-60 deg), measured track features,
 * section roles, and stem-separation quality / generic-HRTF safety guards.
 */
object StageDirector {

    fun compose(
        trackId: String,
        title: String,
        artist: String,
        modelVersion: String,
        analysis: TrackAnalysis,
        hrtfPackId: String = BundledResourceHrtfProvider.PACK_MIT_KEMAR
    ): StageScore {
        val roles = analysis.globalRms.keys.toList()
        val seed = computeSeed(trackId, modelVersion, analysis)

        // Two-stage residual & beat/section reliability guard (backed by 20-track empirical distribution):
        // - > 8% residual: anchor OTHER (residual-folded) front-center with low reverb, penalize OTHER confidence
        // - > 12% residual or unreliable beats/sections (< 0.45 / < 0.50): full track azimuth-only restraint
        val mildResidual = analysis.rawResidualRmsRatio > PerceptualConfig.LOW_QUALITY_RESIDUAL_THRESHOLD
        val severeResidual = analysis.rawResidualRmsRatio > PerceptualConfig.SEVERE_RESIDUAL_THRESHOLD
        val beatUnreliable = analysis.beatConfidence < 0.45f || analysis.sectionConfidence < 0.50f
        val baseConfidence = computeConfidence(analysis, severeResidual)
        val stemConfidences = roles.associateWith { role ->
            var sc = baseConfidence
            if (role == StemRole.OTHER && mildResidual) {
                sc = (sc - analysis.rawResidualRmsRatio * 2.5f).coerceIn(0.28f, 0.62f)
            }
            sc.coerceIn(0.25f, 0.96f)
        }
        val lowConfidenceReason = when {
            severeResidual -> "Severe residual ${(analysis.rawResidualRmsRatio * 100f).toInt()}% > 12%; azimuth-only restraint + centered OTHER applied"
            mildResidual -> "Residual ${(analysis.rawResidualRmsRatio * 100f).toInt()}% > 8%; residual-folded OTHER centered with low reverb"
            beatUnreliable -> "Irregular tempo/rubato or flat section novelty (beatConf=${"%.2f".format(analysis.beatConfidence)}, secConf=${"%.2f".format(analysis.sectionConfidence)})"
            analysis.activeStemCount <= 2 -> "Sparse mix (${analysis.activeStemCount} active stems)"
            analysis.mixWidth > 0.82f -> "Already hyper-wide stereo mix (width=${"%.2f".format(analysis.mixWidth)})"
            baseConfidence < 0.65f -> "Low analysis confidence (${"%.2f".format(baseConfidence)})"
            else -> null
        }

        val restraint = severeResidual ||
            beatUnreliable ||
            baseConfidence < 0.65f ||
            analysis.activeStemCount <= 2 ||
            analysis.mixWidth > 0.82f
        val azimuthOnly = severeResidual || baseConfidence < 0.70f

        val timelines = LinkedHashMap<StemRole, MutableList<StageKeyframe>>(roles.size).apply {
            roles.forEach { put(it, mutableListOf()) }
        }

        // Priority ordering for solver: anchor center stems first, supporting harmonics & air next
        val solverOrder = listOf(
            StemRole.VOCALS,
            StemRole.OTHER,
            StemRole.BASS,
            StemRole.DRUMS,
            StemRole.PIANO,
            StemRole.GUITAR
        ).filter { it in roles } + roles.filter {
            it !in setOf(StemRole.VOCALS, StemRole.OTHER, StemRole.BASS, StemRole.DRUMS, StemRole.PIANO, StemRole.GUITAR)
        }

        var prevSectionTargets = emptyMap<StemRole, Pair<Float, Float>>() // (az, el)
        val lastMoveEndMs = HashMap<StemRole, Long>()

        for ((secIdx, sec) in analysis.sections.withIndex()) {
            // Decide which <= MAX_SIMULTANEOUS_MOVERS stems are allowed to change position in this section
            val allowedMovers: Set<StemRole> = if (secIdx == 0) {
                roles.toSet()
            } else {
                selectMoversForSection(
                    sec = sec,
                    roles = roles,
                    prevTargets = prevSectionTargets,
                    lastMoveEndMs = lastMoveEndMs,
                    restraint = restraint
                )
            }

            // Lock non-moving stems to their held positions FIRST so movers never collide with held stems
            val lockedPositions = if (secIdx == 0) {
                emptyMap()
            } else {
                roles.filter { it !in allowedMovers && it in prevSectionTargets }
                    .associateWith { prevSectionTargets.getValue(it) }
            }

            // 1. Optimize (az, el) for free/moving stems around all locked positions
            val secTargets = optimizeSectionPositions(
                secIdx = secIdx,
                sec = sec,
                solverOrder = solverOrder,
                lockedPositions = lockedPositions,
                analysis = analysis,
                seed = seed,
                restraint = restraint,
                azimuthOnly = azimuthOnly,
                highResidual = mildResidual,
                confidence = baseConfidence,
                prevSectionTargets = prevSectionTargets
            )

            // 2. Keep within-section motion budget bounded to <= 2 movers at secIdx == 0 too
            val movingRoles = if (secIdx == 0) {
                selectMoversForSection(sec, roles, emptyMap(), lastMoveEndMs, restraint)
            } else {
                allowedMovers
            }

            val spanMs = (sec.endMs - sec.startMs).coerceAtLeast(1L)

            for (role in roles) {
                val stats = sec.stemStats[role]
                val isActive = (stats?.activeFraction ?: 1f) >= 0.08f
                val (targetAz, targetEl) = secTargets[role] ?: (0f to 0f)
                val dist = computeDistance(role, sec.role, restraint, mildResidual)
                val gainTrimDb = computeGainTrimDb(role, sec.role, restraint, isActive)
                val reverbSend = computeReverbSend(role, sec.role, stats, mildResidual, restraint)

                val kfList = timelines[role]!!
                if (secIdx == 0) {
                    kfList += StageKeyframe(
                        tMs = sec.startMs,
                        azimuthDeg = targetAz,
                        elevationDeg = targetEl,
                        distance = dist,
                        gainTrimDb = gainTrimDb,
                        reverbSend = reverbSend,
                        transition = TransitionSpec(TransitionType.HOLD, 0),
                        active = isActive
                    )
                    // Subtle mid-section drift or rhythmic gated alternation only if selected & long enough
                    if (role in movingRoles && spanMs >= 10_000L && !restraint) {
                        addWithinSectionMotion(
                            role = role,
                            sec = sec,
                            stats = stats,
                            bpm = analysis.bpm,
                            baseAz = targetAz,
                            baseEl = targetEl,
                            dist = dist,
                            gainDb = gainTrimDb,
                            rev = reverbSend,
                            azimuthOnly = azimuthOnly,
                            otherTargets = secTargets,
                            out = kfList,
                            lastMoveEndMs = lastMoveEndMs
                        )
                    }
                    prevSectionTargets = secTargets
                    continue
                }

                val prevKf = kfList.last()
                val dAz = abs(StageScore.wrapAngleDeg(targetAz - prevKf.azimuthDeg))
                val dEl = abs(targetEl - prevKf.elevationDeg)
                val angularDelta = kotlin.math.sqrt(dAz * dAz + dEl * dEl)
                val lastEnd = lastMoveEndMs[role] ?: -10_000L
                val dwellElapsed = sec.startMs - lastEnd

                if (role !in movingRoles || angularDelta < 3f || dwellElapsed < PerceptualConfig.MIN_DWELL_MS) {
                    // Hold previous direction while smoothly adjusting trim / reverb / active state
                    kfList += StageKeyframe(
                        tMs = sec.startMs,
                        azimuthDeg = prevKf.azimuthDeg,
                        elevationDeg = prevKf.elevationDeg,
                        distance = dist,
                        gainTrimDb = gainTrimDb,
                        reverbSend = reverbSend,
                        transition = TransitionSpec(TransitionType.HOLD, 0),
                        active = isActive
                    )
                } else {
                    // Decide between silent-boundary RELOCATE (150-400 ms) vs smooth GLIDE/DRIFT (<= 20 deg/s).
                    // Only delay relocation into a mid-section quietEdge if no other stem is targeting near prevKf.
                    val othersTargetNearOld = secTargets.any { (otherR, oPos) ->
                        otherR != role && StageScore.angularDistanceDeg(prevKf.azimuthDeg, prevKf.elevationDeg, oPos.first, oPos.second) <
                            PerceptualConfig.MIN_PAIRWISE_SEPARATION_DEG + 1.0f
                    }
                    val quietEdge = if (othersTargetNearOld) null else stats?.quietWindowsMs?.firstOrNull {
                        it >= sec.startMs && it <= sec.startMs + min(4_000L, spanMs / 3)
                    }
                    val hRate = if (sec.role == StageSectionRole.PRE_CHORUS) 16f else 8f
                    val vRate = 8f
                    val reqGlideMs = max((dAz / hRate) * 1000f, (dEl / vRate) * 1000f).toInt().coerceAtLeast(800)
                    val maxSafeGlideMs = (spanMs - 400L).coerceAtLeast(0L)
                    val canRelocate = quietEdge != null || (stats?.activeFraction ?: 1f) < 0.28f ||
                        sec.role == StageSectionRole.BRIDGE || reqGlideMs > min(6_000L, maxSafeGlideMs)

                    if (canRelocate && spanMs >= PerceptualConfig.MIN_DWELL_MS) {
                        val relocTime = quietEdge ?: sec.startMs
                        val xfadeMs = 260
                        if (relocTime > prevKf.tMs) {
                            kfList += prevKf.copy(
                                tMs = relocTime,
                                gainTrimDb = gainTrimDb,
                                reverbSend = reverbSend,
                                transition = TransitionSpec(TransitionType.HOLD, 0),
                                active = isActive
                            )
                        }
                        kfList += StageKeyframe(
                            tMs = relocTime + xfadeMs,
                            azimuthDeg = targetAz,
                            elevationDeg = targetEl,
                            distance = dist,
                            gainTrimDb = gainTrimDb,
                            reverbSend = reverbSend,
                            transition = TransitionSpec(TransitionType.RELOCATE, xfadeMs),
                            active = isActive
                        )
                        lastMoveEndMs[role] = relocTime + xfadeMs
                    } else if (reqGlideMs <= maxSafeGlideMs) {
                        // Gentle GLIDE or DRIFT strictly obeying <= 20 deg/s horizontal & <= 10 deg/s vertical
                        val transitionType = if (hRate > 10f) TransitionType.GLIDE else TransitionType.DRIFT
                        if (sec.startMs > prevKf.tMs) {
                            kfList += prevKf.copy(
                                tMs = sec.startMs,
                                transition = TransitionSpec(TransitionType.HOLD, 0),
                                active = isActive
                            )
                        }
                        kfList += StageKeyframe(
                            tMs = sec.startMs + reqGlideMs,
                            azimuthDeg = targetAz,
                            elevationDeg = targetEl,
                            distance = dist,
                            gainTrimDb = gainTrimDb,
                            reverbSend = reverbSend,
                            transition = TransitionSpec(transitionType, reqGlideMs),
                            active = isActive
                        )
                        lastMoveEndMs[role] = sec.startMs + reqGlideMs
                    } else {
                        kfList += prevKf.copy(
                            tMs = sec.startMs,
                            gainTrimDb = gainTrimDb,
                            reverbSend = reverbSend,
                            transition = TransitionSpec(TransitionType.HOLD, 0),
                            active = isActive
                        )
                    }
                }
            }
            prevSectionTargets = secTargets.mapValues { (role, _) ->
                val last = timelines[role]?.lastOrNull()
                if (last != null) last.azimuthDeg to last.elevationDeg else secTargets[role]!!
            }
        }

        // Enforce final global concurrency cap <= 2 simultaneous movers across all keyframes cleanly
        enforceGlobalConcurrencyBudget(timelines)

        val stageSections = analysis.sections.map {
            StageSection(label = it.label, startMs = it.startMs, endMs = it.endMs)
        }
        return StageScore(
            trackId = trackId,
            title = title,
            artist = artist,
            modelVersion = modelVersion,
            seed = seed,
            bpm = analysis.bpm,
            durationMs = analysis.durationMs,
            confidence = baseConfidence,
            hrtfPackId = hrtfPackId,
            stemRoles = roles,
            sections = stageSections,
            stems = timelines,
            rawResidualRmsRatio = analysis.rawResidualRmsRatio,
            azimuthOnly = azimuthOnly,
            lowConfidenceReason = lowConfidenceReason,
            beatConfidence = analysis.beatConfidence,
            sectionConfidence = analysis.sectionConfidence,
            stemConfidences = stemConfidences
        )
    }

    private fun optimizeSectionPositions(
        secIdx: Int,
        sec: AnalyzedSection,
        solverOrder: List<StemRole>,
        lockedPositions: Map<StemRole, Pair<Float, Float>>,
        analysis: TrackAnalysis,
        seed: Long,
        restraint: Boolean,
        azimuthOnly: Boolean,
        highResidual: Boolean,
        confidence: Float,
        prevSectionTargets: Map<StemRole, Pair<Float, Float>>
    ): Map<StemRole, Pair<Float, Float>> {
        val placed = LinkedHashMap<StemRole, Pair<Float, Float>>(solverOrder.size)
        placed.putAll(lockedPositions)
        val elGrid = if (azimuthOnly) listOf(0f) else listOf(-24f, -12f, 0f, 14f, 26f)
        val spreadScale = if (analysis.mixWidth > 0.65f) 0.78f else 1.0f

        for (role in solverOrder) {
            if (role in placed) continue
            val stats = sec.stemStats[role]
            val centroid = stats?.spectralCentroidHz ?: analysis.globalCentroidsHz[role] ?: 1000f
            val sustained = stats?.sustainedness ?: analysis.globalSustainedness[role] ?: 0.5f

            // Build allowed candidate azimuths obeying Fix 3 & Fix 4 strictly
            val allowRear = !restraint &&
                !highResidual &&
                confidence >= 0.75f &&
                role !in setOf(StemRole.VOCALS, StemRole.DRUMS, StemRole.BASS) &&
                sustained >= 0.45f

            val baseAzGrid: List<Float> = when {
                highResidual && role == StemRole.OTHER -> listOf(-18f, -14f, -10f, 10f, 14f, 18f)
                highResidual && role == StemRole.VOCALS -> listOf(-26f, -24f, -22f, 22f, 24f, 26f)
                role == StemRole.VOCALS -> listOf(-14f, -6f, 0f, 6f, 14f)
                highResidual && role == StemRole.BASS -> listOf(-66f, -60f, 60f, 66f, -48f, 48f)
                role == StemRole.BASS -> listOf(-18f, -8f, 0f, 8f, 18f, -44f, 44f, -60f, 60f)
                else -> buildList {
                    for (a in -108..108 step 2) add(a.toFloat())
                    if (allowRear) {
                        addAll(listOf(-136f, -122f, 122f, 136f))
                    }
                }
            }

            var bestAz = 0f
            var bestEl = 0f
            var bestScore = Float.NEGATIVE_INFINITY

            for (rawAz in baseAzGrid) {
                val az = if (azimuthOnly || highResidual || role == StemRole.VOCALS || role == StemRole.BASS) {
                    rawAz
                } else {
                    (rawAz * spreadScale).coerceIn(-140f, 140f)
                }
                for (el in elGrid) {
                    if (role == StemRole.VOCALS && el < 0f) continue
                    if (role == StemRole.BASS && el > 0f) continue

                    val score = scoreCandidate(
                        role = role,
                        az = az,
                        el = el,
                        centroidHz = centroid,
                        sustained = sustained,
                        sec = sec,
                        secIdx = secIdx,
                        seed = seed,
                        restraint = restraint,
                        highResidual = highResidual,
                        placed = placed,
                        analysis = analysis,
                        prevPos = prevSectionTargets[role]
                    )
                    if (score > bestScore) {
                        bestScore = score
                        bestAz = az
                        bestEl = el
                    }
                }
            }
            placed[role] = bestAz to bestEl
        }

        // Guarantee strict >= 40.5 deg separation even when greedy azimuthOnly placement tightens gaps:
        // assign all unlocked roles onto well-spaced [-108..+108] slots keeping lockedPositions intact.
        val hasCollision = placed.entries.any { (ra, pa) ->
            placed.entries.any { (rb, pb) ->
                ra != rb && StageScore.angularDistanceDeg(pa.first, pa.second, pb.first, pb.second) <
                    PerceptualConfig.MIN_PAIRWISE_SEPARATION_DEG + 0.5f
            }
        }
        if (hasCollision && lockedPositions.isEmpty()) {
            val cleanAzSlots = if (highResidual) {
                listOf(-18f, 24f, -64f, 66f, -108f, 108f)
            } else {
                listOf(-20f, 22f, -64f, 65f, -108f, 108f)
            }
            // Place OTHER first when highResidual, VOCALS/BASS front/near-front, rest spread evenly
            val orderedRoles = if (highResidual) {
                listOf(StemRole.OTHER, StemRole.VOCALS, StemRole.BASS, StemRole.DRUMS, StemRole.PIANO, StemRole.GUITAR)
            } else {
                listOf(StemRole.VOCALS, StemRole.OTHER, StemRole.BASS, StemRole.DRUMS, StemRole.PIANO, StemRole.GUITAR)
            }.filter { it in placed } + placed.keys.filter { it !in setOf(StemRole.OTHER, StemRole.VOCALS, StemRole.BASS, StemRole.DRUMS, StemRole.PIANO, StemRole.GUITAR) }
            orderedRoles.forEachIndexed { idx, r ->
                val az = cleanAzSlots[idx % cleanAzSlots.size]
                val el = if (azimuthOnly) 0f else (placed[r]?.second ?: 0f)
                placed[r] = az to el
            }
        } else if (hasCollision) {
            // Re-pack unlocked stems around fixed lockedPositions across clean azimuth/elevation candidates
            val pool = buildList {
                for (a in -108..108 step 4) {
                    for (e in elGrid) add(a.toFloat() to e)
                }
            }
            for (r in solverOrder) {
                if (r in lockedPositions) continue
                val cur = placed.getValue(r)
                val collides = placed.any { (otherR, pos) ->
                    otherR != r && StageScore.angularDistanceDeg(cur.first, cur.second, pos.first, pos.second) <
                        PerceptualConfig.MIN_PAIRWISE_SEPARATION_DEG + 0.5f
                }
                if (collides) {
                    val alt = pool.firstOrNull { (ca, ce) ->
                        (r != StemRole.VOCALS || ce >= 0f) &&
                            (r != StemRole.BASS || ce <= 0f) &&
                            (!highResidual || r != StemRole.OTHER || abs(ca) <= 18f) &&
                            placed.all { (otherR, pos) ->
                                otherR == r || StageScore.angularDistanceDeg(ca, ce, pos.first, pos.second) >=
                                    PerceptualConfig.MIN_PAIRWISE_SEPARATION_DEG + 0.5f
                            }
                    }
                    if (alt != null) placed[r] = alt
                }
            }
        }
        return placed
    }

    private fun scoreCandidate(
        role: StemRole,
        az: Float,
        el: Float,
        centroidHz: Float,
        sustained: Float,
        sec: AnalyzedSection,
        secIdx: Int,
        seed: Long,
        restraint: Boolean,
        highResidual: Boolean,
        placed: Map<StemRole, Pair<Float, Float>>,
        analysis: TrackAnalysis,
        prevPos: Pair<Float, Float>?
    ): Float {
        var score = 0f

        // 1. Pairwise angular separation across ALL placed stems + trajectory midpoint check
        for ((otherRole, pos) in placed) {
            val dist = StageScore.angularDistanceDeg(az, el, pos.first, pos.second)
            if (dist < PerceptualConfig.MIN_PAIRWISE_SEPARATION_DEG + 0.5f) {
                return -1_000_000f + dist * 100f
            }
            if (prevPos != null) {
                // Ensure a glide/drift from prevPos -> (az, el) does not pass < 40.5 deg past an active stem
                for (alpha in floatArrayOf(0.25f, 0.5f, 0.75f)) {
                    val midAz = StageScore.wrapAngleDeg(prevPos.first + StageScore.wrapAngleDeg(az - prevPos.first) * alpha)
                    val midEl = prevPos.second + (el - prevPos.second) * alpha
                    val midDist = StageScore.angularDistanceDeg(midAz, midEl, pos.first, pos.second)
                    if (midDist < PerceptualConfig.MIN_PAIRWISE_SEPARATION_DEG + 0.5f) {
                        return -1_000_000f + midDist * 100f
                    }
                }
            }
            val otherCentroid = sec.stemStats[otherRole]?.spectralCentroidHz ?: analysis.globalCentroidsHz[otherRole] ?: 1000f
            val bandRatio = abs(ln(max(40f, centroidHz) / max(40f, otherCentroid))) / ln(2f)
            val wantedSep = if (bandRatio < 1.1f) PerceptualConfig.PREFERRED_SEPARATION_DEG else 48f
            score += min(dist, wantedSep) * 2.2f
        }

        // 2. Spectral & perceptual role fit
        when (role) {
            StemRole.VOCALS -> {
                score -= abs(az) * 2.0f
                if (el in 8f..20f) score += 16f
            }
            StemRole.BASS -> {
                score -= abs(az) * 1.4f
                if (el <= -12f) score += 18f
            }
            StemRole.DRUMS -> {
                // Bright drums/hats tolerate elevation gently
                if (centroidHz > 3000f && el > 8f) score += 10f
                if (abs(az) in 35f..82f) score += 14f
            }
            StemRole.OTHER -> {
                if (highResidual) {
                    score -= abs(az) * 3.0f
                } else if (sustained > 0.55f && abs(az) > 90f) {
                    score += 12f
                }
            }
            StemRole.PIANO, StemRole.GUITAR -> {
                if (abs(az) in 42f..96f) score += 12f
                if (centroidHz > 1800f && el in 6f..22f) score += 8f
            }
        }

        // 3. Section role shaping
        when (sec.role) {
            StageSectionRole.PRE_CHORUS -> score -= abs(az) * 0.25f // slight inward focus before drop
            StageSectionRole.CHORUS, StageSectionRole.DROP -> {
                if (role !in setOf(StemRole.VOCALS, StemRole.BASS) && !restraint) {
                    score += abs(az) * 0.16f // wider epic chorus
                }
            }
            StageSectionRole.BRIDGE -> {
                if (prevPos != null) {
                    val shift = StageScore.angularDistanceDeg(az, el, prevPos.first, prevPos.second)
                    score += min(shift, 90f) * 0.45f // encourage contrasting bridge stage
                }
            }
            else -> Unit
        }

        // 4. Song-unique seed + feature bias so no two tracks share a fixed template ("drums right" forbidden)
        val mixHash = ((seed ushr (role.ordinal * 7 + secIdx * 3)) and 0xFFFFL).toFloat() / 65535f
        val preferredAz = (mixHash * 2f - 1f) * 104f
        score += cos((az - preferredAz) * (Math.PI / 180.0)).toFloat() * 34f

        // 5. Avoid extreme rear unless genuinely warranted (Fix 4)
        if (abs(az) > PerceptualConfig.REAR_AZIMUTH_THRESHOLD_DEG) {
            score -= 18f
        }
        return score
    }

    private fun selectMoversForSection(
        sec: AnalyzedSection,
        roles: List<StemRole>,
        prevTargets: Map<StemRole, Pair<Float, Float>>,
        lastMoveEndMs: Map<StemRole, Long>,
        restraint: Boolean
    ): Set<StemRole> {
        if (restraint || sec.role == StageSectionRole.INTRO || sec.role == StageSectionRole.OUTRO) {
            return emptySet()
        }
        // Ranked candidates (vocals & bass are lowest priority / last to move)
        val priority = mapOf(
            StemRole.OTHER to 4,
            StemRole.GUITAR to 3,
            StemRole.PIANO to 3,
            StemRole.DRUMS to 2,
            StemRole.VOCALS to 0,
            StemRole.BASS to 0
        )
        return roles.filter { r ->
            val dwellOk = (sec.startMs - (lastMoveEndMs[r] ?: -10_000L)) >= PerceptualConfig.MIN_DWELL_MS
            (priority[r] ?: 1) > 0 && dwellOk && (prevTargets.isEmpty() || r in prevTargets)
        }.sortedByDescending { priority[it] ?: 0 }
            .take(PerceptualConfig.MAX_SIMULTANEOUS_MOVERS)
            .toSet()
    }

    private fun addWithinSectionMotion(
        role: StemRole,
        sec: AnalyzedSection,
        stats: StemSectionStats?,
        bpm: Float,
        baseAz: Float,
        baseEl: Float,
        dist: Float,
        gainDb: Float,
        rev: Float,
        azimuthOnly: Boolean,
        otherTargets: Map<StemRole, Pair<Float, Float>>,
        out: MutableList<StageKeyframe>,
        lastMoveEndMs: MutableMap<StemRole, Long>
    ) {
        val midMs = sec.startMs + (sec.endMs - sec.startMs) / 2
        if (midMs - sec.startMs < PerceptualConfig.MIN_DWELL_MS) return

        if (role == StemRole.DRUMS && (sec.role == StageSectionRole.CHORUS || sec.role == StageSectionRole.DROP)) {
            // Tempo-capped rhythmic GATED_ALTERNATE >= 100 ms crossfade + absolute >= 500 ms interval cap
            val tempoStepMs = if (bpm <= 120f) (60_000f / bpm).toLong() else (120_000f / bpm).toLong()
            val stepMs = max(PerceptualConfig.MIN_GATED_ALT_INTERVAL_MS, tempoStepMs)
            if ((sec.endMs - midMs) < 3_000L) return
            val altAz = StageScore.wrapAngleDeg(-baseAz)
            // Only emit alternation if flipped side maintains >= 40 deg pairwise clearance
            val safe = otherTargets.all { (r, pos) ->
                r == role || StageScore.angularDistanceDeg(altAz, baseEl, pos.first, pos.second) >= PerceptualConfig.MIN_PAIRWISE_SEPARATION_DEG + 1.5f
            }
            if (safe) {
                val xfade = 140
                out += StageKeyframe(midMs, baseAz, baseEl, dist, gainDb, rev, TransitionSpec(TransitionType.HOLD, 0), active = true)
                out += StageKeyframe(midMs + xfade, altAz, baseEl, dist, gainDb, rev, TransitionSpec(TransitionType.GATED_ALTERNATE, xfade), active = true)
                val backT = midMs + max(stepMs, PerceptualConfig.MIN_DWELL_MS)
                if (backT + xfade < sec.endMs) {
                    out += StageKeyframe(backT + xfade, baseAz, baseEl, dist, gainDb, rev, TransitionSpec(TransitionType.GATED_ALTERNATE, xfade), active = true)
                    lastMoveEndMs[role] = backT + xfade
                } else {
                    lastMoveEndMs[role] = midMs + xfade
                }
            }
            return
        }

        // Gentle atmospheric DRIFT (3-5 deg/s) for sustained ambient instrument
        if ((stats?.sustainedness ?: 0f) > 0.55f && role != StemRole.VOCALS && role != StemRole.BASS) {
            val shift = if (baseAz >= 0f) -14f else 14f
            val candAz = (baseAz + shift).coerceIn(-106f, 106f)
            val safe = otherTargets.all { (r, pos) ->
                r == role || StageScore.angularDistanceDeg(candAz, baseEl, pos.first, pos.second) >= PerceptualConfig.MIN_PAIRWISE_SEPARATION_DEG + 2f
            }
            if (safe) {
                val driftMs = 3_000
                out += StageKeyframe(midMs, baseAz, baseEl, dist, gainDb, rev, TransitionSpec(TransitionType.HOLD, 0), active = true)
                out += StageKeyframe(midMs + driftMs, candAz, baseEl, dist, gainDb, rev, TransitionSpec(TransitionType.DRIFT, driftMs), active = true)
                lastMoveEndMs[role] = midMs + driftMs
            }
        }
    }

    /** Guarantees strictly <= MAX_SIMULTANEOUS_MOVERS (2) across every timestamp window. */
    private fun enforceGlobalConcurrencyBudget(timelines: Map<StemRole, MutableList<StageKeyframe>>) {
        val allT = timelines.values.flatten().map { it.tMs }.distinct().sorted()
        val roleOrder = listOf(StemRole.VOCALS, StemRole.BASS, StemRole.DRUMS, StemRole.PIANO, StemRole.GUITAR, StemRole.OTHER)
        for (t in allT) {
            val movingAtT = mutableListOf<Pair<StemRole, Int>>()
            for ((role, list) in timelines) {
                for (i in 1 until list.size) {
                    val prev = list[i - 1]
                    val next = list[i]
                    if (next.transition.type != TransitionType.HOLD && t >= prev.tMs && t < prev.tMs + next.transition.durationMs) {
                        movingAtT += role to i
                    }
                }
            }
            if (movingAtT.size > PerceptualConfig.MAX_SIMULTANEOUS_MOVERS) {
                // Convert lowest-priority movers cleanly to HOLD
                val toFreeze = movingAtT.sortedBy { (r, _) -> roleOrder.indexOf(r).let { if (it < 0) 99 else it } }
                    .drop(PerceptualConfig.MAX_SIMULTANEOUS_MOVERS)
                for ((role, idx) in toFreeze) {
                    val list = timelines[role]!!
                    val prev = list[idx - 1]
                    list[idx] = list[idx].copy(
                        azimuthDeg = prev.azimuthDeg,
                        elevationDeg = prev.elevationDeg,
                        transition = TransitionSpec(TransitionType.HOLD, 0)
                    )
                }
            }
        }
    }

    private fun computeConfidence(analysis: TrackAnalysis, severeResidual: Boolean): Float {
        var c = 0.90f
        if (analysis.beatConfidence < 0.45f) c -= 0.16f
        if (analysis.sectionConfidence < 0.50f) c -= 0.12f
        if (analysis.activeStemCount <= 2) c -= 0.18f
        if (analysis.mixWidth < 0.10f && analysis.vocalPresence > 0.85f) c -= 0.25f
        if (severeResidual) {
            c = min(c - 0.22f, 0.56f)
        } else if (analysis.rawResidualRmsRatio > 0.04f) {
            c -= analysis.rawResidualRmsRatio * 1.1f
        }
        return c.coerceIn(0.30f, 0.96f)
    }

    private fun computeDistance(role: StemRole, secRole: StageSectionRole, restraint: Boolean, highResidual: Boolean): Float {
        val base = when (role) {
            StemRole.VOCALS -> 0.12f
            StemRole.BASS -> 0.14f
            StemRole.DRUMS -> 0.24f
            StemRole.PIANO -> 0.34f
            StemRole.GUITAR -> 0.38f
            StemRole.OTHER -> if (highResidual) 0.22f else 0.48f
        }
        val secAdj = when (secRole) {
            StageSectionRole.PRE_CHORUS -> -0.05f
            StageSectionRole.CHORUS, StageSectionRole.DROP -> if (role == StemRole.VOCALS || role == StemRole.BASS) -0.02f else 0.04f
            StageSectionRole.VERSE, StageSectionRole.OUTRO -> if (restraint) 0f else 0.06f
            else -> 0f
        }
        return (base + secAdj).coerceIn(0.08f, 0.85f)
    }

    private fun computeGainTrimDb(role: StemRole, secRole: StageSectionRole, restraint: Boolean, active: Boolean): Float {
        if (!active || restraint) return 0f
        return when (secRole) {
            StageSectionRole.CHORUS -> when (role) {
                StemRole.DRUMS -> 2.1f
                StemRole.BASS -> 2.0f
                else -> 0.0f
            }
            StageSectionRole.DROP -> when (role) {
                StemRole.DRUMS -> 2.6f
                StemRole.BASS -> 2.5f
                else -> -0.3f
            }
            StageSectionRole.VERSE, StageSectionRole.BRIDGE -> -0.3f
            else -> 0f
        }
    }

    private fun computeReverbSend(
        role: StemRole,
        secRole: StageSectionRole,
        stats: StemSectionStats?,
        highResidual: Boolean,
        restraint: Boolean
    ): Float {
        if (highResidual && role == StemRole.OTHER) return 0.06f
        if (restraint) return 0.07f
        val base = when (role) {
            StemRole.BASS -> 0.04f
            StemRole.VOCALS -> 0.14f
            StemRole.DRUMS -> if (secRole == StageSectionRole.DROP) 0.10f else 0.15f
            else -> 0.20f + 0.10f * (stats?.sustainedness ?: 0.5f)
        }
        val secMult = when (secRole) {
            StageSectionRole.VERSE, StageSectionRole.BRIDGE -> 1.15f
            StageSectionRole.DROP -> 0.80f
            else -> 1.0f
        }
        return (base * secMult).coerceIn(0.02f, 0.42f)
    }

    private fun computeSeed(trackId: String, modelVersion: String, analysis: TrackAnalysis): Long {
        var h = 0xCBF29CE484222325uL.toLong()
        val key = "$trackId|$modelVersion"
        for (ch in key) {
            h = h xor ch.code.toLong()
            h *= 0x100000001B3L
        }
        val featureSig = (analysis.bpm * 10f).toInt().toLong() shl 24 xor
            ((analysis.mixWidth * 1000f).toInt().toLong() shl 12) xor
            ((analysis.globalCentroidsHz[StemRole.DRUMS] ?: 0f).toInt().toLong())
        return h xor featureSig
    }
}

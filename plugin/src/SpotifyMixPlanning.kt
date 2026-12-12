package automix

import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log2
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

internal enum class MixAlgorithm(val label: String) {
    Original("J算法"),
    Spotify("G算法")
}

internal object SpotifyMixPlanning {
    private enum class Grid(val label: String) {
        Downbeat("强拍"), Beat("普通拍点")
    }

    private data class BeatRatio(val strideA: Int, val strideB: Int) {
        val straight get() = strideA == strideB
    }

    private data class Span(val start: Int, val end: Int, val time: Double)

    private class Deck(val profile: DspProfile, val features: DspMixFeatures) {
        val levels = MixLoudness(profile, features)
    }

    private data class Candidate(
        val a: Span, val cueB: Double, val drift: Double, val driftInBeats: Double,
        val bars: Int, val costs: DoubleArray, val bass: Double, val vocalOverlap: Double, val pivot: Double,
        val renderCost: Double, val voiceAFirstHalf: Double, val voiceBFirstHalf: Double,
        val incomingDropPeak: Double, val bassChange: Double
    )

    private data class Match(val candidate: Candidate, val compared: Int, val grid: Grid, val ratio: BeatRatio)

    private val costWeights = doubleArrayOf(0.17, 0.17, 0.10, 0.14, 0.07, 0.16, 0.11, 0.08)

    fun transition(a: DspProfile, b: DspProfile, x: DspMixFeatures?, y: DspMixFeatures?): DspRecommendation {
        if (x == null || y == null) {
            return SpotifySpectralHandoff.plan(a, b, x, y, "逐拍特征不完整")
        }
        if (minOf(a.bpmConfidence, b.bpmConfidence) < 0.35 || a.beats.size < 5 || b.beats.size < 5) {
            return SpotifySpectralHandoff.plan(a, b, x, y, "拍网可靠度不足")
        }

        val bpmA = a.outroBpm ?: a.bpm
        val bpmB = b.introBpm ?: b.bpm
        val ratio = bpmB / bpmA
        val beatRatio = when {
            ratio in 1.75..2.25 -> BeatRatio(1, 2)
            ratio in 0.44..0.57 -> BeatRatio(2, 1)
            else -> BeatRatio(1, 1)
        }
        val out = Deck(a, x)
        val into = Deck(b, y)
        // Prefer musical phrases, then shorter overlaps and regular beats. Native playback keeps each deck's tempo.
        val match = search(out, into, Grid.Downbeat, beatRatio, intArrayOf(4, 2, 8))
            ?: search(out, into, Grid.Downbeat, beatRatio, intArrayOf(1))
            ?: search(out, into, Grid.Beat, beatRatio, intArrayOf(4, 2))
            ?: search(out, into, Grid.Beat, beatRatio, intArrayOf(1))
            ?: return SpotifySpectralHandoff.plan(a, b, x, y, "原速拍点漂移过大或可用拍点窗口不足")

        val chosen = match.candidate
        val mask = chosen.vocalOverlap
        val chroma = chosen.costs[1]
        val bassSwap = chosen.bass > 0.09
        val slowGentle = (chosen.bars >= 8 || maxOf(bpmA, bpmB) < 95.0) && chosen.bassChange < 0.14
        val punchyDrop = chosen.bars <= 4 && chosen.incomingDropPeak >= 0.55 && chosen.bass > 0.14 && mask < 0.12
        val vocalEscort = chosen.voiceAFirstHalf - chosen.voiceBFirstHalf >= 0.18 &&
            chosen.voiceAFirstHalf >= 0.32 && mask in 0.06..0.28
        val gentleAmbient = slowGentle && chosen.incomingDropPeak < 0.25 && chosen.bass < 0.14
        val (volume, eq, filter) = when {
            punchyDrop -> Triple("dip-cut", "bass-gap", "none")
            vocalEscort -> Triple("duck-bed", "bass-blend", if (mask > 0.12) "low-out" else "none")
            gentleAmbient -> Triple("slow-melt", if (bassSwap) "bass-blend" else "none", "low-out-full")
            else -> {
                val vol = if (mask > 0.12 || chroma > 0.52) "mix-handoff" else "mix-power"
                val eqMode = when {
                    !bassSwap -> "none"
                    slowGentle -> "bass-blend"
                    else -> "bass-swap"
                }
                val filt = if (mask > 0.22) "low-out" else "none"
                Triple(vol, eqMode, filt)
            }
        }
        val plan = Plan(
            cueA = milliseconds(chosen.a.time), cueB = milliseconds(chosen.cueB), bpmA = bpmA, bpmB = bpmB,
            bars = chosen.bars, volume = volume, bass = eq != "none", swap = chosen.pivot,
            filter = filter, eq = eq, snap = true
        )
        val rhythm = if (match.ratio.straight) match.grid.label else "倍半速${match.grid.label}"
        return DspRecommendation(plan, listOf(
            "G算法 · 比较 ${match.compared} 组${rhythm}窗口，按音色、色度、响度、人声倾向、段落、能量突变和漂移选点",
            String.format(Locale.ROOT, "A %.3fs → B %.3fs，%d 小节，原速偏差最大 %.0f ms（%.2f 拍）",
                plan.cueA, plan.cueB, plan.bars, chosen.drift * 1000, chosen.driftInBeats),
            String.format(Locale.ROOT, "人声重叠代理 %.0f%% / 低频重叠 %.0f%% · %s + %s + %s",
                mask * 100, chosen.bass * 100, Plan.volumes.getValue(volume), plan.eq, filter)
        ))
    }

    private fun search(
        out: Deck, into: Deck, grid: Grid, ratio: BeatRatio, lengths: IntArray
    ): Match? {
        var compared = 0
        var best: Candidate? = null
        var bestCost = Double.POSITIVE_INFINITY
        val bpmA = out.profile.outroBpm ?: out.profile.bpm
        val bpmB = into.profile.introBpm ?: into.profile.bpm
        val step = 60.0 * ratio.strideA / bpmA
        val incomingStep = 60.0 * ratio.strideB / bpmB
        if (abs(step - incomingStep) > step * 0.22) return null
        for (bars in lengths) {
            val count = 4 * bars / ratio.strideA
            val outgoing = spans(out, count * ratio.strideA, grid, outgoing = true)
            val incoming = spans(into, count * ratio.strideB, grid, outgoing = false)
            for (from in outgoing) {
                checkDspInterrupted()
                for (to in incoming) {
                    val candidate = evaluate(out, into, from, to, bars, ratio) ?: continue
                    compared++
                    // Each component has an absolute scale in evaluate. A lone candidate faces
                    // the same scale as a candidate from a length with many feasible windows.
                    val absolute = costWeights.indices.sumOf { costWeights[it] * candidate.costs[it] }
                    val lengthCost = when (bars) {
                        2 -> 0.07
                        8 -> 0.05 + candidate.vocalOverlap * 0.15
                        else -> 0.0
                    }
                    val score = absolute + lengthCost + candidate.renderCost
                    if (score < bestCost) {
                        best = candidate
                        bestCost = score
                    }
                }
            }
        }
        return best?.let { Match(it, compared, grid, ratio) }
    }

    private fun spans(
        deck: Deck, beats: Int, grid: Grid, outgoing: Boolean
    ): List<Span> {
        val times = deck.features.times
        // Apply the paper's head and tail regions to the audible span, including quiet program.
        val first = if (deck.levels.detailed) deck.levels.audibleStart else deck.features.audibleStart
        val last = if (deck.levels.detailed) deck.levels.audibleEnd else deck.features.audibleEnd
        val audibleLength = last - first
        val searchSeconds = if (grid == Grid.Downbeat) 45.0 else 18.0
        val earliestEnd = last - (audibleLength * 0.25).coerceAtMost(searchSeconds)
        val latestStart = first + (audibleLength * 0.20).coerceAtMost(searchSeconds)
        val realBeats = deck.profile.beats
        val points = if (grid == Grid.Downbeat) deck.profile.downbeats else realBeats
        return points.asIterable().mapNotNull { time ->
            val start = times.binarySearch(time)
            val end = start + beats
            if (start < 0 || end !in times.indices) return@mapNotNull null
            // Reject windows crossing synthetic 0.5 s gap anchors inserted by DspMixAnalysis.featureGrid.
            val beatStart = realBeats.binarySearch(time)
            val beatEnd = beatStart + beats
            if (beatStart < 0 || beatEnd !in realBeats.indices || abs(realBeats[beatEnd] - times[end]) > 1e-4) {
                return@mapNotNull null
            }
            val audible = if (outgoing) times[end] in earliestEnd..(last + 0.15)
                else time in (first - 0.25)..latestStart
            if (audible && time >= first - 0.25) Span(start, end, time) else null
        }
    }

    private fun evaluate(
        out: Deck, into: Deck, from: Span, to: Span, bars: Int, ratio: BeatRatio
    ): Candidate? {
        val a = out.profile
        val b = into.profile
        val x = out.features
        val y = into.features
        val bpmA = a.outroBpm ?: a.bpm
        val bpmB = b.introBpm ?: b.bpm
        val count = (from.end - from.start) / ratio.strideA
        val duration = bars * 240.0 / bpmA
        val deviations = DoubleArray(count + 1) { offset ->
            (y.times[to.start + offset * ratio.strideB] - to.time) -
                (x.times[from.start + offset * ratio.strideA] - from.time)
        }
        val low = deviations.min()
        val high = deviations.max()
        // Use the shorter beat for drift, including the intervening beats of a 2:1 pairing.
        val beat = 60.0 / maxOf(bpmA, bpmB)
        val driftLimit = 0.35 * beat
        val latestA = if (out.levels.detailed) out.levels.audibleEnd else x.audibleEnd
        val minShift = maxOf(-to.time, high - driftLimit)
        val maxShift = minOf(b.duration - duration - to.time, low + driftLimit)
        if (minShift > maxShift || from.time + duration > minOf(a.duration, latestA + 0.2)) return null
        var shift = (high + low) / 2
        if (out.levels.detailed && into.levels.detailed) {
            var weighted = 0.0
            var evidence = 0.0
            for (i in 1 until count) {
                val aLevel = out.levels.level(x.times[from.start + i * ratio.strideA])
                val bLevel = into.levels.level(y.times[to.start + i * ratio.strideB])
                val weight = sin(PI * i / count) * MixLoudness.power((aLevel + bLevel) / 2)
                weighted += weight * deviations[i]
                evidence += weight
            }
            if (evidence > 1e-7) shift = weighted / evidence
        }
        shift = shift.coerceIn(minShift, maxShift)
        val cueB = to.time + shift
        val drift = maxOf(abs(low - shift), abs(high - shift))

        fun value(features: DspMixFeatures, start: Int, stride: Int, feature: Int): Double {
            val first = features.value(start, feature)
            return if (stride == 1) first else (first + features.value(start + 1, feature)) * 0.5
        }

        var timbre = 0.0
        var chroma = 0.0
        var quiet = 0.0
        var vocals = 0.0
        var vocalOverlap = 0.0
        var bass = 0.0
        var power = 0.0
        var voiceAFirstHalf = 0.0
        var voiceBFirstHalf = 0.0
        var firstHalfCount = 0
        var bassChange = 0.0
        var prevBass = -1.0
        for (k in 0 until count) {
            val i = from.start + k * ratio.strideA
            val j = to.start + k * ratio.strideB
            val weight = sin(PI * (k + 0.5) / count)
            for (f in 0 until DspMixFeatures.BANDS) {
                val tone = value(x, i, ratio.strideA, f) - value(y, j, ratio.strideB, f)
                val pitchBand = f + DspMixFeatures.CHROMA
                val pitch = value(x, i, ratio.strideA, pitchBand) - value(y, j, ratio.strideB, pitchBand)
                timbre += weight * tone * tone
                chroma += weight * pitch * pitch
            }
            quiet += 1.0 - (value(x, i, ratio.strideA, DspMixFeatures.LEVEL) +
                value(y, j, ratio.strideB, DspMixFeatures.LEVEL)) * 0.5
            val voiceA = value(x, i, ratio.strideA, DspMixFeatures.VOICE)
            val voiceB = value(y, j, ratio.strideB, DspMixFeatures.VOICE)
            vocals += (voiceA + voiceB) * 0.5
            vocalOverlap += weight * voiceA * voiceB
            if (k < (count + 1) / 2) {
                voiceAFirstHalf += voiceA
                voiceBFirstHalf += voiceB
                firstHalfCount++
            }
            val bassA = value(x, i, ratio.strideA, DspMixFeatures.BASS)
            val bassB = value(y, j, ratio.strideB, DspMixFeatures.BASS)
            bass += weight * bassA * bassB
            val combinedBass = (bassA + bassB) * 0.5
            if (prevBass >= 0.0) bassChange += abs(combinedBass - prevBass)
            prevBass = combinedBass
            power += weight
        }
        if (quiet / count > 0.85) return null

        var pivot = 0.5
        var pivotCost = Double.POSITIVE_INFINITY
        val bar = 4 / ratio.strideA
        val handoffs = (bar until count step bar).filter { it in count / 4..3 * count / 4 }.ifEmpty { listOf(count / 2) }
        for (offset in handoffs) {
            val i = from.start + offset * ratio.strideA
            val j = to.start + offset * ratio.strideB
            val voice = x.value(i, DspMixFeatures.VOICE) + y.value(j, DspMixFeatures.VOICE)
            val novelty = 0.55 * (x.boundaries[i] + y.boundaries[j]) +
                0.45 * (x.phraseBoundaries[i] + y.phraseBoundaries[j])
            val phase = (x.times[i] - from.time) / duration
            val levelGap = if (out.levels.detailed && into.levels.detailed)
                abs(out.levels.level(x.times[i]) - into.levels.level(y.times[j])).coerceAtMost(18.0) / 18 else 0.0
            val cost = voice - novelty * 0.7 + abs(phase - 0.5) + 0.25 * levelGap
            if (cost < pivotCost) {
                pivot = phase.coerceIn(0.25, 0.75)
                pivotCost = cost
            }
        }
        val pivotStep = (pivot * count).roundToInt().coerceIn(0, count - 1)
        var incomingDropPeak = 0.0
        for (offset in (pivotStep - 2).coerceAtLeast(0)..(pivotStep + 2).coerceAtMost(count)) {
            val j = (to.start + offset * ratio.strideB).coerceIn(y.drops.indices)
            incomingDropPeak = maxOf(incomingDropPeak, y.drops[j].toDouble())
        }
        val avgVoiceAFirst = if (firstHalfCount > 0) voiceAFirstHalf / firstHalfCount else 0.0
        val avgVoiceBFirst = if (firstHalfCount > 0) voiceBFirstHalf / firstHalfCount else 0.0
        val avgBassChange = if (count > 1) bassChange / (count - 1) else 0.0
        val tail = ((x.audibleEnd - x.times[from.end]) / 60).coerceIn(0.0, 1.0)
        val head = ((to.time - y.audibleStart) / 60).coerceIn(0.0, 1.0)
        val startPhrase = 0.35 * x.phraseBoundaries[from.start] + 0.65 * y.phraseBoundaries[to.start]
        val endPhrase = 0.45 * x.phraseBoundaries[from.end] + 0.55 * y.phraseBoundaries[to.end]
        val phraseAlignment = (0.45 * startPhrase + 0.55 * endPhrase).coerceIn(0.0, 1.0)
        val dropAlignment = (0.35 * x.drops[from.end] + 0.65 * y.drops[to.end]).coerceIn(0.0, 1.0)
        val costs = doubleArrayOf(
            sqrt(timbre / (2 * power)), sqrt(chroma / (2 * power)), quiet / count,
            0.65 * vocals / count + 0.35 * vocalOverlap / power,
            1.0 - dropAlignment,
            1.0 - phraseAlignment,
            drift / driftLimit, (tail + head) / 2
        )
        // The paper's matrix remains the primary objective. Check loudness under the intended fade
        // as well, since this implementation plays at native speed and does not stretch the decks.
        val renderCost = if (out.levels.detailed && into.levels.detailed) {
            val edgeA = out.levels.contextPower(from.time - 0.25)
            val edgeB = into.levels.contextPower(cueB + duration + 0.25)
            val focused = vocalOverlap / power > 0.12 || sqrt(chroma / (2 * power)) > 0.52
            val irregularity = (0..7).sumOf { i ->
                val u = (i + 0.5) / 8
                val weight = incomingMixPower(u, pivot, focused)
                val currentA = MixLoudness.power(out.levels.level(from.time + duration * u))
                val currentB = MixLoudness.power(into.levels.level(cueB + duration * u))
                val mixed = (1 - weight) * currentA + weight * currentB
                val target = (1 - u) * edgeA + u * edgeB
                (abs(MixLoudness.decibels(mixed) - MixLoudness.decibels(target)) - 2).coerceIn(0.0, 14.0)
            } / 8
            val outgoingLoss = out.levels.programBetween(from.time + duration, a.duration)
            val incomingLoss = into.levels.programBetween(0.0, cueB)
            0.043 * irregularity + 0.023 * (outgoingLoss / 7).coerceAtMost(2.0) +
                0.025 * (incomingLoss / 7).coerceAtMost(2.0)
        } else 0.0
        return Candidate(
            from, cueB, drift, drift / beat, bars, costs, bass / power, vocalOverlap / power, pivot, renderCost,
            avgVoiceAFirst, avgVoiceBFirst, incomingDropPeak, avgBassChange
        )
    }

    data class EdgeProfile(
        val bpm: Double,
        val key: String?,
        val timbre: DoubleArray?,
        val energy: Double,
        val voice: Double = 0.0
    )

    data class Track(val index: Int, val reliable: Boolean, val intro: EdgeProfile, val outro: EdgeProfile) :
        PlaylistTrackSummary

    fun sequenceTrack(index: Int, profile: DspProfile, features: DspMixFeatures?): Track {
        val levels = MixLoudness(profile, features)
        val start = if (levels.detailed) levels.audibleStart else features?.audibleStart ?: 0.0
        val end = if (levels.detailed) levels.audibleEnd else features?.audibleEnd ?: profile.duration
        val span = ((end - start) * 0.25).coerceIn(3.0, 24.0)
        fun edge(from: Double, to: Double, bpm: Double?, key: DspTonality.Key?): EdgeProfile {
            val energy = (0..8).sumOf { MixLoudness.power(levels.level(from + (to - from) * it / 8)) } / 9
            val voice = features?.featureMean(DspMixFeatures.VOICE, from, to) ?: 0.0
            return EdgeProfile(bpm ?: profile.bpm, key?.camelot ?: profile.camelot,
                features?.timbreMean(from, to), MixLoudness.decibels(energy), voice)
        }
        val intro = edge(start, minOf(start + span, end), profile.introBpm, profile.introKey)
        val outro = edge(maxOf(start, end - span), end, profile.outroBpm, profile.outroKey)
        return Track(index, profile.bpmConfidence >= 0.35, intro, outro)
    }

    fun sequence(input: List<Track?>, anchorFirst: Boolean = false): PlaylistSequenceResult {
        val tracks = input.filterNotNull()
        val path = ArrayDeque<Track>()
        val waiting = tracks.toMutableSet()
        val anchor = input.firstOrNull()?.takeIf { anchorFirst }
        if (tracks.isNotEmpty()) {
            val seed = anchor ?: tracks.firstOrNull(Track::reliable) ?: tracks.first()
            path.add(seed)
            waiting.remove(seed)
        }
        // Extend either end with its directed outgoing-to-incoming cost.
        // Retain each unused vertex's cost for the unchanged end.
        val headCosts = DoubleArray(input.size)
        val tailCosts = DoubleArray(input.size)
        var updateHead = true
        var updateTail = true
        while (waiting.isNotEmpty()) {
            checkDspInterrupted()
            var next: Track? = null
            var prepend = false
            var best = Double.POSITIVE_INFINITY
            val head = path.first()
            val tail = path.last()
            for (track in waiting) {
                val i = track.index
                if (anchor == null && updateHead) headCosts[i] = edgeCost(track, head)
                if (updateTail) tailCosts[i] = edgeCost(tail, track)
                val atHead = anchor == null && headCosts[i] < tailCosts[i]
                val cost = if (atHead) headCosts[i] else tailCosts[i]
                if (cost < best) {
                    next = track
                    prepend = atHead
                    best = cost
                }
            }
            val selected = checkNotNull(next)
            waiting.remove(selected)
            if (prepend) path.addFirst(selected) else path.addLast(selected)
            updateHead = prepend
            updateTail = !prepend
        }

        val ordered = path.toList()
        val longest = ArrayList<Track>()
        var start = 0
        var weak = 0
        for (i in ordered.indices) {
            val end = i == ordered.lastIndex || !strong(ordered[i], ordered[i + 1])
            if (!end) continue
            if (i < ordered.lastIndex) weak++
            if (i - start + 1 > longest.size) {
                longest.clear()
                longest.addAll(ordered.subList(start, i + 1))
            }
            start = i + 1
        }
        val missing = input.indices.filter { input[it] == null }
        if (ordered.isNotEmpty() || missing.isNotEmpty()) {
            weak += if (ordered.isEmpty()) missing.size - 1 else missing.size
        }
        return PlaylistSequenceResult(
            longest.takeIf { it.size >= 2 }.orEmpty().map(Track::index),
            ordered.map(Track::index) + missing, ordered.size, weak
        )
    }

    private fun strong(a: Track, b: Track): Boolean =
        a.reliable && b.reliable && Plan.canAlignBeatMatch(a.outro.bpm, b.intro.bpm, 2) &&
            keyDistance(a.outro.key, b.intro.key) <= 0.6

    private fun edgeCost(a: Track, b: Track): Double {
        val from = a.outro
        val to = b.intro
        val octaves = abs(log2(from.bpm / to.bpm))
        val tempo = if (a.reliable && b.reliable) {
            minOf(octaves, abs(octaves - octaves.roundToInt()) + 0.16) * 2.4
        } else 0.75
        val key = keyDistance(from.key, to.key)
        val x = from.timbre
        val y = to.timbre
        val timbre = if (x != null && y != null) {
            x.indices.sumOf { (x[it] - y[it]) * (x[it] - y[it]) } * 0.5
        } else 0.12
        val energy = (abs(from.energy - to.energy) / 18.0).coerceAtMost(1.0)
        val vocalClash = from.voice * to.voice
        return sqrt(
            0.50 * tempo * tempo + 0.30 * key * key + 0.10 * timbre +
                0.10 * energy * energy + 0.08 * vocalClash * vocalClash
        )
    }

    private fun keyDistance(a: String?, b: String?): Double {
        val n = a?.dropLast(1)?.toIntOrNull() ?: return 0.45
        val m = b?.dropLast(1)?.toIntOrNull() ?: return 0.45
        val steps = abs(n - m).coerceAtMost(12)
        val circle = sin(PI * minOf(steps, 12 - steps) / 12)
        val mode = if (a.last() == b.last()) 0.0 else sin(PI / 12)
        return sqrt(circle * circle + mode * mode)
    }

    private fun milliseconds(value: Double) = kotlin.math.round(value * 1000.0) / 1000.0
}

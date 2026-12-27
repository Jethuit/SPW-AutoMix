package automix

import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.roundToLong

internal val Plan.fusionSpeedLabel: String get() = if (beatTempo == null) "原速"
    else String.format(Locale.ROOT, "保调变速%.1f → %.1fBPM", bpmA, bpmB)

internal data class FusionCandidate(val label: String, val plan: Plan, val advice: PairAdvice? = null) {
    val buttonLabel: String get() {
        val title = planSummary(plan, label)
        if (label != StructurePlanning.Style.Section.label) return title
        return "$title\u2002A ${fmtEdgeTime(plan.cueA)} → B ${fmtEdgeTime(plan.cueB)}"
    }
}

internal fun Plan.fits(lengthA: Long, lengthB: Long): Boolean {
    if (bars < 2 || cueB < 0.0) return false
    val window = window(lengthA, lengthB) ?: return false
    if (window.durationMs == window.nominalMs) return true
    return reachesNaturalTail(window, lengthA, lengthB)
}

// SectionSearch can align the handoff near the end of A. The remaining fade is
// shortened by A ending naturally, but B must continue and the handoff must fit.
internal fun Plan.reachesNaturalTail(window: TransitionWindow, lengthA: Long, lengthB: Long): Boolean {
    if (window.tempo != null || window.leadMs != 0L) return false
    val handoffPlusBeatMs = (duration * pivot * 1000 + 60_000 / bpmA).roundToLong()
    return window.startMs + window.durationMs == lengthA &&
        window.entryMs + window.durationMs < lengthB &&
        window.durationMs >= handoffPlusBeatMs
}

internal data class GeneratedTransitions(
    val candidates: List<FusionCandidate>, val cacheHits: Int, val rendered: Int,
    val clips: Int, val incomplete: Boolean
) {
    val sourceLabel: String
        get() = when {
            clips == 0 -> "已复用之前生成的 Gemini 过渡方案"
            cacheHits == clips -> "已复用 Gemini 分析结果，在本机重新计算过渡"
            cacheHits > 0 -> "Gemini 在线分析了缺失的片段组合，其余使用缓存"
            else -> "Gemini 在线分析"
        }
}

/** Compare transitions on the playback clock. A long overlay can accompany the best section handoff. */
internal object StructurePlanning {
    internal enum class Style(val label: String) {
        Natural("自然衔接"), Rhythm("节奏衔接"), Melody("旋律衔接"), Vocal("人声接力"), Short("干净切换"),
        Section("跨段衔接")
    }

    internal data class Timing(
        val style: Style, val plan: Plan, val window: TransitionWindow, val cost: Double,
        val advice: PairAdvice? = null
    )
    internal data class BeatSpan(val cue: Double, val offsets: List<Int>) {
        val bpm = (offsets.size - 1) * 60000.0 / offsets.last()
    }

    internal class Deck(
        val track: DspProfile, val features: DspMixFeatures?, val cells: List<MusicCell>
    ) {
        val levels = MixLoudness(track, features)
        val start = cells.first().start
        val end = cells.last().end
        private val sections = features?.sectionBoundaries(track)

        private fun phraseStrength(index: Int): Float =
            if (sections?.get(index) == true) 1f else features?.phraseBoundaries?.get(index) ?: 0f

        fun at(time: Double) = cells.firstOrNull { time < it.end } ?: cells.last()

        fun beatLength(outgoing: Boolean) = reliablePeriod(outgoing) ?: FALLBACK_SPACING

        private fun reliablePeriod(outgoing: Boolean): Double? {
            val bpm = (if (outgoing) track.outroBpm else track.introBpm) ?: track.bpm
            if (!track.bpmConfidence.isFinite() || track.bpmConfidence < .35 || bpm !in 30.0..300.0) {
                return null
            }
            val period = 60.0 / bpm
            val hit = track.beats.binarySearch(start)
            val first = if (hit >= 0) hit else -hit - 1
            var intervals = 0
            var matched = 0
            var run = 0
            var longest = 0
            for (i in first + 1 until track.beats.size) {
                if (track.beats[i] > end) break
                val gap = track.beats[i] - track.beats[i - 1]
                intervals++
                // Use the edge-tempo detector's tolerance, but don't infer a grid
                // across a long gap from a short burst of otherwise regular beats.
                if (abs(gap - period) <= period * .18) {
                    matched++
                    run++
                    longest = maxOf(longest, run)
                } else {
                    run = 0
                }
            }
            val expected = (end - start) / period - 1
            val reliable = longest >= 4 && matched >= maxOf(expected, intervals.toDouble()) * 2 / 3
            return if (reliable) period else null
        }

        private fun preservesVocals(cue: Double, finish: Double, outgoing: Boolean): Boolean {
            val from = if (outgoing) finish else start
            val to = if (outgoing) end else cue
            return cells.none { it.voice >= .60 && minOf(to, it.end) - maxOf(from, it.start) > .35 }
        }

        // Build each deck independently. A faster B can fit even if a window
        // as long as A's would overrun the analyzed head of the track.
        fun beatSpans(bars: Int, outgoing: Boolean): List<BeatSpan> {
            if (track.bpmConfidence < .45) return emptyList()
            val period = reliablePeriod(outgoing) ?: return emptyList()
            val count = 4 * bars
            val spans = mutableListOf<BeatSpan>()
            val starts = if (track.downbeats.any { it in start..end }) track.downbeats else track.beats
            for (cue in starts) {
                if (cue !in start..end) continue
                val first = track.beats.binarySearch(cue)
                if (first < 0 || first + count >= track.beats.size) continue
                val finish = track.beats[first + count]
                val skipped = if (outgoing) end - finish else cue - start
                if (finish !in cue..end || skipped > 8.0) continue
                if (!preservesVocals(cue, finish, outgoing)) continue
                val continuous = (first until first + count).all { i ->
                    abs(track.beats[i + 1] - track.beats[i] - period) <= .18 * period
                }
                if (!continuous) continue
                val offsets = (0..count).map { ((track.beats[first + it] - cue) * 1000).roundToInt() }
                spans.add(BeatSpan(cue, offsets))
            }
            return if (outgoing) spans.takeLast(20) else spans.take(20)
        }

        // A peak can occupy several beats. Keep one representative per cluster,
        // with a minimum separation of one bar. A downbeat alone is not a phrase.
        fun phraseStarts(beat: Double): DoubleArray {
            val markers = mutableListOf<Pair<Double, Double>>()
            if (features != null) {
                for (i in features.times.indices) {
                    val time = features.times[i]
                    val strength = phraseStrength(i)
                    if (time in start..end && strength >= MIN_PHRASE) markers.add(time to strength.toDouble())
                }
            }
            for (cell in cells) {
                if (cell.boundary >= .55) markers.add(cell.start to cell.boundary)
                if (cell.vocalEnd >= .60 && cell.end < end) markers.add(cell.end to cell.vocalEnd)
            }
            val kept = mutableListOf<Double>()
            for ((time, _) in markers.sortedByDescending { it.second }) {
                if (kept.none { abs(it - time) < 4 * beat }) kept.add(time)
            }
            return kept.sorted().toDoubleArray()
        }

        fun anchor(time: Double): Double {
            val downbeat = track.bpmConfidence >= .35 && track.downbeats.binarySearch(time) >= 0
            val index = features?.times?.binarySearch(time) ?: -1
            val phrase = if (index >= 0) phraseStrength(index).toDouble() else 0.0
            return maxOf(if (downbeat) .6 else 0.0, phrase, at(time).vocalEnd)
        }

        // A four-second cell locates a passage. Local downbeats and phrase boundaries
        // supply candidate times without treating the cell edge as an exact downbeat.
        fun cues(seconds: Double, outgoing: Boolean): List<Double> {
            val latest = end - seconds
            if (latest < start) return emptyList()
            val edge = if (outgoing) latest else start
            val points = mutableSetOf(edge)
            fun offer(time: Double) {
                if (time !in start..latest || abs(time - edge) > 8.0) return
                if (!preservesVocals(time, time + seconds, outgoing)) return
                points.add(time)
            }
            if (track.bpmConfidence >= .35) track.downbeats.forEach(::offer)
            if (features != null) {
                for (i in features.times.indices) {
                    if (phraseStrength(i) >= MIN_PHRASE) offer(features.times[i])
                }
            }
            for (cell in cells) {
                if (cell.boundary >= .45 || cell.vocalEnd >= .45) {
                    offer(cell.start)
                    offer(cell.start - seconds * .5)
                    offer(cell.end - seconds * .5)
                }
            }
            val nearest = points.sortedBy { abs(it - edge) }
            if (nearest.size <= 20) return nearest
            // Retain the edge, then cover each beat before filling in nearby variants.
            val spacing = beatLength(outgoing)
            val kept = mutableListOf(edge)
            for (time in nearest.sortedByDescending(::anchor)) {
                if (kept.none { abs(it - time) < spacing }) kept.add(time)
                if (kept.size == 20) break
            }
            return (kept + nearest).distinct().take(20).sortedBy { abs(it - edge) }
        }

        private companion object {
            const val FALLBACK_SPACING = .5
            const val MIN_PHRASE = .45f
        }
    }

    // The BPM check alone can miss local tempo changes and missing beats.
    private fun aligned(a: DspProfile, b: DspProfile, from: Double, into: Double, bars: Int): Boolean {
        if (minOf(a.bpmConfidence, b.bpmConfidence) < 0.35 ||
            a.downbeats.binarySearch(from) < 0 || b.downbeats.binarySearch(into) < 0 ||
            !Plan.canAlignBeatMatch(a.outroBpm ?: a.bpm, b.introBpm ?: b.bpm, bars)) return false
        val first = a.beats.binarySearch(from)
        val second = b.beats.binarySearch(into)
        if (first < 0 || second < 0) return false
        val ratio = (b.introBpm ?: b.bpm) / (a.outroBpm ?: a.bpm)
        val strideA = if (ratio in .44.. .57) 2 else 1
        val strideB = if (ratio in 1.75..2.25) 2 else 1
        for (i in 1..(4 * bars / strideA)) {
            val beatA = a.beats.getOrNull(first + i * strideA) ?: return false
            val beatB = b.beats.getOrNull(second + i * strideB) ?: return false
            if (abs((beatA - from) - (beatB - into)) > .075) return false
        }
        return true
    }

    // Keep the edge-only entry point usable by the cross-version benchmark.
    fun generate(
        a: DspProfile, b: DspProfile, x: DspMixFeatures?, y: DspMixFeatures?,
        tail: List<MusicCell>, head: List<MusicCell>, lengthA: Long, lengthB: Long,
        gains: PreviewGains = PreviewGains(), finalScorer: FinalMixScorer? = null
    ) = generateAcrossSections(a, b, x, y, tail, head, lengthA, lengthB, gains, finalScorer)

    fun generateAcrossSections(
        a: DspProfile, b: DspProfile, x: DspMixFeatures?, y: DspMixFeatures?,
        tail: List<MusicCell>, head: List<MusicCell>, lengthA: Long, lengthB: Long,
        gains: PreviewGains = PreviewGains(), finalScorer: FinalMixScorer? = null,
        middleA: SectionSearch.Passage? = null, middleB: SectionSearch.Passage? = null,
        joint: Map<Pair<Double, Double>, PairAdvice>? = null
    ): List<FusionCandidate> {
        val out = Deck(a, x, tail)
        val into = Deck(b, y, head)
        val bpmA = a.outroBpm ?: a.bpm
        val bpmB = b.introBpm ?: b.bpm
        if (bpmA !in 30.0..300.0 || bpmB !in 30.0..300.0) return emptyList()
        val search = AdaptiveMixSearch(out, into, gains)
        val advice = joint?.get(out.start to into.start)
        for (bars in listOf(4, 8, 2)) {
            val duration = bars * 240.0 / bpmA
            val entries = into.cues(duration, outgoing = false)
            val timings = mutableListOf<Timing>()
            fun consider(base: Plan) {
                val window = base.window(lengthA, lengthB) ?: return
                if (window.durationMs != window.nominalMs) return
                val exit = base.cueA
                val entry = base.cueB
                val sync = base.snap
                val endA = exit + base.sourceOffset(1.0, true)
                val trim = out.levels.programBetween(endA, out.end) + into.levels.programBetween(into.start, entry)
                // A complete beat span rarely lands exactly on both file edges.
                // Allow the nearest bar for a mapped blend and charge for the skipped audio.
                val mapped = base.beatTempo != null
                val natural = bars <= 4 && if (mapped) {
                    out.end - endA <= 240.0 / base.bpmA && entry - into.start <= 240.0 / base.bpmB
                } else {
                    abs(out.end - endA) < .001 && abs(entry - into.start) < .001
                }
                for (pivot in listOf(.5, .375, .625, .25, .75)) {
                    val plan = base.copy(swap = pivot)
                    val left = out.at(exit + base.sourceOffset(pivot, true))
                    val right = into.at(entry + base.sourceOffset(pivot, false))
                    val drums = left.drums >= .55 && right.drums >= .55
                    val cost = .09 * trim + .15 * abs(pivot - .5) - .15 * (left.boundary + right.boundary)
                    fun offer(style: Style, bonus: Double = 0.0) {
                        val lengthCost = if (bars == 2 && style != Style.Short) .18 else 0.0
                        val adjustment = advice?.timingCost(style, bars) ?: 0.0
                        timings.add(Timing(style, plan, window, cost + lengthCost - bonus + adjustment, advice))
                    }
                    if (natural) offer(Style.Natural)
                    if (sync && drums) offer(Style.Rhythm)
                    val canRelay = advice != null && advice.styles.getValue(Style.Melody) >= .35 &&
                        advice.leads <= .20 && minOf(left.melody, right.melody) < .65
                    if (bars >= 4 && (!drums || sync) && (minOf(left.melody, right.melody) < .5 || canRelay) &&
                        maxOf(left.space, right.space) >= .5) {
                        offer(Style.Melody, .25 * (left.space + right.space))
                    }
                    val beforeA = out.at(exit + base.sourceOffset(pivot - .25, true))
                    val afterA = out.at(exit + base.sourceOffset(pivot + .25, true))
                    val beforeB = into.at(entry + base.sourceOffset(pivot - .25, false))
                    val afterB = into.at(entry + base.sourceOffset(pivot + .25, false))
                    if (beforeA.voice >= .6 && afterA.voice <= .4 && beforeB.voice <= .4 && afterB.voice >= .6) {
                        offer(Style.Vocal, .4 * beforeA.vocalEnd)
                    }
                    if (bars == 2 && !mapped && (drums && !sync || left.voice * right.voice > .25 ||
                            left.melody * right.melody > .30 || !Plan.canAlignBeatMatch(bpmA, bpmB, 2) ||
                            (advice?.separate ?: .0) >= .35)) {
                        offer(Style.Short)
                    }
                }
            }

            for (exit in out.cues(duration, outgoing = true)) {
                checkDspInterrupted()
                for (entry in entries) {
                    val sync = aligned(a, b, exit, entry, bars)
                    consider(Plan(exit, entry, bpmA, bpmB, bars, "smooth", false, .5, snap = sync))
                }
            }
            val entrances = into.beatSpans(bars, outgoing = false)
            for (from in out.beatSpans(bars, outgoing = true)) {
                checkDspInterrupted()
                for (to in entrances) {
                    val map = MixTempo.fit(from.offsets, to.offsets) ?: continue
                    consider(Plan(from.cue, to.cue, from.bpm, to.bpm, bars, "smooth", false, .5,
                        snap = true, tempo = map))
                }
            }
            // Keep every handoff position in contention, even when the midpoint ranks well.
            for (group in timings.groupBy { it.style to it.plan.pivot }.values) {
                search.evaluateGroup(group)
            }
        }
        SectionSearch.evaluate(search, out, into, middleA, middleB, lengthA, lengthB, joint)
        return search.finish(finalScorer)
    }
}

package automix

import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToLong

internal val Plan.fusionSpeedLabel: String get() = if (beatTempo == null) "原速"
    else String.format(Locale.ROOT, "保调变速 %.1f → %.1f BPM", bpmA, bpmB)

internal data class FusionCandidate(val label: String, val plan: Plan, val advice: PairAdvice? = null) {
    val buttonLabel: String get() {
        val title = planSummary(plan, label)
        if (label != StructurePlanning.Style.Section.label) return title
        return "$title · A ${fmtEdgeTime(plan.cueA)} → B ${fmtEdgeTime(plan.cueB)}"
    }
    val summary: String get() = String.format(
        Locale.ROOT, "%s · A %.2fs → B %.2fs · %d 小节 · %s · %s", label, plan.cueA, plan.cueB,
        plan.bars, Plan.volumes[plan.volume], plan.fusionSpeedLabel
    )
}

internal fun Plan.fits(lengthA: Long, lengthB: Long): Boolean {
    if (bars < 2 || cueB < 0.0) return false
    val window = window(lengthA, lengthB) ?: return false
    return window.durationMs == window.nominalMs
}

/** Times are absolute seconds in the source track. Only relative offsets go to Gemini. */
internal data class CueRegion(val start: Double, val end: Double, val points: List<Double>)
internal data class CueWindows(val out: CueRegion, val into: CueRegion, val bars: Int, val seconds: Double)

internal object FusionPlanning {
    fun transition(
        a: DspProfile, b: DspProfile, x: DspMixFeatures?, y: DspMixFeatures?,
        dropsA: Set<Double> = emptySet(), dropsB: Set<Double> = emptySet()
    ): DspRecommendation {
        val tail = MixLoudness(a, x)
        val head = MixLoudness(b, y)
        val lengthA = (tail.audibleEnd * 1000).roundToLong()
        val lengthB = (head.audibleEnd * 1000).roundToLong()
        val alternatives = GAlternatives(lengthA, lengthB)
        val g = SpotifyMixPlanning.transition(a, b, x, y, dropsA, dropsB, alternatives)
        val candidates = mutableListOf<FusionCandidate>()
        fun add(label: String, plan: Plan) {
            if (plan.cueA < tail.audibleStart || plan.cueB < head.audibleStart || !plan.fits(lengthA, lengthB)) return
            val similar = candidates.any { (_, other) ->
                abs(plan.cueA + plan.sourceOffset(plan.pivot, true) - other.cueA - other.sourceOffset(other.pivot, true)) < 3.0 &&
                    abs(plan.cueB + plan.sourceOffset(plan.pivot, false) - other.cueB - other.sourceOffset(other.pivot, false)) < 3.0 &&
                    abs(plan.duration - other.duration) < 2.0
            }
            if (!similar) candidates.add(FusionCandidate(label, plan))
        }

        add("G", g.plan)
        add("J", DspPlanning.transition(a, b).plan)
        val bpmA = a.outroBpm ?: a.bpm
        val bpmB = b.introBpm ?: b.bpm
        val bar = 240.0 / bpmA
        val available = minOf(tail.audibleEnd - tail.audibleStart, head.audibleEnd - head.audibleStart)
        val naturalBars = if (available >= 4 * bar) 4 else 2
        if (available >= naturalBars * bar) {
            val start = (lengthA - (naturalBars * bar * 1000).roundToLong()) / 1000.0
            val natural = Plan(start, head.audibleStart, bpmA, bpmB, naturalBars, "smooth", false, 0.5)
            add("自然收尾", natural)
        }
        // Try a longer phrase only when the two grids can stay aligned without time stretching.
        val preferEight = Plan.canAlignBeatMatch(bpmA, bpmB, 8) && minOf(a.bpmConfidence, b.bpmConfidence) >= 0.35
        for (bars in if (preferEight) listOf(8, naturalBars) else listOf(naturalBars)) {
            val out = region(a, x, tail, true, bars * bar, lengthA)
            val into = region(b, y, head, false, bars * bar, lengthB)
            val exit = out.points.maxByOrNull { boundary(x, it) - (out.end - it) / 60.0 } ?: continue
            val entry = into.points.maxByOrNull { boundary(y, it) - (it - into.start) / 60.0 } ?: continue
            val phrase = handoff(a, b, x, y, exit, entry, bars)
            if (bars == 8 && (!phrase.snap || phrase.volume == "mix-handoff")) continue
            add("乐句", phrase)
            break
        }
        if (candidates.size < 4) {
            val others = alternatives.select(g.plan, x, y).drop(1)
            for ((index, plan) in others.withIndex()) {
                if (candidates.size >= 4) break
                add("G 备选 ${index + 1}", plan)
            }
        }
        candidates.sortBy { it.plan.bars == 2 }
        val first = candidates.firstOrNull() ?: return DspRecommendation(
            Plan(a.duration, 0.0, bpmA, bpmB, 2, "off", false, 0.5),
            listOf("AI · 没有可完整播放的 2 小节转场，直接衔接。")
        )
        val reasons = listOf("AI · 本地推荐 · ${first.summary}") + if (first.plan == g.plan) g.reasons else emptyList()
        return DspRecommendation(first.plan, reasons, candidates)
    }

    private fun boundary(features: DspMixFeatures?, time: Double): Double {
        if (features == null || features.times.isEmpty()) return 0.0
        val found = features.times.binarySearch(time)
        val index = if (found >= 0) found else (-found - 2).coerceAtLeast(0)
        return features.phraseBoundaries[index] * 0.7 + features.boundaries[index] * 0.3 -
            features.value(index, DspMixFeatures.VOICE) * 0.25
    }

    fun geminiWindows(
        a: DspProfile, b: DspProfile, x: DspMixFeatures?, y: DspMixFeatures?,
        lengthA: Long, lengthB: Long, local: List<FusionCandidate>
    ): CueWindows {
        val tail = MixLoudness(a, x)
        val head = MixLoudness(b, y)
        val bpm = a.outroBpm ?: a.bpm
        val lengths = if (local.firstOrNull()?.plan?.bars == 8) listOf(8, 4, 2) else listOf(4, 2)
        for (bars in lengths) {
            val seconds = bars * 240.0 / bpm
            val out = region(a, x, tail, true, seconds, lengthA, local.map { it.plan.cueA })
            val into = region(b, y, head, false, seconds, lengthB, local.map { it.plan.cueB })
            if (out.points.size >= 2 && into.points.size >= 2) return CueWindows(out, into, bars, seconds)
        }
        throw GeminiFailure("没有足够的切点能完整播放至少 2 小节，已保留本地方案。")
    }

    private fun region(
        track: DspProfile, features: DspMixFeatures?, levels: MixLoudness,
        outgoing: Boolean, seconds: Double, lengthMs: Long,
        suggested: List<Double> = emptyList()
    ): CueRegion {
        val limit = minOf(levels.audibleEnd, lengthMs / 1000.0)
        val span = minOf(28.0, (limit - levels.audibleStart) / 2)
        val start = if (outgoing) limit - span else levels.audibleStart
        val end = if (outgoing) limit else start + span
        val last = ((end * 1000).roundToLong() - (seconds * 1000).roundToLong()) / 1000.0
        if (last <= start) return CueRegion(start, end, emptyList())
        val grid = if (track.bpmConfidence >= 0.35) track.downbeats.filter { it in start..last } else emptyList()
        val anchors = if (grid.size >= 3) grid else features?.times?.filter { it in start..last }.orEmpty()
        val points = mutableListOf<Double>()
        if (!outgoing) points.add(start)
        // Cover the whole excerpt, even if all of G's best windows cluster around the same phrase.
        for (bin in 0 until 10) {
            val left = start + (last - start) * bin / 10
            val right = start + (last - start) * (bin + 1) / 10
            val point = anchors.filter { it in left..right }.maxByOrNull { boundary(features, it) }
                ?: if (grid.size < 3) (left + right) / 2 else continue
            if (points.isEmpty() || point - points.last() >= 1.0) points.add(point)
        }
        if (outgoing && (points.isEmpty() || last - points.last() >= 1.0)) points.add(last)
        for (cue in suggested) {
            if (cue in start..last && points.none { abs(it - cue) < 0.75 }) points.add(cue)
        }
        return CueRegion(start, end, points.sorted())
    }

    fun canSnap(a: DspProfile, b: DspProfile, exit: Double, entry: Double, bars: Int): Boolean =
        minOf(a.bpmConfidence, b.bpmConfidence) >= 0.35 &&
            a.downbeats.binarySearch(exit) >= 0 && b.downbeats.binarySearch(entry) >= 0 &&
            Plan.canAlignBeatMatch(a.outroBpm ?: a.bpm, b.introBpm ?: b.bpm, bars)

    private fun handoff(
        a: DspProfile, b: DspProfile, x: DspMixFeatures?, y: DspMixFeatures?,
        exit: Double, entry: Double, bars: Int
    ): Plan {
        val bpmA = a.outroBpm ?: a.bpm
        val bpmB = b.introBpm ?: b.bpm
        val bar = 240.0 / bpmA
        fun overlap(feature: Int, duration: Double): Double {
            val first = x?.featureMean(feature, exit, exit + duration) ?: 0.0
            val second = y?.featureMean(feature, entry, entry + duration) ?: 0.0
            return first * second
        }
        val aligned = canSnap(a, b, exit, entry, bars)
        val crowded = overlap(DspMixFeatures.VOICE, bars * bar) >= 0.10 ||
            (!aligned && overlap(DspMixFeatures.PERC, bars * bar) >= 0.18)
        val bass = overlap(DspMixFeatures.BASS, bars * bar) > 0.09
        return Plan(
            exit, entry, bpmA, bpmB, bars, if (crowded) "mix-handoff" else "mix-power",
            bass, 0.5, filter = if (crowded) "low-out" else "none",
            eq = if (bass) "bass-blend" else "none", snap = aligned
        )
    }
}

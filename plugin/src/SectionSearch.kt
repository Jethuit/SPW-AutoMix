package automix

import automix.StructurePlanning.BeatSpan
import automix.StructurePlanning.Deck
import automix.StructurePlanning.Style
import automix.StructurePlanning.Timing
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/** Locate a musical event before choosing a cue. The lead-in belongs to the mix. */
internal object SectionSearch {
    data class Event(val time: Double, val strength: Double)
    data class Passage(val event: Event, val cells: List<MusicCell>)

    private const val EARLIEST_EXIT = .70
    private const val LATEST_ENTRY = .40

    // Measure the cue on the track's own playback timeline. Near the edges the
    // musical match dominates. Near both limits the cost outweighs the .55 bonus.
    internal fun positionCost(cueMs: Long, lengthMs: Long, outgoing: Boolean): Double? {
        if (lengthMs <= 0 || cueMs !in 0L..lengthMs) return null
        val fraction = cueMs.toDouble() / lengthMs
        val distance = if (outgoing) {
            if (fraction < EARLIEST_EXIT) return null
            (1 - fraction) / (1 - EARLIEST_EXIT)
        } else {
            if (fraction > LATEST_ENTRY) return null
            fraction / LATEST_ENTRY
        }
        return .35 * distance * distance
    }

    // Compare both halves of the next two bars with the previous two. A single
    // loud fill should not displace a sustained change in the rhythm section.
    fun find(
        track: DspProfile, features: DspMixFeatures?, edge: GeminiStructure, outgoing: Boolean
    ): Event? {
        val f = features ?: return null
        if (track.bpm !in 30.0..300.0) return null
        val beat = 60.0 / track.bpm
        val margin = minOf(8 * beat, 12.0)
        val halfClip = (edge.end - edge.start) / 2
        val duration = edge.lengthMs / 1000.0
        val first = if (outgoing) maxOf(edge.first + margin, EARLIEST_EXIT * duration) else edge.end
        val last = if (outgoing) edge.start else minOf(edge.last - margin, LATEST_ENTRY * duration + halfClip)
        if (last < first || halfClip < margin) return null
        val sections = f.sectionBoundaries(track)
        val levels = MixLoudness(track, f)
        var best: Event? = null
        var bestScore = Double.NEGATIVE_INFINITY
        for (i in 8..f.times.size - 8) {
            if (i % 128 == 0) checkDspInterrupted()
            val time = f.times[i]
            if (time !in first..last) continue
            if (time - f.times[i - 8] > 14.0 || f.times[i + 7] - time > 14.0) continue
            fun change(feature: Int): Double {
                fun mean(start: Int, count: Int) =
                    (start until start + count).sumOf { f.value(it, feature) } / count
                val before = mean(i - 8, 8)
                val early = mean(i, 4) - before
                val late = mean(i + 4, 4) - before
                return if (outgoing) -maxOf(early, late) else minOf(early, late)
            }
            val groove = change(DspMixFeatures.PERC)
            val bass = change(DspMixFeatures.BASS)
            val level = change(DspMixFeatures.LEVEL)
            val vocal = change(DspMixFeatures.VOICE)
            val contrast = .45 * groove + .30 * bass + .25 * level
            val phrase = maxOf(f.phraseBoundaries[i].toDouble(), if (sections[i]) .7 else .0)
            val drop = if (outgoing) .0 else f.drops[i].toDouble()
            val release = if (outgoing) vocal.coerceAtLeast(.0) else .0
            if (maxOf(contrast, .5 * release, drop) < .07 && f.phraseBoundaries[i] < .55f) continue
            val downbeat = track.downbeats.binarySearch(time) >= 0
            val strength = .38 * phrase + .15 * f.boundaries[i] + .32 * drop +
                .85 * contrast + .32 * release + (if (downbeat) .08 else .0)
            if (strength < .32) continue
            if (levels.level(time - beat) < -55 && levels.level(time + beat) < -55) continue
            // A needs at least the four-bar mix's lead-in. B's drop can occur
            // after 40% if its lead-in still starts inside the allowed range.
            val lead = if (outgoing) 8 * track.periodAt(time) else halfClip
            val cost = positionCost(((time - lead) * 1000).roundToLong(), edge.lengthMs, outgoing) ?: continue
            val score = strength - cost
            if (score <= bestScore) continue
            bestScore = score
            best = Event(time, strength)
        }
        return best
    }

    private fun tailEvent(deck: Deck): Event {
        val period = deck.beatLength(true)
        val target = deck.end - 3 * period
        val beat = deck.track.downbeats.filter { it in deck.start..deck.end && abs(it - target) <= 2 * period }
            .minByOrNull { abs(it - target) }
        return Event(beat ?: target, .0)
    }

    private fun DspProfile.periodAt(time: Double): Double {
        val hit = beats.binarySearch(time)
        val fallback = 60.0 / bpm
        if (hit < 4 || bpmConfidence < .35) return fallback
        val gaps = (hit - 4 until minOf(hit + 4, beats.lastIndex)).map { beats[it + 1] - beats[it] }.sorted()
        val period = gaps[gaps.size / 2]
        if (period !in .2..2.0) return fallback
        // Missing beats near the end can leave only a few uneven intervals.
        // Do not extrapolate them over a long lead-in on the other deck.
        val consistent = gaps.count { abs(it - period) <= period * .18 }
        return if (consistent >= 4 && consistent * 3 >= gaps.size * 2) period else fallback
    }

    private fun Deck.spanAt(time: Double, bars: Int): BeatSpan? {
        if (track.bpmConfidence < .45) return null
        val beats = track.beats
        val first = beats.binarySearch(time) - 2 * bars
        val last = first + bars * 4
        if (first < 0 || last >= beats.size || beats[first] < start || beats[last] > end) return null
        val period = (beats[last] - beats[first]) / (4 * bars)
        if (period !in .2..2.0) return null
        for (i in first until last) {
            if (abs(beats[i + 1] - beats[i] - period) > .18 * period) return null
        }
        return BeatSpan(beats[first], (first..last).map { ((beats[it] - beats[first]) * 1000).roundToInt() })
    }

    fun evaluate(
        search: AdaptiveMixSearch, tail: Deck, head: Deck, middleA: Passage?, middleB: Passage?,
        lengthA: Long, lengthB: Long, joint: Map<Pair<Double, Double>, PairAdvice>? = null
    ) {
        if (middleA == null && middleB == null) return
        val exits = mutableListOf(tail to tailEvent(tail))
        val entries = mutableListOf(head to Event(head.start, .0))
        if (middleA != null) exits.add(Deck(tail.track, tail.features, middleA.cells) to middleA.event)
        if (middleB != null) entries.add(Deck(head.track, head.features, middleB.cells) to middleB.event)
        for ((a, from) in exits) for ((b, to) in entries) {
            if (a === tail && b === head) continue
            val advice = joint?.get(a.start to b.start)
            if (joint != null && advice == null) continue
            val periodA = a.track.periodAt(from.time)
            val periodB = b.track.periodAt(to.time)
            fun offer(plan: Plan) {
                val window = plan.window(lengthA, lengthB) ?: return
                // Check each actual start, including longer overlays and beat-mapped plans.
                val exitCost = positionCost(window.startMs, lengthA, outgoing = true) ?: return
                val entryCost = positionCost(window.entryMs, lengthB, outgoing = false) ?: return
                val endA = plan.cueA + window.sourceOffset(1.0, true)
                val endB = plan.cueB + window.sourceOffset(1.0, false)
                if (plan.cueA < a.start || plan.cueB < b.start || endB > b.end + .001) return
                if (a !== tail && endA > a.end + .001) return
                // The old track may end naturally just after the downbeat, as in
                // a long overlay. Never truncate an interior phrase to fit a clip.
                if (window.durationMs < window.nominalMs &&
                    (a !== tail || !plan.reachesNaturalTail(window, lengthA, lengthB))) return
                val hit = plan.cueB + plan.sourceOffset(plan.pivot, false)
                val leadIn = b.at(hit - 4 * periodB)
                val arrival = b.at(hit + 2 * periodB)
                val lift = (arrival.drums - leadIn.drums).coerceAtLeast(.0)
                val release = a.at(from.time - 2 * periodA).vocalEnd
                val boundary = maxOf(arrival.boundary, a.at(from.time).boundary)
                val evidence = .16 * (from.strength + to.strength) + .20 * lift + .10 * release + .10 * boundary
                val preference = advice?.timingCost(Style.Section, plan.bars) ?: 0.0
                val timing = Timing(Style.Section, plan, window,
                    exitCost + entryCost - evidence.coerceAtMost(.55) + preference, advice)
                search.evaluate(timing, a, b)
            }
            for (bars in listOf(4, 8, 12)) {
                checkDspInterrupted()
                val left = a.spanAt(from.time, bars)
                val lead = 2 * bars * periodA
                val entry = if (b === head) b.start else to.time - lead
                val firstBeat = if (b === head) b.track.downbeats.firstOrNull { it in b.start..b.start + 2 * periodB } else null
                val hitB = if (firstBeat == null) to.time else {
                    val index = b.track.beats.binarySearch(firstBeat)
                    if (index < 0) to.time else b.track.beats.getOrNull(index + 2 * bars) ?: to.time
                }
                val right = b.spanAt(hitB, bars)
                val sync = left != null && right != null &&
                    abs(left.cue - from.time + lead) <= .04 && abs(right.cue - entry) <= .04 &&
                    left.offsets.indices.all { abs(left.offsets[it] - right.offsets[it]) <= 75 }
                val raw = Plan(from.time - lead, entry, 60 / periodA, 60 / periodB,
                    bars, "smooth", false, .5, snap = sync)
                offer(raw)
                if (left == null || right == null || bars > 8) continue
                val map = MixTempo.fit(left.offsets, right.offsets) ?: continue
                offer(raw.copy(cueA = left.cue, cueB = right.cue, bpmA = left.bpm, bpmB = right.bpm,
                    snap = true, swap = map.beatPhase(2 * bars), tempo = map))
            }
        }
    }
}

package automix

import automix.StructurePlanning.Deck
import automix.StructurePlanning.Style
import automix.StructurePlanning.Timing
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.sqrt

/** Optional second stage. The caller can bind both files and render with DspPreview.
 * Return an additional cost (lower is better). Each distinct finalist is scored once. */
internal fun interface FinalMixScorer {
    fun prepare(windows: List<TransitionWindow>) {}
    fun cost(plan: Plan, window: TransitionWindow, gains: PreviewGains): Double
}

/** Coordinates on the two original tracks, in seconds. */
internal data class MixPosition(val a: Double, val b: Double, val overlap: Double = 0.0) {
    fun closeTo(other: MixPosition, beatA: Double, beatB: Double) =
        abs(a - other.a) < beatA - 1e-7 && abs(b - other.b) < beatB - 1e-7

    companion object {
        private const val AUDIBLE_GAIN = .25

        fun at(window: TransitionWindow, fraction: Double, overlap: Double = 0.0): MixPosition {
            return MixPosition(
                window.startMs / 1000.0 + window.sourceOffset(fraction, true),
                window.entryMs / 1000.0 + window.sourceOffset(fraction, false),
                overlap
            )
        }

        fun measure(
            window: TransitionWindow, pivot: Double, curve: List<Triple<Double, Double, Double>>
        ): MixPosition {
            var crossing: Double? = null
            var audible = 0.0
            for (i in 1 until curve.size) {
                val (start, a0, b0) = curve[i - 1]
                val (end, a1, b1) = curve[i]
                val delta = a0 - b0
                if (crossing == null && delta > 0 && a1 <= b1) {
                    crossing = start + (end - start) * delta / (delta + b1 - a1)
                }
                // Clip this linear segment to the interval where both gains reach the floor.
                if (maxOf(a0, a1) < AUDIBLE_GAIN || maxOf(b0, b1) < AUDIBLE_GAIN) continue
                var from = 0.0
                var to = 1.0
                if (a0 < AUDIBLE_GAIN) from = (AUDIBLE_GAIN - a0) / (a1 - a0)
                if (b0 < AUDIBLE_GAIN) from = maxOf(from, (AUDIBLE_GAIN - b0) / (b1 - b0))
                if (a1 < AUDIBLE_GAIN) to = (AUDIBLE_GAIN - a0) / (a1 - a0)
                if (b1 < AUDIBLE_GAIN) to = minOf(to, (AUDIBLE_GAIN - b0) / (b1 - b0))
                audible += (end - start) * (to - from).coerceAtLeast(0.0)
            }
            val fallback = ((pivot - window.phaseStart) / (window.phaseEnd - window.phaseStart)).coerceIn(0.0, 1.0)
            return at(window, crossing ?: fallback, audible * window.durationMs / 1000)
        }
    }
}

/** A search lives for one pair only. No source audio is decoded during the estimate. */
internal class AdaptiveMixSearch(
    private val out: Deck, private val into: Deck, private val gains: PreviewGains
) {
    private data class Candidate(
        val plan: Plan, val window: TransitionWindow, val cost: Double, val position: MixPosition,
        val advice: PairAdvice?
    )
    private val pool = mutableMapOf<Style, MutableList<Candidate>>()
    private val beatA = out.beatLength(outgoing = true)
    private val beatB = into.beatLength(outgoing = false)
    private val phrasesA = out.phraseStarts(beatA)
    private val phrasesB = into.phraseStarts(beatB)

    private fun DoubleArray.phraseAt(time: Double): Int {
        val hit = binarySearch(time)
        return if (hit >= 0) hit + 1 else -hit - 1
    }

    // Both pruning stages must let another phrase compete before spending the
    // remaining slots on consecutive beats. Never modify the actual mix cost.
    private fun <T> prioritize(
        ranked: List<T>, limit: Int, planOf: (T) -> Plan, positionOf: (T) -> MixPosition
    ): List<T> {
        val chosen = mutableListOf<T>()
        val positions = mutableListOf<MixPosition>()
        val coveredA = mutableSetOf<Int>()
        val coveredB = mutableSetOf<Int>()
        fun include(option: T, position: MixPosition) {
            val plan = planOf(option)
            chosen.add(option)
            positions.add(position)
            coveredA.add(phrasesA.phraseAt(plan.cueA))
            coveredB.add(phrasesB.phraseAt(plan.cueB))
        }
        // Compare both clocks even if they share the same cue and handoff.
        // Only collapse similar results after scoring the rendered audio.
        val first = ranked.firstOrNull() ?: return emptyList()
        include(first, positionOf(first))
        val firstMapped = planOf(first).beatTempo != null
        ranked.firstOrNull { (planOf(it).beatTempo != null) != firstMapped }?.let {
            include(it, positionOf(it))
        }
        fun selectWhere(eligible: (Plan) -> Boolean) {
            for (option in ranked) {
                if (chosen.size >= limit) return
                val plan = planOf(option)
                if (!eligible(plan)) continue
                val position = positionOf(option)
                if (positions.any { it.closeTo(position, beatA, beatB) }) continue
                include(option, position)
            }
        }
        selectWhere { plan ->
            phrasesA.phraseAt(plan.cueA) !in coveredA || phrasesB.phraseAt(plan.cueB) !in coveredB
        }
        selectWhere { plan ->
            chosen.none { other ->
                val previous = planOf(other)
                abs(previous.cueA - plan.cueA) < beatA && abs(previous.cueB - plan.cueB) < beatB
            }
        }
        selectWhere { true }
        return chosen
    }

    // Compare only within one length/style/pivot group. The original best timing is protected.
    fun evaluateGroup(group: List<Timing>) {
        val best = group.minBy { it.cost }
        val ranked = listOf(best) + group.filterNot { it === best }.sortedBy {
            it.cost - ANCHOR_BONUS * (out.anchor(it.plan.cueA) + into.anchor(it.plan.cueB))
        }
        val chosen = prioritize(ranked, TIMINGS_PER_GROUP, Timing::plan) {
            MixPosition.at(it.window, it.plan.pivot)
        }
        (chosen + ranked).distinct().take(TIMINGS_PER_GROUP).forEach(::evaluate)
    }

    private data class Sound(
        val cell: MusicCell, val power: Double, val bass: Double, val treble: Double
    )

    private fun Deck.sample(time: Double, gainDb: Float, outgoing: Boolean): Sound {
        val bands = features
        val fallback = if (outgoing) track.lowRatioTail else track.lowRatioHead
        var bass = fallback
        var treble = .18
        if (bands != null && bands.times.isNotEmpty()) {
            val hit = bands.times.binarySearch(time)
            val index = if (hit >= 0) hit else (-hit - 2).coerceAtLeast(0)
            if (abs(bands.times[index] - time) < 2 && bands.value(index, DspMixFeatures.LEVEL) > .1) {
                bass = bands.value(index, DspMixFeatures.BASS)
                // Timbre descriptors are square roots of band power. Bands 9–11 start at 2.4 kHz.
                treble = (9 until DspMixFeatures.BANDS).sumOf { band ->
                    val magnitude = bands.value(index, band)
                    magnitude * magnitude
                }
            }
        }
        val low = bass.coerceIn(0.0, .95)
        return Sound(at(time), MixLoudness.power(levels.level(time) + gainDb), low, treble.coerceIn(0.0, 1 - low))
    }

    private data class Frame(val a: Sound, val b: Sound, val targetDb: Double)
    private data class Bands(val low: Double, val mid: Double, val high: Double)

    // Approximate the preview's Butterworth low-pass by its power response at two
    // representative frequencies. The low shelf is controlled separately by EQ.
    private fun pass(cutoff: Double, hz: Double): Double {
        val ratio = hz / cutoff
        return 1.0 / (1.0 + ratio * ratio * ratio * ratio)
    }

    private fun response(plan: Plan, deck: Int, window: TransitionWindow): Array<Bands> {
        val envelope = plan.eqEnvelope(deck)
        val sweep = plan.filterSweep(deck)
        val reduction = 1 - 10.0.pow(EqBand.Low.cutDb / 20)
        return Array(STEPS + 1) { i ->
            val u = window.phase(i.toDouble() / STEPS)
            val low = 1 - reduction * (envelope?.attenuationAt(u) ?: 0.0)
            val cutoff = sweep?.cutoff(u, plan.pivot, deck == 0)
            if (cutoff == null || cutoff >= Plan.HOST_LPF_MAX_HZ) Bands(low * low, 1.0, 1.0)
            else Bands(low * low, pass(cutoff, 1500.0), pass(cutoff, 5000.0))
        }
    }

    private fun Bands.retained(sound: Sound) =
        low * sound.bass + mid * (1 - sound.bass - sound.treble) + high * sound.treble

    private fun estimate(
        timing: Timing, volume: String, frames: Array<Frame>, curve: List<Triple<Double, Double, Double>>,
        responseA: Array<Bands>, responseB: Array<Bands>
    ): Double {
        var penalty = 0.0
        var previousError = 0.0
        var knot = 0
        for (i in frames.indices) {
            // TransitionWindow.gains includes every 1/48 step plus extra knots near edges.
            val phase = i.toDouble() / STEPS
            while (knot < curve.lastIndex && curve[knot].first < phase - 1e-5) knot++
            val (_, ga, gb) = curve[knot]
            val (a, b, target) = frames[i]
            val fxA = responseA[i]
            val fxB = responseB[i]
            val powerA = a.power * ga * ga
            val powerB = b.power * gb * gb
            val total = powerA * fxA.retained(a) + powerB * fxB.retained(b)
            // Do not penalize a drop for being louder than its own build-up.
            // Excess energy above the louder source still counts against an overlay.
            val reference = if (timing.style == Style.Section) {
                MixLoudness.decibels(maxOf(a.power, b.power)).coerceIn(target - 3, target + 3)
            } else target
            val error = MixLoudness.decibels(total) - reference
            val jump = if (i == 0) 0.0 else abs(error - previousError)
            previousError = error
            penalty += .13 * abs(error) + .32 * jump + .24 * (abs(error) - 3).coerceAtLeast(0.0)

            // A quiet dip can still contain two equally audible singers.
            val overlap = 2 * ga * gb / (ga * ga + gb * gb).coerceAtLeast(1e-9)
            val voices = a.cell.voice * b.cell.voice
            val drums = if (timing.plan.snap) 0.0 else a.cell.drums * b.cell.drums
            if (overlap > .55 && voices > .42 && timing.style != Style.Short) return Double.POSITIVE_INFINITY
            if (overlap > .55 && drums > .40 && timing.plan.bars > 2) return Double.POSITIVE_INFINITY

            val lowA = powerA * fxA.low * a.bass
            val lowB = powerB * fxB.low * b.bass
            val baseline = (powerA + powerB).coerceAtLeast(1e-12)
            val bassClash = 2 * sqrt(lowA * lowB) / baseline
            val bassLoss = (powerA * a.bass + powerB * b.bass - lowA - lowB) / baseline
            val presenceA = .65 * fxA.mid + .35 * fxA.high
            val presenceB = .65 * fxB.mid + .35 * fxB.high
            val leadOverlap = overlap * sqrt(presenceA * presenceB)
            val competingLeads = a.cell.melody * b.cell.melody
            val dulling = (powerA * (1 - presenceA) + powerB * (1 - presenceB)) / baseline
            val vocalLoss = a.cell.voice * (1 - ga * presenceA) + b.cell.voice * (1 - gb * presenceB)
            penalty += 4 * voices * overlap + .5 * vocalLoss + 1.3 * competingLeads * leadOverlap + 2 * drums * overlap
            penalty += (1.2 + drums) * bassClash + .7 * bassLoss + .35 * dulling
            // Styles describe an audible goal, not a prescribed combination of controls.
            penalty += when (timing.style) {
                Style.Natural -> .55 * dulling + .4 * bassLoss
                Style.Rhythm -> 1.3 * bassClash + .35 * (1 - overlap)
                Style.Melody -> .45 * (1 - overlap) + .5 * dulling
                Style.Vocal -> vocalLoss
                Style.Short -> 1.2 * overlap
                Style.Section -> {
                    val beforeHit = timing.window.phase(phase) < timing.plan.pivot
                    val lostLead = if (beforeHit) a.cell.melody * (1 - ga * presenceA) else .0
                    val lostBeat = if (beforeHit) .0 else b.cell.drums * (1 - gb * fxB.low)
                    val abrupt = if (volume == "full-overlap" && i == 1) powerB / baseline else .0
                    .65 * lostLead + .8 * lostBeat + 10 * abrupt
                }
            }
        }
        return timing.cost + penalty / frames.size
    }

    fun evaluate(timing: Timing) = evaluate(timing, out, into)

    fun evaluate(timing: Timing, outgoing: Deck, incoming: Deck) {
        checkDspInterrupted()
        val base = timing.plan
        val window = timing.window
        val edgeA = MixLoudness.decibels(outgoing.levels.contextPower(base.cueA - .25)) + gains.aDb
        val endB = base.cueB + window.sourceOffset(1.0, false)
        val edgeB = MixLoudness.decibels(incoming.levels.contextPower(endB + .25)) + gains.bDb
        val frames = Array(STEPS + 1) { i ->
            val u = i.toDouble() / STEPS
            Frame(outgoing.sample(base.cueA + window.sourceOffset(u, true), gains.aDb, true),
                incoming.sample(base.cueB + window.sourceOffset(u, false), gains.bDb, false),
                edgeA * (1 - u) + edgeB * u)
        }
        val choices = if (timing.style == Style.Section) volumes + "full-overlap" else volumes
        val curves = choices.associateWith { window.gains(base.copy(volume = it)) }
        val positions = curves.mapValues { (volume, curve) ->
            val measured = MixPosition.measure(window, base.pivot, curve)
            if (volume == "full-overlap") MixPosition.at(window, base.pivot / window.phaseEnd, measured.overlap)
            else measured
        }
        val byCurve = mutableMapOf<String, Candidate>()
        for (eq in equalizers) {
            for (filter in filters) {
                val shaped = base.copy(eq = eq, bass = eq != "none", filter = filter)
                val left = response(shaped, 0, window)
                val right = response(shaped, 1, window)
                // Do not trade a transparent transition for negligible estimated improvements.
                val processing = (if (shaped.bass) .009 else 0.0) + (if (filter != "none") .012 else 0.0)
                for ((volume, curve) in curves) {
                    // Keep a full-level entrance filtered and hand the bass over at the event.
                    if (volume == "full-overlap" && (eq !in overlayEqs || filter != "low-in")) continue
                    val position = positions.getValue(volume)
                    val preference = timing.advice?.mixCost(position, shaped) ?: 0.0
                    val cost = estimate(timing, volume, frames, curve, left, right) + processing + preference
                    if (cost.isFinite() && cost < (byCurve[volume]?.cost ?: Double.POSITIVE_INFINITY)) {
                        byCurve[volume] = Candidate(shaped.copy(volume = volume), timing.window, cost, position, timing.advice)
                    }
                }
            }
        }
        pool.getOrPut(timing.style) { mutableListOf() }.addAll(byCurve.values)
    }

    private fun shortlist(options: List<Candidate>, limit: Int): List<Candidate> {
        val ranked = options.sortedBy { it.cost }.distinctBy { it.plan }
        val chosen = prioritize(ranked, limit - 1, Candidate::plan, Candidate::position)
        // A long overlay and a short crossfade may hand over on the exact same
        // beat. Let the renderer hear both before eliminating similar positions.
        val overlays = ranked.filter { it.plan.volume == "full-overlap" }
        val overlay = overlays.firstOrNull { it.plan.bars == 12 } ?: overlays.firstOrNull()
        return (chosen + listOfNotNull(overlay) + ranked).distinctBy { it.plan }.take(limit)
    }

    fun finish(scorer: FinalMixScorer?): List<FusionCandidate> {
        val finalists = pool.mapValues { (style, options) ->
            val limit = if (pool.size > 5 && style != Style.Section) 4 else PER_STYLE
            shortlist(options, limit)
        }
        if (finalists.values.all { it.isEmpty() }) return emptyList()
        scorer?.prepare(finalists.values.flatten().map { it.window }.distinct())
        val extra = mutableMapOf<Plan, Double>()
        val ranked = finalists.flatMap { (style, options) ->
            options.map { option ->
                checkDspInterrupted()
                val adjustment = extra.getOrPut(option.plan) {
                    scorer?.cost(option.plan, option.window, gains) ?: 0.0
                }
                style to option.copy(cost = option.cost + adjustment)
            }
        }.sortedBy { it.second.cost }
        val selected = mutableMapOf<Style, Candidate>()
        val bestCosts = mutableMapOf<Style, Double>()
        for ((style, option) in ranked) {
            if (!option.cost.isFinite() || style in selected) continue
            val best = bestCosts.getOrPut(style) { option.cost }
            if (option.cost > best + MAX_REPLACEMENT_COST) continue
            if (selected.values.any { other ->
                    other.position.closeTo(option.position, beatA, beatB) &&
                        abs(other.position.overlap - option.position.overlap) < OVERLAP_DIFFERENCE
                }) continue
            selected[style] = option
        }
        val choices = selected.map { (style, option) -> FusionCandidate(style.label, option.plan, option.advice) }
        // A shorter handoff and a long overlay can share the same downbeat but
        // sound very different. Keep the scored overlay without changing the winner.
        val overlay = ranked.firstOrNull { (style, option) ->
            style == Style.Section && option.plan.bars == 12 &&
                option.plan.volume == "full-overlap" && option.cost.isFinite()
        }?.second ?: return choices
        if (choices.isEmpty() || choices.any { it.plan == overlay.plan }) return choices
        return choices + FusionCandidate("长叠加", overlay.plan, overlay.advice)
    }

    companion object {
        private const val STEPS = 48
        private const val PER_STYLE = 5
        private const val TIMINGS_PER_GROUP = 4
        private const val ANCHOR_BONUS = .04
        private const val OVERLAP_DIFFERENCE = 1.0
        private const val MAX_REPLACEMENT_COST = .15
        private val volumes = listOf("mix-power", "smooth", "mix-handoff", "duck-bed", "slow-melt", "fade-fast-out")
        private val equalizers = listOf("none", "bass-blend", "bass-swap", "bass-cut-long", "bass-gap")
        private val overlayEqs = setOf("bass-blend", "bass-swap", "bass-gap")
        private val filters = listOf("none", "low-in", "low-out", "both-low", "low-out-full")
    }
}

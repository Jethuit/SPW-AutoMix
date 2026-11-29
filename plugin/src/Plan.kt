package automix

import kotlinx.serialization.json.*
import kotlin.math.*

internal enum class EqBand(val cutDb: Double) {
    Low(Plan.HOST_BASS_CUT_DB), Mid(-10.0), High(-8.0)
}

internal enum class TransitionEffect(val id: String, val label: String) {
    None("none", "无效果"),
    LegacyEcho("echo", "半拍回声"),
    EchoQuarter("echo-quarter", "1/4 拍紧凑回声"),
    ReverbMidFade("reverb-mid-fade", "混响中段淡出（仅试听）"),
    ReverbEndCut("reverb-end-cut", "混响末尾切出（仅试听）"),
    ReverbEndFade("reverb-end-fade", "混响末尾淡出（仅试听）");

    val isEcho get() = this == LegacyEcho || this == EchoQuarter
    val reverb get() = this == ReverbMidFade || this == ReverbEndCut || this == ReverbEndFade

    fun echoDelayMs(bpm: Double): Double = when (this) {
        EchoQuarter -> (15000.0 / bpm).coerceIn(40.0, 1500.0)
        else -> (30000.0 / bpm).coerceIn(40.0, 1500.0)
    }

    val echoFeedback: Double
        get() = when (this) {
            EchoQuarter -> Plan.HOST_ECHO_QUARTER_FEEDBACK
            else -> Plan.HOST_ECHO_FEEDBACK
        }

    fun reverbWet(phase: Double): Double = when (this) {
        ReverbMidFade -> (2.0 * phase).coerceIn(0.0, 1.0)
        ReverbEndCut, ReverbEndFade -> (2.0 * phase - 1.0).coerceIn(0.0, 1.0)
        else -> 0.0
    }

    companion object {
        val options = entries.associateWith { it.label }
    }
}

internal data class EqEnvelope(
    val start: Double,
    val end: Double,
    private val from: Double,
    private val to: Double
) {
    fun attenuationAt(phase: Double): Double =
        from + (to - from) * smoothstep((phase - start) / (end - start))
}

internal enum class FilterSweep(
    val lowPass: Boolean,
    private val strength: Double = 1.0,
    val fullWindow: Boolean = false
) {
    LowPass(true),
    LowPassFullOut(true, 1.0, fullWindow = true),
    HighPass(false),
    HighPassHalf(false, 0.5),
    HighPassGentle(false, 0.60);

    val usesPivot get() = !fullWindow

    fun activeRange(pivot: Double, outgoing: Boolean): ClosedFloatingPointRange<Double> {
        if (fullWindow) return 0.0..1.0
        val center = pivot.coerceIn(0.05, 0.95)
        return if (outgoing) center..1.0 else 0.0..center
    }

    fun cutoff(phase: Double, pivot: Double, outgoing: Boolean): Double {
        if (this == LowPassFullOut) {
            val open = 1.0 - smoothstep(phase)
            return Plan.HOST_LPF_FULL_MIN_HZ * (Plan.HOST_LPF_MAX_HZ / Plan.HOST_LPF_FULL_MIN_HZ).pow(open)
        }
        val center = pivot.coerceIn(0.05, 0.95)
        val open = (if (outgoing) (1.0 - phase) / (1.0 - center) else phase / center).coerceIn(0.0, 1.0)
        if (lowPass) {
            return Plan.HOST_LPF_MIN_HZ * (Plan.HOST_LPF_MAX_HZ / Plan.HOST_LPF_MIN_HZ).pow(open)
        }
        return Plan.AUDITION_HPF_MIN_HZ * (Plan.AUDITION_HPF_MAX_HZ / Plan.AUDITION_HPF_MIN_HZ).pow((1.0 - open) * strength)
    }

    fun strengthAt(cutoffHz: Double): Double {
        val relative = if (lowPass) ln(Plan.HOST_LPF_MAX_HZ / cutoffHz) / ln(Plan.HOST_LPF_MAX_HZ / Plan.HOST_LPF_MIN_HZ)
            else ln(cutoffHz / Plan.AUDITION_HPF_MIN_HZ) / ln(Plan.AUDITION_HPF_MAX_HZ / Plan.AUDITION_HPF_MIN_HZ)
        return relative.coerceIn(0.0, 1.0)
    }
}

// Smooth rational phase bias that maps pivot -> 0.5 without a kink and stays identity at 0.5.
internal fun skewPhase(phase: Double, pivot: Double): Double {
    val t = phase.coerceIn(0.0, 1.0)
    val center = pivot.coerceIn(0.05, 0.95)
    val numerator = t * (1.0 - center)
    return numerator / (numerator + (1.0 - t) * center)
}

// The skew puts equal deck power at the chosen handoff without a kink at that point.
internal fun incomingMixPower(phase: Double, pivot: Double, focused: Boolean): Double {
    val skewed = skewPhase(phase, pivot)
    return smoothstep(if (focused) (skewed - 0.22) / 0.56 else skewed)
}

private fun smoothstep(u: Double): Double {
    val t = u.coerceIn(0.0, 1.0)
    return t * t * (3.0 - 2.0 * t)
}

internal data class TransitionWindow(
    val startMs: Long,
    val entryMs: Long,
    val durationMs: Long,
    val leadMs: Long,
    val nominalMs: Long
) {
    val phaseStart get() = leadMs.toDouble() / nominalMs
    val phaseEnd get() = (leadMs + durationMs).toDouble() / nominalMs
    val previewBeforeMs get() = min(startMs, leadMs + 3000L)
    val previewOrigin get() = (previewBeforeMs - leadMs) / 1000.0

    fun phase(u: Double) = phaseStart + u * (phaseEnd - phaseStart)

    fun eqKnots(plan: Plan, deck: Int, band: EqBand = EqBand.Low): List<Pair<Double, Double>> {
        val envelope = plan.eqEnvelope(deck, band) ?: return emptyList()
        val span = phaseEnd - phaseStart
        val positions = (0..24).mapTo(sortedSetOf()) { it / 24.0 }
        // A swap can be narrower than one of the regular sampling intervals.
        for (step in 0..12) {
            val phase = envelope.start + (envelope.end - envelope.start) * step / 12.0
            val u = (phase - phaseStart) / span
            if (u in 0.0..1.0) positions += u
        }
        return buildList {
            add(0.0 to (band.cutDb * envelope.attenuationAt(phaseStart)))
            for (u in positions) {
                if (u - last().first >= 1e-5 && u <= 1.0 - 1e-5) {
                    add(u to (band.cutDb * envelope.attenuationAt(phase(u))))
                }
            }
            add(1.0 to (band.cutDb * envelope.attenuationAt(phaseEnd)))
        }
    }

    fun filterKnots(plan: Plan, deck: Int): List<Pair<Double, Double>> {
        val sweep = plan.filterSweep(deck) ?: return emptyList()
        val steps = if (sweep.fullWindow) 20 else 16
        val positions = (0..steps).mapTo(sortedSetOf<Double>()) { it / steps.toDouble() }
        if (sweep.usesPivot) {
            val pivot = (plan.pivot - phaseStart) / (phaseEnd - phaseStart)
            if (pivot > 0.0 && pivot < 1.0) positions.add(pivot)
        }
        return positions.map { u -> u to sweep.cutoff(phase(u), plan.pivot, outgoing = deck == 0) }
    }

    fun echoWetKnots(): List<Pair<Double, Double>> = (0..16).map { step ->
        val u = step / 16.0
        val progress = phase(u)
        val rise = ((progress - 0.55) / 0.20).coerceIn(0.0, 1.0)
        // Pisces unloads the outgoing echo at the end of the transition.
        val fade = ((1.0 - progress) / 0.08).coerceIn(0.0, 1.0)
        u to (rise * fade * Plan.HOST_ECHO_MAX_WET)
    }

    val reverbCutStart get() = 1.0 - min(8.0 / durationMs, 0.04)

    fun effectKnots(effect: TransitionEffect): List<Pair<Double, Double>> {
        if (effect.isEcho) return echoWetKnots()
        if (!effect.reverb) return listOf(0.0 to 0.0, 1.0 to 0.0)
        val positions = sortedSetOf(0.0, 1.0)
        val middle = (0.5 - phaseStart) / (phaseEnd - phaseStart)
        if (middle in 0.0..1.0) positions += middle
        if (effect == TransitionEffect.ReverbEndCut) positions += reverbCutStart
        return positions.map { u -> u to reverbWet(effect, u) }
    }

    fun reverbWet(effect: TransitionEffect, u: Double): Double {
        val wet = effect.reverbWet(phase(u))
        if (effect != TransitionEffect.ReverbEndCut || u <= reverbCutStart) return wet
        return wet * ((1.0 - u) / (1.0 - reverbCutStart)).coerceIn(0.0, 1.0)
    }

    /** Sample gain knots densely around sharp cuts/edges while keeping strictly increasing progress in [0, 1]. */
    fun gains(plan: Plan): List<Triple<Double, Double, Double>> {
        val span = phaseEnd - phaseStart
        // Place the volume handoff at the requested phase when possible, inside the audible overlap.
        val pivot = ((plan.pivot - phaseStart) / span).coerceIn(0.05, 0.95)
        val cutWidth = (20.0 / durationMs).coerceIn(1e-4, 0.10)
        val startEdge = if (plan.volume == "full-overlap") (15.0 / durationMs).coerceIn(1e-4, 0.08)
            else minOf(0.04 / span, 0.25)
        val endEdge = if (plan.volume == "full-overlap") (25.0 / durationMs).coerceIn(1e-4, 0.08) else startEdge
        val endEdgeStart = 1.0 - endEdge
        val cornerHalfWidth = min(0.08, 0.35 * min(pivot, 1.0 - pivot))

        // Dynamic thresholds for fade-fast-out: exact (0.50, 0.75) at pivot = 0.5, smoothly shifting with pivot.
        val earlyFadeEnd = pivot.coerceIn(0.15, 0.80)
        val quickReleaseStart = (earlyFadeEnd + 0.25 * (2.0 - earlyFadeEnd / 0.5).coerceIn(0.4, 1.4))
            .coerceIn(earlyFadeEnd + 0.08, 0.92)

        // Parameters for duck-bed (accompaniment bed under outgoing vocal, then clean handoff).
        val bedPivot = pivot.coerceIn(0.12, 0.88)
        val bedLevel = 0.48
        val bedHalfWidth = min(0.10, 0.45 * min(bedPivot, 1.0 - bedPivot)).coerceAtLeast(0.03)
        val bedRiseEnd = minOf(0.22, bedPivot * 0.65, (bedPivot - bedHalfWidth).coerceAtLeast(0.02))
        val bedDropEnd = min(1.0, bedPivot + 2.2 * bedHalfWidth)

        // Parameters for dip-cut (brief pre-drop breath dip, then punchy swap).
        val dipPivot = pivot.coerceIn(0.15, 0.90)
        val beatU = (60.0 / plan.bpmA / (durationMs / 1000.0)).coerceIn(0.04, 0.22)
        val dipCutW = (22.0 / durationMs).coerceIn(1e-4, 0.06)
        val dipCutStart = (dipPivot - dipCutW * 0.5).coerceIn(0.05, 0.94)
        val dipCutEnd = (dipPivot + dipCutW * 0.5).coerceIn(dipCutStart + 1e-4, 0.99)
        val dipStart = (dipPivot - 0.85 * beatU).coerceIn(0.02, (dipCutStart - 0.02).coerceAtLeast(0.02))

        val knots = (0..48).mapTo(sortedSetOf<Double>()) { it / 48.0 }
        fun densify(first: Double, last: Double) {
            for (i in 0..8) knots += first + (last - first) * i / 8.0
        }
        when (plan.volume) {
            "mid-cut" -> densify(pivot - cutWidth / 2.0, pivot + cutWidth / 2.0)
            "smooth", "mix-power", "mix-handoff", "slow-melt" -> knots += pivot
            "overlap" -> densify(pivot - cornerHalfWidth, pivot + cornerHalfWidth)
            "full-overlap" -> {
                densify(0.0, startEdge)
                densify(endEdgeStart, 1.0)
            }
            "fade-cut" -> {
                densify(pivot - cornerHalfWidth, pivot + cornerHalfWidth)
                densify(endEdgeStart, 1.0)
            }
            "cut-fade" -> {
                densify(pivot - cornerHalfWidth, pivot + cornerHalfWidth)
                densify(0.0, startEdge)
            }
            "fade-fast-out" -> {
                densify(0.0, earlyFadeEnd)
                densify(quickReleaseStart, 1.0)
            }
            "duck-bed" -> {
                densify(0.0, bedRiseEnd)
                densify(bedPivot - bedHalfWidth, bedDropEnd)
            }
            "dip-cut" -> {
                densify(dipStart, dipCutStart)
                densify(dipCutStart, dipCutEnd)
            }
        }
        val applyOverlapHeadroom = plan.volume in listOf("full-overlap", "overlap", "fade-cut", "cut-fade", "fade-fast-out")
        val result = mutableListOf(Triple(0.0, 1.0, 0.0))
        for (u in knots) {
            if (u - result.last().first < 1e-5 || u > 1.0 - 1e-5) continue
            val (rawA, rawB) = when (plan.volume) {
                "linear" -> (1.0 - u) to u
                "mix-power", "mix-handoff" -> {
                    val incoming = incomingMixPower(u, pivot, plan.volume == "mix-handoff")
                    sqrt(1.0 - incoming) to sqrt(incoming)
                }
                "full-overlap" -> (1.0 - cosineEase((u - endEdgeStart) / endEdge)) to cosineEase(u / startEdge)
                "fade-cut" -> (1.0 - cosineEase((u - endEdgeStart) / endEdge)) to smoothRampUp(u, pivot, cornerHalfWidth)
                "cut-fade" -> smoothRampDown(u, pivot, cornerHalfWidth) to sin(PI / 2.0 * min(1.0, u / startEdge))
                "fade-fast-out" -> (1.0 - cosineEase((u - quickReleaseStart) / (1.0 - quickReleaseStart))) to
                    cosineEase(u / earlyFadeEnd)
                "overlap" -> smoothRampDown(u, pivot, cornerHalfWidth) to smoothRampUp(u, pivot, cornerHalfWidth)
                "mid-cut" -> {
                    val b = smoothstep((u - pivot) / cutWidth + 0.5)
                    (1.0 - b) to b
                }
                "duck-bed" -> {
                    val handoffStart = bedPivot - bedHalfWidth
                    val handoffEnd = bedPivot + bedHalfWidth
                    val gainA = when {
                        u <= handoffStart -> 1.0 - 0.06 * smoothstep(u / handoffStart)
                        u < bedDropEnd -> 0.94 * (1.0 - smoothstep((u - handoffStart) / (bedDropEnd - handoffStart)))
                        else -> 0.0
                    }
                    val gainB = when {
                        u <= bedRiseEnd -> bedLevel * cosineEase(u / bedRiseEnd)
                        u < handoffStart -> bedLevel
                        u <= handoffEnd -> bedLevel + (1.0 - bedLevel) * smoothstep((u - handoffStart) / (2.0 * bedHalfWidth))
                        else -> 1.0
                    }
                    gainA to gainB
                }
                "dip-cut" -> {
                    val gainA = when {
                        u <= dipStart -> 1.0
                        u < dipCutStart -> 1.0 - 0.42 * cosineEase((u - dipStart) / (dipCutStart - dipStart))
                        u <= dipCutEnd -> 0.58 * (1.0 - smoothstep((u - dipCutStart) / (dipCutEnd - dipCutStart)))
                        else -> 0.0
                    }
                    val gainB = when {
                        u <= dipStart -> 0.0
                        u < dipCutStart -> 0.15 * smoothstep((u - dipStart) / (dipCutStart - dipStart))
                        u <= dipCutEnd -> 0.15 + 0.85 * smoothstep((u - dipCutStart) / (dipCutEnd - dipCutStart))
                        else -> 1.0
                    }
                    gainA to gainB
                }
                "slow-melt" -> {
                    val s = skewPhase(u, pivot)
                    val b = smoothstep(s).pow(1.65)
                    val a = smoothstep(1.0 - s).pow(0.78)
                    val energy = hypot(a, b)
                    val scale = if (energy > 1.04) 1.04 / energy else 1.0
                    (a * scale) to (b * scale)
                }
                else -> {
                    val angle = smoothstep(skewPhase(u, pivot)) * PI / 2.0
                    cos(angle).pow(1.25) to sin(angle).pow(1.25)
                }
            }
            val (a, b) = if (applyOverlapHeadroom) {
                val headroom = 1.0 - 0.12 * (rawA * rawB)
                (rawA * headroom) to (rawB * headroom)
            } else {
                rawA to rawB
            }
            result += Triple(u, a.coerceIn(0.0, 1.0), b.coerceIn(0.0, 1.0))
        }
        result += Triple(1.0, 0.0, 1.0)
        return result
    }

    private fun cosineEase(u: Double) = 0.5 - 0.5 * cos(PI * u.coerceIn(0.0, 1.0))

    // C1-continuous quadratic fillet smoothing the slope kink of min(1.0, u / corner).
    private fun smoothRampUp(u: Double, corner: Double, halfWidth: Double): Double {
        val clamped = u.coerceIn(0.0, 1.0)
        if (clamped <= corner - halfWidth) return (clamped / corner).coerceIn(0.0, 1.0)
        if (clamped >= corner + halfWidth) return 1.0
        val s = (clamped - (corner - halfWidth)) / (2.0 * halfWidth)
        return (1.0 - (halfWidth / corner) * (1.0 - s) * (1.0 - s)).coerceIn(0.0, 1.0)
    }

    private fun smoothRampDown(u: Double, corner: Double, halfWidth: Double): Double =
        smoothRampUp(1.0 - u, 1.0 - corner, halfWidth)

    fun json(plan: Plan) = buildJsonObject {
        put("startMs", startMs)
        put("entryMs", entryMs)
        put("durationMs", durationMs)
        put("beforeMs", previewBeforeMs)
        put("phaseStart", phaseStart)
        put("phaseEnd", phaseEnd)
        putJsonArray("gains") {
            for ((u, a, b) in gains(plan)) addJsonArray { add(u); add(a); add(b) }
        }
    }
}

internal data class Plan(
    val cueA: Double,
    val cueB: Double,
    val bpmA: Double,
    val bpmB: Double,
    val bars: Int,
    val volume: String,
    val bass: Boolean,
    val swap: Double,
    val filter: String = "none",
    val effect: TransitionEffect = TransitionEffect.None,
    val eq: String = if (bass) "bass-swap" else "none",
    val snap: Boolean = false,
    val useHost: Boolean = false
) {
    val duration get() = bars * 240.0 / bpmA
    val pivot get() = swap
    val noMix get() = volume == "off"
    val usesSwap: Boolean
        get() = !useHost && !noMix && (
            eq in listOf("bass-swap", "fast-bass-cut", "bass-cut-fast", "bass-cut-long", "bass-blend", "bass-gap", "three-band") ||
                volume in listOf(
                    "smooth", "overlap", "mid-cut", "fade-cut", "cut-fade", "fade-fast-out",
                    "mix-power", "mix-handoff", "duck-bed", "dip-cut", "slow-melt"
                ) ||
                filterSweep(0)?.usesPivot == true ||
                filterSweep(1)?.usesPivot == true
            )
    val previewOnlyEq get() = eq == "three-band"
    val noiseTail get() = filter == "noise-out"
    val echo get() = effect.isEcho
    fun hasPreviewOnlyEffects(liveHighPass: Boolean = false): Boolean = effect.reverb || previewOnlyEq || noiseTail ||
        (!liveHighPass && (filterSweep(0)?.lowPass == false || filterSweep(1)?.lowPass == false))
    val eqCenter get() = when (eq) {
        "bass-swap-start" -> 0.02
        "bass-swap-end" -> 0.98
        else -> swap
    }

    fun eqEnvelope(deck: Int, band: EqBand = EqBand.Low): EqEnvelope? {
        val outgoing = deck == 0
        if (previewOnlyEq) {
            val (start, end) = when (band) {
                EqBand.Low -> eqCenter - 0.125 / (4 * bars) to eqCenter + 0.125 / (4 * bars)
                EqBand.Mid -> 0.0 to 1.0
                EqBand.High -> 0.08 to 0.92
            }
            return if (outgoing) EqEnvelope(start, end, 0.0, 1.0) else EqEnvelope(start, end, 1.0, 0.0)
        }
        if (band != EqBand.Low) return null
        return when (eq) {
            "bass-swap-start", "bass-swap", "bass-swap-end", "fast-bass-cut" -> {
                val widthInBeats = if (eq == "fast-bass-cut") 0.125 else 0.25
                val halfWidth = (widthInBeats / (4 * bars)).coerceAtLeast(1e-4) / 2.0
                val start = eqCenter - halfWidth
                val end = eqCenter + halfWidth
                if (outgoing) EqEnvelope(start, end, 0.0, 1.0) else EqEnvelope(start, end, 1.0, 0.0)
            }
            "bass-cut-fast" -> if (outgoing) {
                val halfWidth = 0.125 / (4 * bars) / 2.0
                EqEnvelope(eqCenter - halfWidth, eqCenter + halfWidth, 0.0, 1.0)
            } else EqEnvelope(0.0, (swap - 0.05).coerceAtLeast(0.08), 1.0, 0.0)
            "bass-cut-long" -> if (outgoing) {
                val center = swap.coerceIn(0.05, 0.95)
                EqEnvelope((center - 0.2).coerceAtLeast(0.0), (center + 0.2).coerceAtMost(1.0), 0.0, 1.0)
            } else EqEnvelope(0.0, (swap - 0.05).coerceAtLeast(0.08), 1.0, 0.0)
            "bass-fade-start" -> if (outgoing) EqEnvelope(0.0, 0.50, 0.0, 1.0) else EqEnvelope(0.0, 0.35, 1.0, 0.0)
            "bass-fade-out" -> if (outgoing) EqEnvelope(0.0, 1.0, 0.0, 1.0) else EqEnvelope(0.0, 0.45, 1.0, 0.0)
            "bass-blend" -> {
                val center = swap.coerceIn(0.08, 0.92)
                if (outgoing) {
                    EqEnvelope((center - 0.20).coerceAtLeast(0.0), (center + 0.12).coerceAtMost(1.0), 0.0, 1.0)
                } else {
                    EqEnvelope((center - 0.12).coerceAtLeast(0.0), (center + 0.20).coerceAtMost(1.0), 1.0, 0.0)
                }
            }
            "bass-gap" -> {
                val center = swap.coerceIn(0.12, 0.92)
                val beatPhase = (1.0 / (4.0 * bars)).coerceIn(0.03, 0.25)
                val outCenter = (center - beatPhase).coerceAtLeast(0.03)
                val half = (0.125 / (4.0 * bars)).coerceAtLeast(1e-4)
                if (outgoing) {
                    val start = (outCenter - half).coerceAtLeast(0.0)
                    val end = (outCenter + half).coerceAtMost(center).coerceAtLeast(start + 1e-4)
                    EqEnvelope(start, end, 0.0, 1.0)
                } else {
                    val start = (center - half).coerceAtLeast(0.0)
                    val end = (center + half).coerceAtMost(1.0).coerceAtLeast(start + 1e-4)
                    EqEnvelope(start, end, 1.0, 0.0)
                }
            }
            else -> null
        }
    }

    fun filterSweep(deck: Int): FilterSweep? = when (filter) {
        "both-low" -> FilterSweep.LowPass
        "both-high" -> FilterSweep.HighPass
        "low-out" -> if (deck == 0) FilterSweep.LowPass else null
        "low-out-full" -> if (deck == 0) FilterSweep.LowPassFullOut else null
        "low-in" -> if (deck == 1) FilterSweep.LowPass else null
        "high-out" -> if (deck == 0) FilterSweep.HighPass else null
        "high-in" -> if (deck == 1) FilterSweep.HighPass else null
        "high-in-gentle" -> if (deck == 1) FilterSweep.HighPassGentle else null
        "high-out-low-in" -> if (deck == 0) FilterSweep.HighPass else FilterSweep.LowPass
        "low-out-high-in" -> if (deck == 0) FilterSweep.LowPass else FilterSweep.HighPass
        "high-out-half" -> if (deck == 0) FilterSweep.HighPassHalf else null
        else -> null
    }

    fun valid() = listOf(cueA, cueB, bpmA, bpmB, swap).all { it.isFinite() } &&
        cueA >= 0.0 && bpmA in 30.0..300.0 && bpmB in 30.0..300.0 &&
        bars in listOf(1, 2, 4, 8, 12, 16) && (volume in volumes || noMix) && eq in eqs && filter in filters &&
        swap in .05.. .95

    fun window(lengthA: Long, lengthB: Long): TransitionWindow? {
        if (useHost || noMix || !valid()) return null
        val nominal = (duration * 1000.0).roundToLong()
        val entry = (cueB * 1000.0).roundToLong()
        if (entry <= -nominal) return null
        val lead = max(0L, -entry)
        val start = (cueA * 1000.0).roundToLong() + lead
        if (start !in 0 until lengthA) return null
        val effectiveEntry = max(0L, entry)
        val available = minOf(nominal - lead, lengthA - start, lengthB - effectiveEntry)
        if (available < MIN_OVERLAP_MS) return null
        return TransitionWindow(start, effectiveEntry, available, lead, nominal)
    }

    fun cueBounds(deck: Int, lengthA: Long, lengthB: Long): ClosedFloatingPointRange<Double> {
        if (deck == 0) {
            val lead = (-(cueB * 1000.0).roundToLong()).coerceAtLeast(0L)
            return 0.0..((lengthA - lead - MIN_OVERLAP_MS).coerceAtLeast(0L) / 1000.0)
        }
        val nominal = (duration * 1000.0).roundToLong()
        val remainingA = lengthA - (cueA * 1000.0).roundToLong()
        val lead = (minOf(nominal, remainingA) - MIN_OVERLAP_MS).coerceAtLeast(0L)
        return (-lead / 1000.0)..((lengthB - MIN_OVERLAP_MS).coerceAtLeast(0L) / 1000.0)
    }

    fun withBars(newBars: Int, lengthA: Long, lengthB: Long): Plan {
        val latestA = (lengthA - MIN_OVERLAP_MS).coerceAtLeast(0L) / 1000.0
        val adjusted = copy(bars = newBars, cueA = cueA.coerceIn(0.0, latestA))
        return adjusted.copy(cueB = cueB.coerceIn(adjusted.cueBounds(1, lengthA, lengthB)))
    }

    fun json() = buildJsonObject {
        put("cueA", cueA); put("cueB", cueB); put("bpmA", bpmA); put("bpmB", bpmB)
        put("bars", bars); put("volume", volume); put("bass", eq != "none"); put("eq", eq)
        put("swap", swap); put("sync", false); put("filter", filter); put("echo", echo); put("effect", effect.id)
        put("snap", snap); put("useHost", useHost)
    }

    data class Preset(
        val id: String,
        val label: String,
        val volume: String,
        val eq: String,
        val filter: String,
        val effect: TransitionEffect = TransitionEffect.None,
        val swap: Double = 0.5
    ) {
        fun matches(p: Plan): Boolean =
            !p.useHost && p.volume == volume && p.eq == eq && p.filter == filter && p.effect == effect &&
                (!p.usesSwap || abs(p.swap - swap) < 0.01)

        fun apply(p: Plan): Plan = p.copy(
            volume = volume,
            eq = eq,
            bass = eq != "none",
            filter = filter,
            effect = effect,
            swap = swap,
            useHost = false
        )
    }

    companion object {
        const val MIN_OVERLAP_MS = 200L
        const val HOST_BASS_CUT_DB = -15.0
        const val HOST_LPF_MIN_HZ = 400.0
        const val HOST_LPF_FULL_MIN_HZ = 520.0
        const val HOST_LPF_MAX_HZ = 18000.0
        const val AUDITION_HPF_MIN_HZ = 25.0
        const val AUDITION_HPF_MAX_HZ = 1800.0
        const val HOST_ECHO_FEEDBACK = 0.42
        const val HOST_ECHO_QUARTER_FEEDBACK = 0.38
        const val HOST_ECHO_MAX_WET = 0.38

        // With the midpoint aligned, allow at most a quarter beat of drift towards either edge.
        fun canAlign(bpmA: Double, bpmB: Double, bars: Int): Boolean =
            bars * 2.0 * abs(bpmB - bpmA) / bpmA <= 0.25

        fun noiseGain(phase: Double): Double {
            if (phase <= 0.55 || phase >= 1.0) return 0.0
            return 0.024 * sin(PI * (phase - 0.55) / 0.45).pow(2)
        }

        val filters = linkedMapOf(
            "none" to "无",
            "low-out" to "低通切出",
            "low-out-full" to "全程远景淡出",
            "low-in" to "低通切入",
            "both-low" to "双轨低通",
            "high-out" to "高通切出（仅试听）",
            "high-in" to "高通切入（仅试听）",
            "high-in-gentle" to "温和净低切入（仅试听）",
            "both-high" to "双轨高通（仅试听）",
            "high-out-low-in" to "低通切入、高通切出（高通仅试听）",
            "low-out-high-in" to "高通切入、低通切出（高通仅试听）",
            "high-out-half" to "半幅高通淡出（仅试听）",
            "noise-out" to "噪音末尾淡出（仅试听）"
        )
        private val nativeHighPassFilters = filters.mapValues { (id, label) ->
            if (id == "noise-out") label else label.substringBefore("（")
        }

        fun filterOptions(liveHighPass: Boolean): Map<String, String> = if (liveHighPass) nativeHighPassFilters else filters

        val eqs = linkedMapOf(
            "none" to "无 EQ",
            "bass-swap-start" to "开头换低音",
            "bass-swap" to "中间换低音",
            "bass-swap-end" to "末尾换低音",
            "bass-blend" to "平滑交叉换低音",
            "bass-gap" to "低音留白冲击",
            "fast-bass-cut" to "快速低音交接",
            "bass-cut-fast" to "快速低音切出",
            "bass-cut-long" to "长低音切出",
            "bass-fade-start" to "开始淡出",
            "bass-fade-out" to "低音淡出",
            "three-band" to "三频段淡入淡出（仅试听）"
        )
        val volumes = linkedMapOf(
            "smooth" to "流畅",
            "mix-power" to "等功率淡化",
            "mix-handoff" to "集中交接",
            "full-overlap" to "重叠",
            "overlap" to "淡入淡出",
            "fade-cut" to "淡入切出",
            "cut-fade" to "切入淡出",
            "mid-cut" to "瞬切",
            "linear" to "线性",
            "fade-fast-out" to "淡入快出",
            "duck-bed" to "伴奏铺垫",
            "dip-cut" to "呼吸蓄力切",
            "slow-melt" to "慢渗柔交"
        )
        val presets = listOf(
            Preset("fade", "淡化", "smooth", "bass-swap", "none"),
            Preset("rise", "上升", "cut-fade", "bass-swap-start", "low-in"),
            Preset("mix", "混音", "full-overlap", "bass-swap", "none"),
            Preset("swell", "起伏", "full-overlap", "bass-swap", "both-low"),
            Preset("blend", "融入", "overlap", "bass-swap", "low-out"),
            Preset("cut", "瞬切", "mid-cut", "none", "none"),
            Preset("melt", "渐融", "smooth", "bass-fade-out", "both-low"),
            Preset("surge", "涌升", "fade-fast-out", "bass-cut-fast", "low-out", swap = 0.70),
            Preset("linger", "余韵", "smooth", "bass-swap", "none", TransitionEffect.LegacyEcho),
            Preset("vocal", "护航", "duck-bed", "bass-blend", "high-in-gentle", swap = 0.55),
            Preset("drop", "蓄力", "dip-cut", "bass-gap", "none", swap = 0.50),
            Preset("distant", "远景", "slow-melt", "bass-blend", "low-out-full", swap = 0.50),
            Preset("off", "无过渡效果", "off", "none", "none")
        )

        fun read(o: JsonObject): Plan {
            fun n(k: String) = o.getValue(k).jsonPrimitive.double
            val bassFlag = o["bass"]?.jsonPrimitive?.boolean ?: true
            val eqMode = o["eq"]?.jsonPrimitive?.content?.takeIf { it in eqs }
                ?: if (bassFlag) "bass-swap" else "none"
            val volMode = o.getValue("volume").jsonPrimitive.content.takeIf { it in volumes || it == "off" } ?: "smooth"
            val filtMode = o["filter"]?.jsonPrimitive?.content?.takeIf { it in filters } ?: "none"
            val effectId = o["effect"]?.jsonPrimitive?.content
            val effect = TransitionEffect.entries.firstOrNull { it.id == effectId }
                ?: if (o["echo"]?.jsonPrimitive?.boolean == true) TransitionEffect.LegacyEcho else TransitionEffect.None
            return Plan(
                cueA = n("cueA"),
                cueB = n("cueB"),
                bpmA = n("bpmA"),
                bpmB = n("bpmB"),
                bars = o.getValue("bars").jsonPrimitive.int,
                volume = volMode,
                bass = eqMode != "none",
                swap = n("swap"),
                filter = filtMode,
                effect = effect,
                eq = eqMode,
                snap = o["snap"]?.jsonPrimitive?.boolean ?: (o["sync"]?.jsonPrimitive?.boolean ?: false),
                useHost = o["useHost"]?.jsonPrimitive?.boolean ?: false
            )
        }
    }
}

internal fun pairKey(a: String, b: String) = "${a.length}:$a$b"

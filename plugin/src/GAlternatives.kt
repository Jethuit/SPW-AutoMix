package automix

import kotlin.math.abs
import kotlin.math.sqrt

/** Collect complete G windows for the AI mode, then find distinct musical passages. */
internal class GAlternatives(private val lengthA: Long, private val lengthB: Long) {
    private data class Option(val cost: Double, val plan: Plan)
    private val bestByRegion = mutableMapOf<Pair<Int, Int>, Option>()
    private val Plan.exit get() = cueA + sourceOffset(pivot, true)
    private val Plan.entry get() = cueB + sourceOffset(pivot, false)

    /** Check the playable window before it can win either the search or its region. */
    fun offer(cost: Double, plan: Plan): Boolean {
        if (!plan.fits(lengthA, lengthB)) return false
        val region = (plan.exit / 3).toInt() to (plan.entry / 3).toInt()
        val prior = bestByRegion[region]
        if (prior == null || cost < prior.cost) bestByRegion[region] = Option(cost, plan)
        return true
    }

    fun select(
        original: Plan, a: DspMixFeatures?, b: DspMixFeatures?
    ): List<Plan> {
        if (!original.fits(lengthA, lengthB)) return emptyList()
        val selected = mutableListOf(original)
        val best = bestByRegion.values.minOfOrNull { it.cost } ?: return selected
        // A very different passage is of little use if G already detected a poor match.
        val options = bestByRegion.values.filter { it.cost <= best + 0.12 }
        val signatures = mutableMapOf<Plan, DoubleArray>()
        fun signature(plan: Plan) = signatures.getOrPut(plan) {
            fun describe(features: DspMixFeatures?, from: Double) =
                DoubleArray(DspMixFeatures.WIDTH) { features?.featureMean(it, from, from + 4.0) ?: 0.0 }
            describe(a, plan.exit - 4.0) + describe(b, plan.entry)
        }
        fun difference(left: Plan, right: Plan): Double {
            val exitGap = abs(left.exit - right.exit)
            val entryGap = abs(left.entry - right.entry)
            if (maxOf(exitGap, entryGap) < 5.0) return 0.0
            val x = signature(left)
            val y = signature(right)
            val change = sqrt(x.indices.sumOf { (x[it] - y[it]) * (x[it] - y[it]) })
            val spacing = (minOf(exitGap, 10.0) + minOf(entryGap, 10.0)) / 20.0
            return 0.6 * change.coerceAtMost(1.0) + 0.4 * spacing
        }
        while (selected.size < 3) {
            checkDspInterrupted()
            val next = options.mapNotNull { option ->
                val distinct = selected.minOf { difference(it, option.plan) }
                if (distinct < 0.30) null else option.plan to (distinct - 3 * (option.cost - best))
            }.maxByOrNull { it.second } ?: break
            selected.add(next.first)
        }
        return selected
    }
}

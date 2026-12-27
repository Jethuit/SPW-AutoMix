package automix

import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/** Both JVMs read the same 7 s WAVs produced by checkAuditionLoudness. */
internal class FusionFixture(private val root: Path) {
    private val beats = DoubleArray(28) { it * .25 }
    private val a = DspProfile(7.0, 240.0, .95, beats, doubleArrayOf(), null, null, -12.0,
        DoubleArray(4) { -12.0 }, DoubleArray(7), .0, .0)
    private val b = a.copy(downbeats = doubleArrayOf(1.001))
    private val passage = listOf(MusicCell(.0, 7.0, .0, .0, .1, .95, .0, .0))
    private val out = StructurePlanning.Deck(a, null, passage)
    private val into = StructurePlanning.Deck(b, null, passage)

    fun renderer() = RenderedMixScorer(root.resolve("loud.wav").toString(), root.resolve("inverted.wav").toString(), 7.0)

    fun generate(scorer: FinalMixScorer?) =
        StructurePlanning.generate(a, b, null, null, passage, passage, 7000, 7000, PreviewGains(), scorer)

    fun trimmed(plan: Plan) = out.levels.programBetween(plan.cueA + plan.duration, out.end) +
        into.levels.programBetween(into.start, plan.cueB)

    // Isolate the shortlist from timing discovery. All nearby entries are whole
    // cycles of 440 Hz, while the later entry breaks the phase cancellation.
    fun crowded(scorer: FinalMixScorer): List<FusionCandidate> {
        val search = AdaptiveMixSearch(out, into, PreviewGains())
        for (entry in listOf(.0, .025, .05, .075, .1, 1.001)) {
            // The constructor gained a tempo map in 1.1.1. Both versions read saved plans.
            val plan = Plan.read(buildJsonObject {
                put("cueA", 3.0)
                put("cueB", entry)
                put("bpmA", 240.0)
                put("bpmB", 240.0)
                put("bars", 4)
                put("volume", "smooth")
                put("bass", false)
                put("swap", .5)
            })
            search.evaluate(StructurePlanning.Timing(StructurePlanning.Style.Melody, plan,
                checkNotNull(plan.window(7000, 7000)), .09 * entry))
        }
        return search.finish(scorer)
    }

    // At 240 BPM the first four entries are exactly one beat apart. Each
    // preserves cancellation. The next phrase is offset by 1 ms from two bars.
    fun consecutiveBeats(scorer: FinalMixScorer): List<FusionCandidate> {
        val entries = doubleArrayOf(.0, .25, .5, .75, 2.001)
        val features = DspMixFeatures(entries, FloatArray(entries.size * DspMixFeatures.WIDTH),
            FloatArray(entries.size), FloatArray(entries.size), .0, 7.0,
            phraseBoundaries = floatArrayOf(.9f, .5f, .5f, .5f, .95f))
        return StructurePlanning.generate(a, a, null, features, passage, passage, 7000, 7000, PreviewGains(), scorer)
    }
}

private class Capture(private val renderer: RenderedMixScorer) : FinalMixScorer {
    val plans = linkedSetOf<Plan>()
    override fun prepare(windows: List<TransitionWindow>) = renderer.prepare(windows)
    override fun cost(plan: Plan, window: TransitionWindow, gains: PreviewGains): Double {
        check(plans.add(plan) && plans.size <= 25)
        return renderer.cost(plan, window, gains)
    }
}

private data class Run(val elapsedMs: Long, val rendered: List<Plan>, val displayed: List<Plan>) {
    fun save(file: Path) {
        val header = listOf(elapsedMs.toString(), rendered.size.toString())
        Files.write(file, header + (rendered + displayed).map { it.json().toString() })
    }

    companion object {
        fun read(file: Path): Run {
            val lines = Files.readAllLines(file)
            val plans = lines.drop(2).map { Plan.read(Json.parseToJsonElement(it).jsonObject) }
            val count = lines[1].toInt()
            return Run(lines[0].toLong(), plans.take(count), plans.drop(count))
        }
    }
}

// Only the current JVM loads this class. The baseline needs no new plugin classes.
private object FusionReport {
    private fun position(plan: Plan): MixPosition {
        val window = checkNotNull(plan.window(7000, 7000))
        return MixPosition.measure(window, plan.pivot, window.gains(plan))
    }

    fun compare(name: String, fixture: FusionFixture, old: Run, current: Run): String {
        val union = (old.rendered + current.rendered).distinct()
        val scorer = fixture.renderer()
        val windows = union.associateWith { checkNotNull(it.window(7000, 7000)) }
        scorer.prepare(windows.values.distinct())
        val costs = windows.mapValues { (plan, window) -> scorer.cost(plan, window, PreviewGains()) }
        check(scorer.rendered == union.size)
        fun positions(run: Run): Int {
            val representatives = mutableListOf<MixPosition>()
            for (point in run.rendered.map(::position).sortedWith(compareBy({ it.a }, { it.b }))) {
                if (representatives.none { it.closeTo(point, .25, .25) }) representatives.add(point)
            }
            return representatives.size
        }
        fun row(version: String, run: Run): String {
            val shown = run.displayed.map(::position)
            val similar = shown.indices.sumOf { i ->
                (0 until i).count { j ->
                    shown[i].closeTo(shown[j], .25, .25) && kotlin.math.abs(shown[i].overlap - shown[j].overlap) < 1.0
                }
            }
            if (run === current) check(similar == 0)
            val first = run.displayed.first()
            return String.format(Locale.ROOT, "%s\t%s\t%d\t%d\t%d\t%d\t%.4f\t%.4f\t%.4f\t%.3f\t%.3f\t%d",
                name, version, positions(run), run.rendered.size, shown.size, similar, costs.getValue(first),
                run.rendered.minOf { costs.getValue(it) }, costs.values.min(), first.cueB, fixture.trimmed(first), run.elapsedMs)
        }
        if (name == "crowded") {
            check(current.displayed.first().cueB == 1.001)
            if (old.rendered.none { it.cueB == 1.001 }) {
                check(positions(current) > positions(old)) { "No extra position: $old -> $current" }
                check(costs.getValue(current.displayed.first()) < costs.getValue(old.displayed.first()))
            } else {
                check(positions(current) >= positions(old))
                check(costs.getValue(current.displayed.first()) <= costs.getValue(old.displayed.first()))
            }
        }
        if (name == "consecutive") {
            check(current.rendered.any { it.cueB == .0 } && current.displayed.first().cueB == 2.001)
            val now = costs.getValue(current.displayed.first())
            val prior = costs.getValue(old.displayed.first())
            if (old.rendered.none { it.cueB == 2.001 }) check(now < prior) else check(now <= prior)
        }
        return row("baseline", old) + "\n" + row("current", current)
    }
}

fun main(args: Array<String>) {
    val root = Path.of(args[0])
    val fixture = FusionFixture(root)
    val reports = mutableListOf("case\tversion\tpositions\trenders\tshown\tsimilar\tfirstRenderCost\tbestRenderCost\tunionBestRenderCost\tentryB_s\ttrim_s\telapsed_ms")
    for (name in listOf("crowded", "full", "consecutive")) {
        val scorer = fixture.renderer()
        val capture = Capture(scorer)
        val start = System.nanoTime()
        val choices = when (name) {
            "crowded" -> fixture.crowded(capture)
            "consecutive" -> fixture.consecutiveBeats(capture)
            else -> fixture.generate(capture)
        }
        val run = Run((System.nanoTime() - start) / 1_000_000, capture.plans.toList(), choices.map { it.plan })
        check(scorer.rendered == run.rendered.size && scorer.rendered > 0)
        val file = root.resolve("$name.baseline")
        if (args.size == 1) run.save(file)
        else reports.add(FusionReport.compare(name, fixture, Run.read(file), run))
    }
    if (args.size == 2) {
        Files.write(Path.of(args[1]), reports)
        reports.forEach(::println)
    }
}

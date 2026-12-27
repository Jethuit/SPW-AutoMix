package automix

import java.io.IOException
import kotlin.math.abs

/** Second pass over the actual limited stereo mix, before WAV quantization. */
internal class RenderedMixScorer(
    private val pathA: String,
    private val pathB: String,
    private val durationB: Double,
    private val onPrepare: () -> Unit = {}
) : FinalMixScorer {
    private var sources = emptyMap<TransitionWindow, DspPreview.Sources>()
    var rendered = 0
        private set

    override fun prepare(windows: List<TransitionWindow>) {
        onPrepare()
        rendered = 0
        sources = try {
            // Split distant cues before decoding. A single union from the intro to
            // a late drop could otherwise allocate several minutes of stereo PCM.
            val groups = mutableListOf<MutableList<TransitionWindow>>()
            for (window in windows) {
                val group = groups.firstOrNull { batch ->
                    val first = batch.first()
                    abs(first.startMs - window.startMs) <= 14000 && abs(first.entryMs - window.entryMs) <= 14000
                }
                if (group == null) groups.add(mutableListOf(window)) else group.add(window)
            }
            buildMap {
                for (group in groups) {
                    checkDspInterrupted()
                    val decoded = DspPreview.Sources(pathA, pathB, durationB, group)
                    if (!decoded.complete || decoded.a.any { !it.isFinite() } || decoded.b.any { !it.isFinite() }) {
                        throw IOException("入围方案的音频不完整或无效")
                    }
                    for (window in group) put(window, decoded)
                }
            }
        } catch (e: IOException) {
            // Never compare a rendered cost with an unpenalized, undecodable candidate.
            AutoMixLog.failure("混音解码失败，整组沿用初筛结果", e)
            emptyMap()
        }
    }

    override fun cost(plan: Plan, window: TransitionWindow, gains: PreviewGains): Double {
        val audio = sources[window] ?: return 0.0
        val mix = DspPreview.mix(audio, plan, window, gains)
        val hit = (plan.pivot - window.phaseStart) / (window.phaseEnd - window.phaseStart)
        val rise = incomingRise(audio, window, hit)
        val cost = measure(mix, hit, rise)
        rendered++
        return cost
    }

    // Only relax the level target if the unprocessed B recording itself gets
    // louder across the handoff and sustains the rise for two successive blocks.
    private fun incomingRise(audio: DspPreview.Sources, window: TransitionWindow, hit: Double): Double {
        if (hit !in .0..1.0) return .0
        val at = (window.entryMs * (DspPreview.RATE / 1000) - audio.startB).toInt() +
            (window.sourceOffset(hit, false) * DspPreview.RATE).toInt()
        val width = DspPreview.RATE / 3
        if (at < width * 2 || at + width * 2 > audio.b.size / 2) return .0
        fun level(start: Int): Double {
            var sum = .0
            for (i in start * 2 until (start + width) * 2) {
                val sample = audio.b[i].toDouble()
                sum += sample * sample
            }
            return MixLoudness.decibels(sum / (width * 2))
        }
        val before = maxOf(level(at - 2 * width), level(at - width))
        val after = minOf(level(at), level(at + width))
        return (after - before - 2.0).coerceIn(.0, 4.0)
    }

    private data class Level(val db: Double, val bassShareDb: Double, val trebleShareDb: Double)

    private fun List<DspPreview.Energy>.level(from: Int, end: Int): Level {
        var frames = 0
        var full = 0.0
        var low = 0.0
        var high = 0.0
        for (i in from until end) {
            val block = this[i]
            frames += block.frames
            full += block.full
            low += block.low
            high += block.high
        }
        val power = full / frames
        // Ignore inaudible bands and avoid unstable ratios near silence.
        fun share(energy: Double) =
            MixLoudness.decibels(energy / full.coerceAtLeast(1e-12)).coerceIn(-24.0, 0.0)
        return Level(MixLoudness.decibels(power).coerceAtLeast(-65.0), share(low), share(high))
    }

    private fun measure(mix: DspPreview.Mix, hit: Double, rise: Double): Double {
        // Keep block boundaries aligned with the start of the overlap. Each
        // 400 ms measurement advances by 100 ms and can straddle either seam.
        val hop = DspPreview.RATE / 10
        val before = minOf(8, mix.before / hop)
        val start = mix.before - before * hop
        val end = mix.before + mix.overlap
        val stop = minOf(mix.frames, end + 8 * hop)
        val meter = DspPreview.BandMeter()
        if (start > 0) meter.measure(mix, maxOf(0, start - hop), start)
        val blocks = (start until stop step hop).map { frame ->
            meter.measure(mix, frame, minOf(stop, frame + hop))
        }
        val after = before + Math.ceilDiv(mix.overlap, hop)
        val width = minOf(4, blocks.size)
        // If a track ends right at the seam, use the nearest audible window.
        val left = blocks.level(0, if (before >= width) before else width)
        val right = blocks.level(minOf(after, blocks.size - width), blocks.size)
        val first = maxOf(0, before - width / 2)
        val last = (after - width / 2).coerceIn(first, blocks.size - width)
        var sum = 0.0
        var worst = 0.0
        var previous = left.db
        for (i in first..last) {
            val level = blocks.level(i, i + width)
            val phase = ((i + width * .5 - before) * hop / mix.overlap).coerceIn(0.0, 1.0)
            fun excess(value: Double, a: Double, b: Double, tolerance: Double): Double {
                val expected = a + (b - a) * phase
                return (abs(value - expected) - tolerance).coerceIn(0.0, 12.0)
            }
            val nearHit = abs(phase - hit) * mix.overlap <= .3 * DspPreview.RATE
            val allowance = if (nearHit && level.db > previous) rise else .0
            val drift = excess(level.db, left.db, right.db, 2.0)
            val jump = (abs(level.db - previous) - 1.5 - allowance).coerceIn(0.0, 8.0)
            previous = level.db
            var penalty = .16 * drift + .14 * jump
            if (minOf(level.db, left.db, right.db) > -55.0) {
                penalty += .06 * excess(level.bassShareDb, left.bassShareDb, right.bassShareDb, 4.0)
                penalty += .04 * excess(level.trebleShareDb, left.trebleShareDb, right.trebleShareDb, 5.0)
            }
            sum += penalty
            worst = maxOf(worst, penalty)
        }
        // A short cancellation should count even in an eight-bar fade. Bound
        // the adjustment so intentional dynamics don't erase the structural score.
        val average = sum / (last - first + 1)
        return (.75 * average + .25 * worst + .12 * mix.limitingDb).coerceAtMost(2.0)
    }
}

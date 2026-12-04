package automix

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.round
import kotlin.math.sqrt

/** Beat This peak picking and local refinement on the original audio timeline. */
internal object DspBeatPostprocessor {
    private const val PEAK_RADIUS = 3
    private const val MIN_VALID_IBI = 0.24
    private const val MAX_VALID_IBI = 1.50
    private const val EDGE_SECONDS = 60.0

    data class Result(
        val bpm: Double,
        val introBpm: Double?,
        val outroBpm: Double?,
        val confidence: Double,
        val beats: DoubleArray,
        val downbeats: DoubleArray
    )

    fun decode(
        beatLogits: FloatArray,
        downbeatLogits: FloatArray,
        duration: Double,
        fps: Double = DspLogMel.FPS,
        firstFrame: Int = 0,
        kickFlux: KickFlux? = null
    ): Result {
        val beatFrames = peaks(beatLogits)
        val downbeatFrames = peaks(downbeatLogits)
        val beats = DoubleArray(beatFrames.size) { index ->
            val time = timeOf(beatFrames[index], beatLogits, fps, firstFrame, duration)
            roundToScale((kickFlux?.snap(time) ?: time).coerceIn(0.0, duration), 1000.0)
        }
        val downbeats = ArrayList<Double>()
        for (frame in downbeatFrames) {
            val time = timeOf(frame, downbeatLogits, fps, firstFrame, duration)
            val location = beats.binarySearch(time).let { if (it >= 0) it else -it - 1 }
            val closest = listOfNotNull(beats.getOrNull(location - 1), beats.getOrNull(location))
                .minByOrNull { abs(it - time) } ?: continue
            if (abs(closest - time) <= 0.08 && downbeats.lastOrNull() != closest) downbeats += closest
        }

        val coverage = minOf(duration, beatLogits.size / fps)
        return summarize(beats, downbeats.toDoubleArray(), confidence(beatFrames, beatLogits, beats, coverage), duration)
    }

    fun summarize(beats: DoubleArray, downbeats: DoubleArray, confidence: Double, duration: Double): Result {
        val bpm = estimateContinuousBpm(beats)?.let(::normalizeBpm) ?: 120.0
        val intro = edgeTempo(beats, 0.0, EDGE_SECONDS, fromStart = true)
        val outro = edgeTempo(beats, (duration - EDGE_SECONDS).coerceAtLeast(0.0), duration, fromStart = false)
        return Result(bpm, intro, outro, confidence, beats, downbeats)
    }

    private fun peaks(logits: FloatArray): IntArray {
        val peaks = ArrayList<Int>()
        var frame = 0
        while (frame < logits.size) {
            if ((frame and 255) == 0) checkDspInterrupted()
            val value = logits[frame]
            if (!value.isFinite() || value <= 0f || ((frame - PEAK_RADIUS).coerceAtLeast(0)..(frame + PEAK_RADIUS).coerceAtMost(logits.lastIndex))
                    .any { logits[it] > value }) {
                frame++
                continue
            }
            var last = frame
            while (last < logits.lastIndex && logits[last + 1] == value) last++
            peaks += (frame + last) / 2
            frame = last + 1
        }
        return peaks.toIntArray()
    }

    private fun timeOf(frame: Int, logits: FloatArray, fps: Double, firstFrame: Int, duration: Double): Double {
        var offset = 0.0
        if (frame in 1 until logits.lastIndex) {
            val left = logits[frame - 1].toDouble()
            val center = logits[frame].toDouble()
            val right = logits[frame + 1].toDouble()
            val curvature = left - 2.0 * center + right
            if (curvature < -1e-6) offset = (0.5 * (left - right) / curvature).coerceIn(-0.45, 0.45)
        }
        return ((firstFrame + frame + offset) / fps).coerceIn(0.0, duration)
    }

    private fun edgeTempo(beats: DoubleArray, lo: Double, hi: Double, fromStart: Boolean): Double? {
        val edge = beats.filter { it in lo..hi }.toDoubleArray()
        // Prefer the first or last sustained run so a meter or speed change elsewhere
        // in the 60-second window does not replace the tempo closest to the transition.
        val width = minOf(8, edge.lastIndex)
        if (width >= 4) {
            val offsets = 0 until edge.size - width
            for (i in if (fromStart) offsets else offsets.reversed()) {
                val period = (edge[i + width] - edge[i]) / width
                if (period !in MIN_VALID_IBI..MAX_VALID_IBI) continue
                if ((i until i + width).all { abs(edge[it + 1] - edge[it] - period) <= period * 0.18 }) {
                    return normalizeBpm(60.0 / period)
                }
            }
        }
        return estimateContinuousBpm(edge)?.let(::normalizeBpm)
    }

    internal fun estimateContinuousBpm(
        beats: DoubleArray, minTime: Double? = null, maxTime: Double? = null
    ): Double? {
        val slice = if (minTime == null && maxTime == null) beats
            else beats.filter { it >= (minTime ?: Double.NEGATIVE_INFINITY) && it <= (maxTime ?: Double.POSITIVE_INFINITY) }.toDoubleArray()
        if (slice.size < 4) return null
        val intervals = DoubleArray(slice.size - 1) { slice[it + 1] - slice[it] }
        val valid = intervals.filter { it in MIN_VALID_IBI..MAX_VALID_IBI }.toDoubleArray()
        if (valid.size < 3) return null
        val median = samplePercentile(valid, 0.5)
        val span = minOf(8, slice.lastIndex)
        val rates = (0 until slice.size - span).mapNotNull { i ->
            if ((i until i + span).all { abs(intervals[it] - median) <= median * 0.15 }) {
                60.0 * span / (slice[i + span] - slice[i])
            } else null
        }
        if (rates.isNotEmpty()) return samplePercentile(rates.toDoubleArray(), 0.5)
        val nearby = valid.filter { abs(it - median) <= median * 0.15 }
        return 60.0 / (if (nearby.isNotEmpty()) nearby.average() else median)
    }

    private fun normalizeBpm(raw: Double): Double {
        val rounded = roundToScale(raw, 100.0)
        return if (abs(rounded - round(rounded)) <= 0.06) round(rounded) else rounded
    }

    private fun confidence(frames: IntArray, logits: FloatArray, beats: DoubleArray, coverage: Double): Double {
        if (beats.size < 4) return 0.0
        val intervals = DoubleArray(beats.lastIndex) { beats[it + 1] - beats[it] }
        val valid = intervals.filter { it in MIN_VALID_IBI..MAX_VALID_IBI }.toDoubleArray()
        if (valid.size < 3) return 0.0
        val stable = (1 until intervals.size).count { i ->
            intervals[i] in MIN_VALID_IBI..MAX_VALID_IBI && abs(intervals[i] - intervals[i - 1]) <= intervals[i] * 0.2
        }.toDouble() / (intervals.size - 1)
        val observation = frames.map { 1.0 / (1.0 + exp(-logits[it].toDouble())) }.average()
        val expected = max(4.0, coverage / samplePercentile(valid, 0.5) * 0.35)
        return roundToScale(0.55 * observation + 0.35 * stable + 0.10 * (beats.size / expected).coerceAtMost(1.0), 1000.0)
    }

    /** Positive flux of a 35–180 Hz envelope, sampled every 128 PCM frames (5.8 ms). */
    class KickFlux(samples: FloatArray, rate: Int, start: Int = 0, end: Int = samples.size) {
        private val step = 128.0 / rate
        private val first = (start / rate.toDouble() - 0.055).coerceAtLeast(0.0)
        private val flux: DoubleArray

        init {
            val base = (first * rate).toInt()
            val stop = minOf(samples.size, end + rate / 20)
            flux = DoubleArray((stop - base + 127) / 128)
            val slow = 1.0 - exp(-2.0 * PI * 35.0 / rate)
            val fast = 1.0 - exp(-2.0 * PI * 180.0 / rate)
            var low = 0.0
            var below = 0.0
            var envelope = 0.0
            for (i in flux.indices) {
                if ((i and 255) == 0) checkDspInterrupted()
                val from = base + 128 * i
                val to = minOf(from + 128, stop)
                var power = 0.0
                for (sample in from until to) {
                    low += fast * (samples[sample] - low)
                    below += slow * (low - below)
                    val band = low - below
                    power += band * band
                }
                val level = sqrt(power / (to - from))
                flux[i] = (level - envelope).coerceAtLeast(0.0)
                envelope = envelope * 0.75 + level * 0.25
            }
        }

        fun snap(time: Double): Double {
            val center = ((time - first) / step).toInt()
            var best = -1
            var score = 0.0
            val nearby = (center - 12).coerceAtLeast(0)..(center + 12).coerceAtMost(flux.lastIndex)
            if (nearby.isEmpty()) return time
            val floor = maxOf(0.0015, nearby.sumOf { flux[it] } / nearby.count() * 2.5)
            for (i in (center - 4).coerceAtLeast(1)..(center + 4).coerceAtMost(flux.lastIndex - 1)) {
                val at = first + (i + 0.15) * step
                val distance = abs(at - time)
                if (distance > 0.020 || flux[i] < floor || flux[i] < flux[i - 1] || flux[i] <= flux[i + 1]) continue
                val strength = flux[i] * (1.0 - distance * 17.5)
                if (strength > score) {
                    score = strength
                    best = i
                }
            }
            return if (best >= 0) first + (best + 0.15) * step else time
        }
    }
}

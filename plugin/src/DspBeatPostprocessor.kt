package automix

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round
import kotlin.math.roundToInt

/**
 * Decodes Beat This! 50 fps framewise beat/downbeat logits using a lightweight 1D Viterbi
 * dynamic-programming tracker (eliminating off-beat 8th-note double triggers and irregular gaps
 * while preserving genuine live rubato, 3/4 meter, J-Pop half-bar inserts, and unbeated intros/outros),
 * followed by sub-frame parabolic refinement and continuous multi-beat BPM estimation.
 */
internal object DspBeatPostprocessor {
    private const val PEAK_RADIUS_FRAMES = 3 // matches Beat This! max_pool1d(7, 1, 3) (+/- 60ms)
    private const val MIN_VALID_IBI = 0.24   // 250 BPM
    private const val MAX_VALID_IBI = 1.50   // 40 BPM
    private const val TEMPO_LAMBDA = 22.0    // log-period transition smoothness weight
    private const val METER_RESET_PENALTY = 2.6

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
        fps: Double = DspLogMel.FPS
    ): Result {
        val n = beatLogits.size
        if (n == 0 || duration <= 0.0) {
            return Result(120.0, null, null, 0.0, DoubleArray(0), DoubleArray(0))
        }

        val pBeat = DoubleArray(n) { sigmoid(beatLogits[it].toDouble()) }
        val pDown = DoubleArray(n) { if (it < downbeatLogits.size) sigmoid(downbeatLogits[it].toDouble()) else 0.0 }

        val rawBeatFrames = pickRawPeakFrames(beatLogits)
        if (rawBeatFrames.size < 4) {
            val fallbackBeats = refineFrames(rawBeatFrames, beatLogits, duration, fps)
            val fallbackDb = snapRawDownbeats(fallbackBeats, pickRawPeakFrames(downbeatLogits), downbeatLogits, duration, fps)
            return buildResult(fallbackBeats, fallbackDb, rawBeatFrames, beatLogits, duration)
        }

        val rawIbis = DoubleArray(rawBeatFrames.size - 1) { (rawBeatFrames[it + 1] - rawBeatFrames[it]) / fps }
        val validIbis = rawIbis.filter { it in MIN_VALID_IBI..MAX_VALID_IBI }.toDoubleArray()
        if (validIbis.size < 3) {
            val fallbackBeats = refineFrames(rawBeatFrames, beatLogits, duration, fps)
            val fallbackDb = snapRawDownbeats(fallbackBeats, pickRawPeakFrames(downbeatLogits), downbeatLogits, duration, fps)
            return buildResult(fallbackBeats, fallbackDb, rawBeatFrames, beatLogits, duration)
        }

        val globalPeriod = samplePercentile(validIbis, 0.5) * fps
        val localPeriods = estimateLocalPeriods(n, rawBeatFrames, globalPeriod, duration, fps)
        val dpBeatFrames = viterbiDecodeBeats(n, pBeat, pDown, localPeriods, globalPeriod, fps)
        if (dpBeatFrames.isEmpty()) {
            return Result(120.0, null, null, 0.0, DoubleArray(0), DoubleArray(0))
        }

        val beats = refineFrames(dpBeatFrames, beatLogits, duration, fps)
        val downbeats = viterbiDecodeDownbeats(dpBeatFrames, beats, pDown, globalPeriod / fps)
        return buildResult(beats, downbeats, dpBeatFrames, beatLogits, duration)
    }

    private fun sigmoid(x: Double): Double {
        val clamped = x.coerceIn(-12.0, 12.0)
        return 1.0 / (1.0 + exp(-clamped))
    }

    private fun pickRawPeakFrames(logits: FloatArray): IntArray {
        val n = logits.size
        val isPeak = BooleanArray(n)
        for (i in 0 until n) {
            val v = logits[i]
            if (v <= 0f) continue
            val lo = max(0, i - PEAK_RADIUS_FRAMES)
            val hi = min(n - 1, i + PEAK_RADIUS_FRAMES)
            var isMax = true
            for (j in lo..hi) {
                if (logits[j] > v) {
                    isMax = false
                    break
                }
            }
            if (isMax) isPeak[i] = true
        }
        val frames = ArrayList<Int>()
        var i = 0
        while (i < n) {
            if (!isPeak[i]) {
                i++
                continue
            }
            var j = i
            while (j + 1 < n && isPeak[j + 1]) j++
            frames.add((i + j) / 2)
            i = j + 1
        }
        return frames.toIntArray()
    }

    private fun estimateLocalPeriods(
        n: Int,
        rawBeatFrames: IntArray,
        globalPeriod: Double,
        duration: Double,
        fps: Double
    ): DoubleArray {
        val localPeriods = DoubleArray(n) { globalPeriod }
        val winHalfFrames = (10.0 * fps).roundToInt()
        val stepFrames = (5.0 * fps).roundToInt()
        val loPeriod = globalPeriod * 0.72
        val hiPeriod = globalPeriod * 1.38
        val nearIbis = ArrayList<Double>(64)

        var center = 0
        while (center <= n) {
            nearIbis.clear()
            val lo = center - winHalfFrames
            val hi = center + winHalfFrames
            var prev = -1
            for (f in rawBeatFrames) {
                if (f < lo) continue
                if (f > hi) break
                if (prev >= 0) {
                    val dt = (f - prev).toDouble()
                    if (dt in loPeriod..hiPeriod) nearIbis.add(dt)
                }
                prev = f
            }
            if (nearIbis.size >= 4) {
                val pLoc = samplePercentile(nearIbis.toDoubleArray(), 0.5)
                val f0 = max(0, center - stepFrames / 2)
                val f1 = min(n, center + stepFrames / 2)
                for (f in f0 until f1) localPeriods[f] = pLoc
            }
            center += stepFrames
        }
        return localPeriods
    }

    private fun viterbiDecodeBeats(
        n: Int,
        pBeat: DoubleArray,
        pDown: DoubleArray,
        localPeriods: DoubleArray,
        globalPeriod: Double,
        fps: Double
    ): IntArray {
        // Segment active beated regions so unbeated quiet intros/outros/breakdowns remain clean.
        val active = BooleanArray(n)
        val margin = max((globalPeriod * 2.5).roundToInt(), (1.5 * fps).roundToInt())
        var anyActive = false
        for (f in 0 until n) {
            if (pBeat[f] > 0.45) {
                anyActive = true
                val lo = max(0, f - margin)
                val hi = min(n - 1, f + margin)
                for (k in lo..hi) active[k] = true
            }
        }
        if (!anyActive) return IntArray(0)

        val obs = DoubleArray(n) { 2.6 * pBeat[it] + 0.5 * pDown[it] }
        val minSegLen = (globalPeriod * 2.0).roundToInt()
        val result = ArrayList<Int>(max(16, (n / globalPeriod).toInt() + 16))

        var segStart = 0
        while (segStart < n) {
            while (segStart < n && !active[segStart]) segStart++
            if (segStart >= n) break
            var segEnd = segStart
            while (segEnd < n && active[segEnd]) segEnd++
            val segLen = segEnd - segStart
            if (segLen >= minSegLen) {
                val score = DoubleArray(segLen) { -1e9 }
                val back = IntArray(segLen) { -1 }
                for (i in 0 until segLen) {
                    if ((i and 255) == 0) checkDspInterrupted()
                    val t = segStart + i
                    val pLoc = localPeriods[t]
                    val lo = max(0, i - (pLoc * 1.45).roundToInt())
                    val hi = i - (pLoc * 0.68).roundToInt()
                    val obsT = obs[t]
                    var best = obsT
                    var bestPrev = -1
                    if (hi >= lo) {
                        for (prev in lo..hi) {
                            val dt = (i - prev).toDouble()
                            val ratio = ln(dt / pLoc)
                            val cand = score[prev] - TEMPO_LAMBDA * ratio * ratio + obsT
                            if (cand > best) {
                                best = cand
                                bestPrev = prev
                            }
                        }
                    }
                    score[i] = best
                    back[i] = bestPrev
                }

                val tailLo = max(0, segLen - (globalPeriod * 2.0).roundToInt())
                var cur = tailLo
                var bestTail = score[tailLo]
                for (i in (tailLo + 1) until segLen) {
                    if (score[i] > bestTail) {
                        bestTail = score[i]
                        cur = i
                    }
                }
                val chain = ArrayList<Int>()
                while (cur >= 0) {
                    chain.add(segStart + cur)
                    cur = back[cur]
                }
                chain.reverse()
                // Trim low-confidence extrapolated beats at unbeated intro/outro edges.
                var first = 0
                var last = chain.lastIndex
                while (first <= last && pBeat[chain[first]] < 0.35) first++
                while (last >= first && pBeat[chain[last]] < 0.35) last--
                for (k in first..last) result.add(chain[k])
            }
            segStart = segEnd
        }
        return result.toIntArray()
    }

    private fun refineFrames(frames: IntArray, beatLogits: FloatArray, duration: Double, fps: Double): DoubleArray {
        val n = beatLogits.size
        val maxTime = max(0.0, duration - 0.02)
        return DoubleArray(frames.size) { idx ->
            val f = frames[idx]
            var center = f.toDouble()
            if (f > 0 && f < n - 1) {
                val y0 = beatLogits[f - 1].toDouble()
                val y1 = beatLogits[f].toDouble()
                val y2 = beatLogits[f + 1].toDouble()
                val denom = y0 - 2.0 * y1 + y2
                if (abs(denom) > 1e-6 && y1 >= y0 && y1 >= y2) {
                    center += (0.5 * (y0 - y2) / denom).coerceIn(-0.45, 0.45)
                }
            }
            roundToScale((center / fps).coerceIn(0.0, maxTime), 1000.0)
        }
    }

    private fun viterbiDecodeDownbeats(
        beatFrames: IntArray,
        beats: DoubleArray,
        pDown: DoubleArray,
        globalIbiSec: Double
    ): DoubleArray {
        val m = beatFrames.size
        if (m == 0) return DoubleArray(0)
        val n = pDown.size
        val dProbs = DoubleArray(m) { k ->
            val f = beatFrames[k]
            var best = 0.0
            for (j in max(0, f - 1)..min(n - 1, f + 1)) {
                if (pDown[j] > best) best = pDown[j]
            }
            best
        }

        fun decodeMeter(meter: Int): Pair<Double, IntArray> {
            val dp = Array(m) { DoubleArray(meter) { -1e9 } }
            val ptr = Array(m) { IntArray(meter) }
            for (s in 0 until meter) {
                dp[0][s] = if (s == 0) 1.5 * dProbs[0] else 0.5 * (1.0 - dProbs[0])
            }
            val newSegGap = 2.2 * globalIbiSec
            for (k in 1 until m) {
                val newSeg = beats[k] - beats[k - 1] > newSegGap
                for (s in 0 until meter) {
                    val emit = if (s == 0) 1.6 * dProbs[k] - 0.35 else 0.35 * (1.0 - dProbs[k])
                    if (newSeg) {
                        var bestP = 0
                        for (p in 1 until meter) if (dp[k - 1][p] > dp[k - 1][bestP]) bestP = p
                        dp[k][s] = dp[k - 1][bestP] + emit
                        ptr[k][s] = bestP
                    } else {
                        val prevNormal = (s + meter - 1) % meter
                        var bestVal = dp[k - 1][prevNormal]
                        var bestP = prevNormal
                        if (s == 0) {
                            for (p in 0 until meter) {
                                if (p == prevNormal) continue
                                val cand = dp[k - 1][p] - METER_RESET_PENALTY
                                if (cand > bestVal) {
                                    bestVal = cand
                                    bestP = p
                                }
                            }
                        }
                        dp[k][s] = bestVal + emit
                        ptr[k][s] = bestP
                    }
                }
            }
            val states = IntArray(m)
            var bestEnd = 0
            for (s in 1 until meter) if (dp[m - 1][s] > dp[m - 1][bestEnd]) bestEnd = s
            states[m - 1] = bestEnd
            for (k in (m - 2) downTo 0) {
                states[k] = ptr[k + 1][states[k + 1]]
            }
            return dp[m - 1][bestEnd] to states
        }

        val (score4, states4) = decodeMeter(4)
        val (score3, states3) = decodeMeter(3)
        val chosen = if (score3 > score4 + 0.015 * m) states3 else states4
        val out = ArrayList<Double>(m / 3 + 2)
        for (k in 0 until m) {
            if (chosen[k] == 0) out.add(beats[k])
        }
        return out.toDoubleArray()
    }

    private fun snapRawDownbeats(
        beats: DoubleArray,
        downbeatFrames: IntArray,
        downbeatLogits: FloatArray,
        duration: Double,
        fps: Double
    ): DoubleArray {
        if (beats.isEmpty() || downbeatFrames.isEmpty()) return DoubleArray(0)
        val rawDb = refineFrames(downbeatFrames, downbeatLogits, duration, fps)
        val snapped = ArrayList<Double>(rawDb.size)
        for (db in rawDb) {
            var lo = 0
            var hi = beats.lastIndex
            while (lo < hi) {
                val mid = (lo + hi) ushr 1
                if (beats[mid] < db) lo = mid + 1 else hi = mid
            }
            val nearest = if (lo == 0 || abs(beats[lo] - db) < abs(beats[lo - 1] - db)) beats[lo] else beats[lo - 1]
            if (snapped.isEmpty() || abs(nearest - snapped.last()) > 1e-4) snapped.add(nearest)
        }
        return snapped.toDoubleArray()
    }

    private fun buildResult(
        beats: DoubleArray,
        downbeats: DoubleArray,
        beatFrames: IntArray,
        beatLogits: FloatArray,
        duration: Double
    ): Result {
        val globalBpm = normalizeBpm(estimateContinuousBpm(beats) ?: 120.0)
        val introBpm = estimateContinuousBpm(beats, 0.0, 45.0)?.let(::normalizeBpm)
        val outroBpm = estimateContinuousBpm(beats, max(0.0, duration - 60.0), duration)?.let(::normalizeBpm)
        val confidence = estimateConfidence(beatFrames, beatLogits, beats, duration)
        return Result(globalBpm, introBpm, outroBpm, confidence, beats, downbeats)
    }

    /**
     * Uses continuous 8-beat spans to eliminate 50 fps single-frame BPM quantization artifacts.
     */
    internal fun estimateContinuousBpm(
        beats: DoubleArray,
        minTime: Double? = null,
        maxTime: Double? = null
    ): Double? {
        val slice = if (minTime == null && maxTime == null) {
            beats
        } else {
            val lo = minTime ?: Double.NEGATIVE_INFINITY
            val hi = maxTime ?: Double.POSITIVE_INFINITY
            beats.filter { it in lo..hi }.toDoubleArray()
        }
        if (slice.size < 4) return null

        val ibis = DoubleArray(slice.size - 1) { slice[it + 1] - slice[it] }
        val valid = ibis.filter { it in MIN_VALID_IBI..MAX_VALID_IBI }.toDoubleArray()
        if (valid.size < 3) return null
        val medianIbi = samplePercentile(valid, 0.5)

        val span = min(8, slice.size - 1)
        val rates = ArrayList<Double>(slice.size)
        for (i in 0..(slice.size - 1 - span)) {
            var continuous = true
            for (j in i until i + span) {
                if (abs(ibis[j] - medianIbi) > medianIbi * 0.15) {
                    continuous = false
                    break
                }
            }
            if (continuous) {
                val dt = slice[i + span] - slice[i]
                if (dt > 0.0) rates.add(60.0 * span / dt)
            }
        }
        if (rates.isNotEmpty()) {
            return samplePercentile(rates.toDoubleArray(), 0.5)
        }
        val nearMedian = valid.filter { abs(it - medianIbi) <= medianIbi * 0.15 }
        return if (nearMedian.isNotEmpty()) 60.0 / nearMedian.average() else 60.0 / medianIbi
    }

    private fun normalizeBpm(raw: Double): Double {
        val rounded = roundToScale(raw, 100.0)
        return if (abs(rounded - round(rounded)) <= 0.06) round(rounded) else rounded
    }

    private fun estimateConfidence(
        beatFrames: IntArray,
        beatLogits: FloatArray,
        beats: DoubleArray,
        duration: Double
    ): Double {
        if (beats.size < 4) return 0.0
        val ibis = DoubleArray(beats.size - 1) { beats[it + 1] - beats[it] }
        val valid = ibis.filter { it in MIN_VALID_IBI..MAX_VALID_IBI }.toDoubleArray()
        if (valid.size < 3) return 0.0

        val medianIbi = samplePercentile(valid, 0.5)
        val consistent = ibis.count { abs(it - medianIbi) <= medianIbi * 0.20 }.toDouble() / ibis.size

        var probSum = 0.0
        for (f in beatFrames) {
            probSum += sigmoid(beatLogits[f.coerceIn(0, beatLogits.lastIndex)].toDouble())
        }
        val meanProb = (probSum / beatFrames.size).coerceIn(0.0, 1.0)
        val coverage = (beats.size / max(4.0, (duration / medianIbi) * 0.35)).coerceIn(0.0, 1.0)
        return roundToScale((meanProb * 0.55 + consistent * 0.35 + coverage * 0.10).coerceIn(0.0, 1.0), 1000.0)
    }
}

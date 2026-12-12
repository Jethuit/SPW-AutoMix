package automix

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln1p
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.round
import kotlin.math.roundToInt
import kotlin.math.sqrt

internal enum class AnalysisAlgorithm(val label: String, val subtitle: String) {
    Legacy("传统算法", "分析更快，开销更低"),
    Ai("AI 算法", "拍点更准，耗时长，CPU和内存占用高")
}

internal data class DspProfile(
    val duration: Double,
    val bpm: Double,
    val bpmConfidence: Double,
    val beats: DoubleArray,
    val downbeats: DoubleArray,
    val keyName: String?,
    val camelot: String?,
    val lufs: Double,
    val lufs2s: DoubleArray,
    val lowRatio1s: DoubleArray,
    val lowRatioHead: Double,
    val lowRatioTail: Double,
    val introBpm: Double? = null,
    val outroBpm: Double? = null,
    val analyzer: String = "dsp",
    val introKey: DspTonality.Key? = null,
    val outroKey: DspTonality.Key? = null,
    val beatCoverage: BeatCoverage = BeatCoverage.Full
)

internal data class DspWaveform(val peaks: IntArray, val low: IntArray, val mid: IntArray, val high: IntArray)

internal data class DspTrackAnalysis(val profile: DspProfile, val waveform: DspWaveform, val mix: DspMixFeatures?)

internal enum class BeatCoverage {
    Full, Intro, Outro;

    fun frames(total: Int): IntRange = when (this) {
        Full -> 0 until total
        Intro -> 0 until minOf(total, 3000)
        Outro -> maxOf(0, total - 3000) until total
    }
}

internal object DspAnalysis {
    private const val PROFILE_RATE = 22050
    private const val STFT_SIZE = 1024
    private const val STFT_HOP = 128
    private const val WAVEFORM_BUCKET = PROFILE_RATE / 50
    private val stftWindow = DoubleArray(STFT_SIZE) { 0.5 - 0.5 * cos(2.0 * PI * it / STFT_SIZE) }

    private data class Section(val b0: Double, val b1: Double, val b2: Double, val a1: Double, val a2: Double)

    private class Filter(private val sections: Array<Section>) {
        private val state1 = DoubleArray(sections.size)
        private val state2 = DoubleArray(sections.size)

        fun next(sample: Double): Double {
            var value = sample
            for (i in sections.indices) {
                val section = sections[i]
                val result = section.b0 * value + state1[i]
                state1[i] = section.b1 * value - section.a1 * result + state2[i]
                state2[i] = section.b2 * value - section.a2 * result
                value = result
            }
            return value
        }
    }

    // The waveform filters are the original bands mapped to 22,050 Hz by a bilinear transform.
    private val kWeight = arrayOf(
        Section(1.4684290427937805, -2.064047116194825, 0.801125598720123, -1.2644297434834626, 0.4699372688025411),
        Section(0.9923454805508523, -1.9846909611017045, 0.9923454805508523, -1.9846323685754361, 0.9847495536279729)
    )
    private val waveLow = arrayOf(
        Section(0.000941046521828593, 0.0018820930436571862, 0.000941046521828593, -1.9113721295351689, 0.9151363156224835)
    )
    private val waveMid = arrayOf(
        Section(0.07522701825788411, 0.15045403651576825, 0.07522701825788411, -1.092676663903082, 0.4205206401823599),
        Section(1.0165502597833618, -2.0331005195667236, 1.0165502597833618, -1.9132830570578703, 0.9176288220893901)
    )
    private val waveHigh = arrayOf(
        Section(0.5886026993739986, -1.177205398747997, 0.5886026993739986, -1.0001176413286863, 0.3542931561673079)
    )

    class Prepared(val samples: FloatArray) {
        val duration = samples.size.toDouble() / PROFILE_RATE
        private val measured by lazy { measure(samples) }
        val waveform get() = measured.second
        val keys by lazy { DspTonality.estimateSections(samples, PROFILE_RATE) }
        val transitionLoudness get() = measured.first.transition
        val lufs get() = measured.first.integrated
        val lufs2s get() = measured.first.twoSecond
        val spectrum by lazy { DspMixAnalysis.describe(samples) }
    }

    fun analyze(
        input: Prepared, beatModel: BeatModelWorker?, coverage: BeatCoverage = BeatCoverage.Full,
        cachedEdges: Map<BeatCoverage, DspProfile> = emptyMap(), needMix: Boolean = true
    ): DspTrackAnalysis {
        require(input.samples.isNotEmpty()) { "未解码出可分析的音频" }
        val profile = buildProfile(input, beatModel, coverage, cachedEdges)
        require(profile.duration > 0.0) { "未解码出可分析的音频" }
        val mix = if (needMix) DspMixAnalysis.extract(input.spectrum, profile, input.transitionLoudness) else null
        return DspTrackAnalysis(profile, input.waveform, mix)
    }

    fun profile(samples: FloatArray, beatModel: BeatModelWorker? = null): DspProfile =
        buildProfile(Prepared(samples), beatModel, BeatCoverage.Full, emptyMap())

    private data class SectionBeats(
        val frames: IntRange, val beats: DoubleArray, val downbeats: DoubleArray, val confidence: Double
    )

    private data class ModelAnalysis(val timing: DspBeatPostprocessor.Result, val lowRatio: DoubleArray)

    private fun modelAnalysis(
        input: Prepared, worker: BeatModelWorker, coverage: BeatCoverage, cachedEdges: Map<BeatCoverage, DspProfile>
    ): ModelAnalysis? {
        val samples = input.samples
        val total = DspLogMel.frameCount(samples)
        val requested = coverage.frames(total)
        val sections = ArrayList<SectionBeats>()
        val lowRatio = DoubleArray(maxOf(1, kotlin.math.ceil(input.duration).toInt()))
        val energyCounts = IntArray(lowRatio.size)

        fun estimate(frames: IntRange, context: Int): Boolean {
            if (frames.isEmpty()) return true
            val from = (frames.first - context).coerceAtLeast(0)
            val to = (frames.last + 1 + context).coerceAtMost(total)
            val spectrogram = DspLogMel.extract(samples, from, to)
            val logits = worker.predict(spectrogram) ?: return false
            val flux = DspBeatPostprocessor.KickFlux(samples, PROFILE_RATE,
                frames.first * DspLogMel.HOP, minOf(samples.size, (frames.last + 1) * DspLogMel.HOP))
            val result = DspBeatPostprocessor.decode(logits.beat, logits.downbeat, input.duration,
                firstFrame = from, kickFlux = flux)
            val start = frames.first / DspLogMel.FPS
            val end = (frames.last + 1) / DspLogMel.FPS
            sections += SectionBeats(frames, result.beats.filter { it >= start && it < end }.toDoubleArray(),
                result.downbeats.filter { it >= start && it < end }.toDoubleArray(), result.confidence)
            for (frame in frames) {
                val second = (frame / DspLogMel.FPS).toInt().coerceAtMost(lowRatio.lastIndex)
                lowRatio[second] += spectrogram.lowRatio[frame - from]
                energyCounts[second]++
            }
            return true
        }

        var next = requested.first
        if (coverage == BeatCoverage.Full) {
            for ((side, profile) in cachedEdges.entries.sortedBy { it.key.ordinal }) {
                val edge = side.frames(total)
                if (edge.last < next) continue
                if (!estimate(next until edge.first, context = 100)) return null
                val start = maxOf(next, edge.first) / DspLogMel.FPS
                sections += SectionBeats(maxOf(next, edge.first)..edge.last,
                    profile.beats.filter { it >= start }.toDoubleArray(),
                    profile.downbeats.filter { it >= start }.toDoubleArray(), profile.bpmConfidence)
                for (second in kotlin.math.ceil(start).toInt()..(edge.last / DspLogMel.FPS).toInt().coerceAtMost(lowRatio.lastIndex)) {
                    lowRatio[second] = profile.lowRatio1s.getOrElse(second) { 0.0 }
                    energyCounts[second] = 1
                }
                next = edge.last + 1
            }
        }
        if (!estimate(next..requested.last, context = if (sections.isEmpty()) 0 else 100)) return null
        val beats = ArrayList<Double>()
        for (point in sections.flatMap { it.beats.asIterable() }.sorted()) {
            if (beats.isEmpty() || point - beats.last() > 0.08) beats += point
        }
        val beatTimes = beats.toDoubleArray()
        val downbeats = sections.flatMap { it.downbeats.asIterable() }.distinct().sorted()
            .filter { beatTimes.binarySearch(it) >= 0 }.toDoubleArray()
        val reliability = sections.sumOf { it.confidence * (it.frames.last - it.frames.first + 1) } /
            (requested.last - requested.first + 1)
        for (second in lowRatio.indices) {
            if (energyCounts[second] > 0) lowRatio[second] = roundToScale(lowRatio[second] / energyCounts[second], 1000.0)
        }
        return ModelAnalysis(DspBeatPostprocessor.summarize(beatTimes, downbeats, reliability, input.duration), lowRatio)
    }

    private fun buildProfile(
        input: Prepared, beatModel: BeatModelWorker?, coverage: BeatCoverage, cachedEdges: Map<BeatCoverage, DspProfile>
    ): DspProfile {
        checkDspInterrupted()
        val duration = input.duration
        val samples = input.samples
        if (samples.size < PROFILE_RATE) {
            return DspProfile(roundToScale(duration, 1000.0), 120.0, 0.0, DoubleArray(0), DoubleArray(0),
                null, null, -60.0, DoubleArray(0), DoubleArray(0), 0.0, 0.0)
        }

        val ai = beatModel?.let { modelAnalysis(input, it, coverage, cachedEdges) }
        val spectral = if (ai == null) spectralFeatures(samples) else null
        val keys = input.keys
        val ratioBlocks = ai?.lowRatio ?: checkNotNull(spectral).lowRatio.let { ratio ->
            val framesPerSecond = (PROFILE_RATE.toDouble() / STFT_HOP).roundToInt()
            DoubleArray(maxOf(1, ratio.size / framesPerSecond)) { block ->
                val start = block * framesPerSecond
                roundToScale(mean(ratio, start, minOf(start + framesPerSecond, ratio.size)), 1000.0)
            }
        }
        val headRatio = roundToScale(mean(ratioBlocks, 0, minOf(20, ratioBlocks.size)), 1000.0)
        val tailRatio = roundToScale(mean(ratioBlocks, maxOf(0, ratioBlocks.size - 25), ratioBlocks.size), 1000.0)
        val timing = ai?.timing
        val legacy = spectral?.let { DspTempo.estimate(it.kick, it.snare, duration) }
        val local = timing ?: checkNotNull(legacy).let {
            DspBeatPostprocessor.summarize(it.beats, it.downbeats, it.confidence, duration)
        }
        val scope = if (timing == null || DspLogMel.frameCount(samples) <= 3000) BeatCoverage.Full else coverage
        return DspProfile(
            roundToScale(duration, 1000.0), timing?.bpm ?: checkNotNull(legacy).bpm,
            timing?.confidence ?: checkNotNull(legacy).confidence,
            timing?.beats ?: checkNotNull(legacy).beats, timing?.downbeats ?: checkNotNull(legacy).downbeats,
            keys.global?.name, keys.global?.camelot, input.lufs, input.lufs2s, ratioBlocks, headRatio, tailRatio,
            introBpm = local.introBpm, outroBpm = local.outroBpm,
            analyzer = if (timing != null) "beat-this-small0" else "dsp",
            introKey = keys.intro, outroKey = keys.outro, beatCoverage = scope
        )
    }

    private fun amplitudeByte(value: Double) = minOf(255, (sqrt(value) * 255.0).toInt())

    private data class Loudness(val integrated: Double, val twoSecond: DoubleArray, val transition: FloatArray)

    private fun measure(samples: FloatArray): Pair<Loudness, DspWaveform> {
        checkDspInterrupted()
        val hop = PROFILE_RATE / 10
        val sectionSize = PROFILE_RATE * 2
        val hopPowers = DoubleArray(samples.size / hop)
        val transition = FloatArray((samples.size + hop - 1) / hop)
        val tailSamples = samples.size % sectionSize
        val sections = DoubleArray((samples.size + sectionSize - 1) / sectionSize)
        val filter = Filter(kWeight)
        val low = Filter(waveLow)
        val mid = Filter(waveMid)
        val high = Filter(waveHigh)
        val buckets = (samples.size + WAVEFORM_BUCKET - 1) / WAVEFORM_BUCKET
        val wave = DspWaveform(IntArray(buckets), IntArray(buckets), IntArray(buckets), IntArray(buckets))
        var hopSum = 0.0
        var sectionSum = 0.0
        var nextHop = 0
        var nextSection = 0
        var inHop = 0
        for (bucket in 0 until buckets) {
            if ((bucket and 127) == 0) checkDspInterrupted()
            val start = bucket * WAVEFORM_BUCKET
            var peak = 0.0
            var lowPeak = 0.0
            var midPeak = 0.0
            var highPeak = 0.0
            for (i in start until minOf(start + WAVEFORM_BUCKET, samples.size)) {
                val sample = samples[i].toDouble()
                peak = maxOf(peak, abs(sample))
                lowPeak = maxOf(lowPeak, abs(low.next(sample)))
                midPeak = maxOf(midPeak, abs(mid.next(sample)))
                highPeak = maxOf(highPeak, abs(high.next(sample)))
                val weighted = filter.next(sample)
                val energy = 2.0 * (weighted * weighted)
                hopSum += energy
                sectionSum += energy
                if (++inHop == hop) {
                    val power = hopSum / hop
                    transition[nextHop] = transitionLevel(power)
                    hopPowers[nextHop++] = power
                    inHop = 0
                    hopSum = 0.0
                    if (nextHop % 20 == 0) {
                        sections[nextSection++] = asLufs(sectionSum / sectionSize)
                        sectionSum = 0.0
                    }
                }
            }
            wave.peaks[bucket] = amplitudeByte(peak)
            wave.low[bucket] = amplitudeByte(lowPeak)
            wave.mid[bucket] = amplitudeByte(midPeak)
            wave.high[bucket] = amplitudeByte(highPeak)
        }
        if (tailSamples > 0) sections[nextSection] = asLufs(sectionSum / tailSamples)
        if (inHop > 0) transition[nextHop] = transitionLevel(hopSum / inHop)
        return Loudness(integratedLoudness(hopPowers), sections, transition) to wave
    }

    private fun integratedLoudness(hopPowers: DoubleArray): Double {
        var absoluteSum = 0.0
        var absoluteCount = 0
        val powers = DoubleArray((hopPowers.size - 3).coerceAtLeast(0)) { index ->
            (hopPowers[index] + hopPowers[index + 1] + hopPowers[index + 2] + hopPowers[index + 3]) / 4.0
        }
        val absoluteGate = 10.0.pow((-70.0 + 0.691) / 10.0) - 1e-12
        for (power in powers) if (power > absoluteGate) {
            absoluteSum += power
            absoluteCount++
        }
        if (absoluteCount == 0) return -120.0
        val absoluteMean = absoluteSum / absoluteCount
        val gate = maxOf(absoluteGate, (absoluteMean + 1e-12) * 0.1 - 1e-12)
        var relativeSum = 0.0
        var relativeCount = 0
        for (power in powers) if (power > gate) {
            relativeSum += power
            relativeCount++
        }
        return asLufs(if (relativeCount == 0) absoluteMean else relativeSum / relativeCount)
    }

    private fun transitionLevel(power: Double) = asLufs(power).coerceIn(-125.0, 48.0).toFloat()

    private fun asLufs(energy: Double) = roundToScale(-0.691 + 10.0 * log10(energy + 1e-12), 100.0)

    private data class SpectralFeatures(val kick: DoubleArray, val snare: DoubleArray, val lowRatio: DoubleArray)

    private fun spectralFeatures(samples: FloatArray): SpectralFeatures {
        val frames = (samples.size - STFT_SIZE + STFT_HOP - 1) / STFT_HOP + 1
        val kick = DoubleArray(frames)
        val snare = DoubleArray(frames)
        val lowRatio = DoubleArray(frames)
        val fft = DspFft(STFT_SIZE)
        val previous = DoubleArray(STFT_SIZE / 2 + 1)
        val firstBin = 2 // 35 Hz
        val lastKickBin = 6 // 140 Hz
        val lastLowBin = 9 // 200 Hz
        val snareStart = 42 // 900 Hz
        val snareEnd = 208 // 4500 Hz
        val lastBin = 371 // 8000 Hz
        for (frame in 0 until frames) {
            if ((frame and 127) == 0) checkDspInterrupted()
            fft.windowed(samples, frame * STFT_HOP, stftWindow)
            var totalPower = 0.0
            var lowPower = 0.0
            var kickFlux = 0.0
            var snareFlux = 0.0
            for (bin in firstBin..lastBin) {
                val real = fft.real[bin]
                val imaginary = fft.imaginary[bin]
                val energy = (real * real + imaginary * imaginary) / (512.0 * 512.0)
                totalPower += energy
                if (bin <= lastLowBin) lowPower += energy
                if (bin <= lastKickBin || bin in snareStart..snareEnd) {
                    val amplitude = ln1p(15.0 * sqrt(energy))
                    val flux = if (frame == 0) 0.0 else maxOf(0.0, amplitude - previous[bin])
                    if (bin <= lastKickBin) kickFlux += flux else snareFlux += flux
                    previous[bin] = amplitude
                }
            }
            kick[frame] = kickFlux / (lastKickBin - firstBin + 1)
            snare[frame] = snareFlux / (snareEnd - snareStart + 1)
            lowRatio[frame] = (lowPower / (totalPower + 1e-12)).coerceIn(0.0, 1.0)
        }
        return SpectralFeatures(normalizeFlux(kick), normalizeFlux(snare), lowRatio)
    }

    private fun normalizeFlux(flux: DoubleArray): DoubleArray {
        var local = 0.0
        for (i in 0..16) local += flux[i]
        val adjusted = DoubleArray(flux.size) { i ->
            val value = maxOf(0.0, flux[i] - (local / 33.0) * 0.72)
            if (i >= 16) local -= flux[i - 16]
            if (i + 17 < flux.size) local += flux[i + 17]
            value
        }
        val scale = samplePercentile(adjusted, 0.99).takeIf { it > 0.0 }
            ?: adjusted.max().takeIf { it > 0.0 } ?: 1.0
        for (i in adjusted.indices) adjusted[i] = (adjusted[i] / scale).coerceIn(0.0, 2.5)
        return adjusted
    }

    private fun mean(samples: DoubleArray, start: Int, end: Int): Double {
        var total = 0.0
        for (i in start until end) total += samples[i]
        return total / (end - start)
    }
}

internal fun checkDspInterrupted() {
    if (Thread.interrupted()) throw InterruptedException("Audio analysis interrupted")
}

internal fun roundToScale(value: Double, scale: Double): Double = round(value * scale) / scale

internal fun samplePercentile(values: DoubleArray, fraction: Double): Double {
    val sorted = values.sortedArray()
    val at = (sorted.size - 1) * fraction
    val lower = at.toInt()
    val upper = minOf(lower + 1, sorted.lastIndex)
    return sorted[lower] + (sorted[upper] - sorted[lower]) * (at - lower)
}

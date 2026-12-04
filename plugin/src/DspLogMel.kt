package automix

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.ln1p
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Computes the exact 50 fps, 128-bin Log-Mel spectrogram expected by Beat This! (small0/final0),
 * matching torchaudio.transforms.MelSpectrogram(sample_rate=22050, n_fft=1024, hop_length=441,
 * f_min=30, f_max=11000, n_mels=128, mel_scale="slaney", norm=None, normalized="frame_length", power=1)
 * followed by log1p(1000 * mel).
 */
internal object DspLogMel {
    const val SAMPLE_RATE = 22_050
    const val N_FFT = 1024
    const val HOP = 441 // 50 fps at 22,050 Hz
    const val N_MELS = 128
    const val FPS = 50.0

    private const val PAD = N_FFT / 2
    private const val N_FREQS = N_FFT / 2 + 1
    private const val INV_SQRT_NFFT = 1.0 / 32.0 // 1 / sqrt(1024)
    private const val LOG_MULTIPLIER = 1000.0

    private val window = DoubleArray(N_FFT) { 0.5 * (1.0 - cos(2.0 * PI * it / N_FFT)) }

    private class MelBand(val startBin: Int, val weights: DoubleArray)

    private val filterbank: Array<MelBand> = buildSlaneyFilterbank()

    data class Spectrogram(val frames: Int, val data: FloatArray, val lowRatio: DoubleArray)

    fun frameCount(samples: FloatArray): Int = if (samples.isEmpty()) 0 else 1 + samples.size / HOP

    fun extract(samples: FloatArray, firstFrame: Int = 0, lastFrame: Int = frameCount(samples)): Spectrogram {
        checkDspInterrupted()
        require(firstFrame in 0..lastFrame && lastFrame <= frameCount(samples))
        val frameCount = lastFrame - firstFrame
        if (frameCount == 0) return Spectrogram(0, FloatArray(0), DoubleArray(0))
        val out = FloatArray(frameCount * N_MELS)
        val lowRatio = DoubleArray(frameCount)
        val fft = DspFft(N_FFT)
        val mag = DoubleArray(N_FREQS)

        for (frame in 0 until frameCount) {
            if ((frame and 63) == 0) checkDspInterrupted()
            val frameStart = (firstFrame + frame) * HOP - PAD
            fillWindowedFrame(samples, frameStart, fft.real)
            fft.imaginary.fill(0.0)
            fft.transform()

            var lowPower = 0.0
            var totalPower = 0.0
            for (bin in 0 until N_FREQS) {
                val re = fft.real[bin]
                val im = fft.imaginary[bin]
                val power = re * re + im * im
                mag[bin] = sqrt(power) * INV_SQRT_NFFT
                if (bin in 2..371) totalPower += power
                if (bin in 2..9) lowPower += power
            }
            lowRatio[frame] = lowPower / (totalPower + 512.0 * 512.0 * 1e-12)

            val rowOffset = frame * N_MELS
            for (mel in 0 until N_MELS) {
                val band = filterbank[mel]
                val weights = band.weights
                var sum = 0.0
                val baseBin = band.startBin
                for (i in weights.indices) {
                    sum += mag[baseBin + i] * weights[i]
                }
                out[rowOffset + mel] = ln1p(LOG_MULTIPLIER * sum).toFloat()
            }
        }
        return Spectrogram(frameCount, out, lowRatio)
    }

    private fun fillWindowedFrame(samples: FloatArray, frameStart: Int, dest: DoubleArray) {
        val n = samples.size
        if (frameStart >= 0 && frameStart + N_FFT <= n) {
            for (i in 0 until N_FFT) {
                dest[i] = samples[frameStart + i] * window[i]
            }
            return
        }
        for (i in 0 until N_FFT) {
            val idx = reflectIndex(frameStart + i, n)
            dest[i] = samples[idx] * window[i]
        }
    }

    private fun reflectIndex(index: Int, length: Int): Int {
        if (length <= 1) return 0
        var idx = index
        while (idx < 0 || idx >= length) {
            if (idx < 0) idx = -idx
            if (idx >= length) idx = 2 * (length - 1) - idx
        }
        return idx
    }

    private fun buildSlaneyFilterbank(): Array<MelBand> {
        val fSp = 200.0 / 3.0
        val minLogHz = 1000.0
        val minLogMel = minLogHz / fSp
        val logStep = ln(6.4) / 27.0

        fun hzToMel(hz: Double): Double =
            if (hz >= minLogHz) minLogMel + ln(hz / minLogHz) / logStep else hz / fSp

        fun melToHz(mel: Double): Double =
            if (mel >= minLogMel) minLogHz * exp(logStep * (mel - minLogMel)) else mel * fSp

        val melMin = hzToMel(30.0)
        val melMax = hzToMel(11_000.0)
        val points = N_MELS + 2
        val fPts = DoubleArray(points) { i ->
            melToHz(melMin + (melMax - melMin) * i / (points - 1))
        }
        val freqs = DoubleArray(N_FREQS) { i ->
            (SAMPLE_RATE / 2.0) * i / (N_FREQS - 1)
        }

        return Array(N_MELS) { m ->
            val left = fPts[m]
            val center = fPts[m + 1]
            val right = fPts[m + 2]
            val leftSpan = center - left
            val rightSpan = right - center

            var start = N_FREQS
            var end = -1
            val raw = DoubleArray(N_FREQS)
            for (bin in 0 until N_FREQS) {
                val f = freqs[bin]
                val down = (f - left) / leftSpan
                val up = (right - f) / rightSpan
                val w = max(0.0, min(down, up))
                if (w > 0.0) {
                    raw[bin] = w
                    if (bin < start) start = bin
                    if (bin > end) end = bin
                }
            }
            if (end < start) {
                MelBand(0, DoubleArray(0))
            } else {
                MelBand(start, raw.copyOfRange(start, end + 1))
            }
        }
    }
}

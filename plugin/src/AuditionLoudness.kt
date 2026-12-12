package automix

import java.util.Locale
import javax.sound.sampled.BooleanControl
import javax.sound.sampled.FloatControl
import kotlin.math.log10

// Master volume belongs to the output line. ReplayGain and the limiter are already in the cached WAV.
internal fun applyPreviewVolume(gain: FloatControl, mute: BooleanControl, volume: Float) {
    if (!volume.isFinite() || volume <= 0f) {
        mute.value = true
        return
    }
    val decibels = 20f * log10(volume.coerceAtMost(1f))
    // Set gain before unmuting so the previous level cannot leak into the first frame.
    gain.value = decibels.coerceIn(gain.minimum, gain.maximum)
    if (mute.value) mute.value = false
}

internal data class PreviewGains(val aDb: Float = 0f, val bDb: Float = 0f)

internal data class AuditionLoudness(
    val balanceEnabled: Boolean? = null,
    val gainA: Float? = null,
    val gainB: Float? = null
) {
    val gains: PreviewGains
        get() = if (balanceEnabled == true) PreviewGains(gainA ?: 0f, gainB ?: 0f) else PreviewGains()

    fun explanation(lufsA: Double, lufsB: Double): String {
        val original = if (lufsA.isFinite() && lufsB.isFinite() && lufsA > -60.0 && lufsB > -60.0) {
            String.format(Locale.ROOT, "全曲原始响度 A %.1f LUFS / B %.1f LUFS（B − A %+.1f dB）。",
                lufsA, lufsB, lufsB - lufsA)
        } else ""
        val balance = when (balanceEnabled) {
            false -> "SPW 音量平衡已关闭，试听保留原始响度差。可在 SPW 播放设置中开启音量平衡。"
            true -> {
                val applied = String.format(Locale.ROOT, "SPW 音量平衡已开启，试听 ReplayGain 为 A %+.1f dB / B %+.1f dB。",
                    gains.aDb, gains.bDb)
                if (gainA == null || gainB == null) applied + "读取不到宿主增益的曲目使用 0 dB。" else applied
            }
            null -> "暂时无法读取 SPW 音量平衡，试听保留原始响度差。"
        }
        return original + balance
    }
}

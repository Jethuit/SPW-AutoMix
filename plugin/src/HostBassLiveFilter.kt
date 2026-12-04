package automix

import com.sun.jna.Memory
import com.sun.jna.Pointer

internal object HostBassLiveFilter {
    const val FX_TYPE_BQF = 0x10013
    const val FX_TYPE_FREEVERB = 0x10016
    const val FX_PRIORITY = 10
    const val BQF_SIZE = 28L
    const val FREEVERB_SIZE = 28L

    private const val LOW_PASS = 0
    private const val HIGH_PASS = 1
    private const val PEAKING_EQ = 6
    private const val HIGH_SHELF = 8
    private const val ALL_CHANNELS = -1
    private const val BUTTERWORTH_Q = 0.70710677f

    // BASS_BFX_BQF field offsets (7 x 32-bit fields = 28 bytes).
    private const val FILTER_OFFSET = 0L
    private const val CENTER_OFFSET = 4L
    private const val GAIN_OFFSET = 8L
    private const val BANDWIDTH_OFFSET = 12L
    private const val Q_OFFSET = 16L
    private const val SLOPE_OFFSET = 20L
    private const val CHANNEL_OFFSET = 24L

    // BASS_BFX_FREEVERB field offsets (7 x 32-bit fields = 28 bytes).
    private const val DRY_MIX_OFFSET = 0L
    private const val WET_MIX_OFFSET = 4L
    private const val ROOM_SIZE_OFFSET = 8L
    private const val DAMP_OFFSET = 12L
    private const val WIDTH_OFFSET = 16L
    private const val MODE_OFFSET = 20L
    private const val FREEVERB_CHANNEL_OFFSET = 24L

    // Tuned to complement SPW's native 160 Hz low-shelf without overlapping its crossover skirt.
    private const val THREE_BAND_MID_CENTER_HZ = 750f
    private const val THREE_BAND_MID_BANDWIDTH = 2.2f
    private const val THREE_BAND_HIGH_CENTER_HZ = 2400f
    private const val THREE_BAND_HIGH_SLOPE = 1.0f

    // BASS_BFX_BQF has seven 32-bit fields. Mutate the host-allocated buffer in place because SPW's
    // WorkshopMethodAdvice leaves the returned reference unchanged.
    fun writeHighPass(result: Any?, cutoffHz: Double): Boolean {
        val pointer = result as? Pointer ?: return false
        if (pointer is Memory && pointer.size() < BQF_SIZE) return false
        if (pointer.getInt(FILTER_OFFSET) != LOW_PASS) return false
        pointer.setInt(FILTER_OFFSET, HIGH_PASS)
        pointer.setFloat(CENTER_OFFSET, cutoffHz.toFloat())
        pointer.setFloat(GAIN_OFFSET, 0f)
        pointer.setFloat(BANDWIDTH_OFFSET, 0f)
        pointer.setFloat(Q_OFFSET, BUTTERWORTH_Q)
        pointer.setFloat(SLOPE_OFFSET, 0f)
        pointer.setInt(CHANNEL_OFFSET, ALL_CHANNELS)
        return true
    }

    fun writeThreeBandMid(buffer: Memory, gainDb: Double) {
        buffer.setInt(FILTER_OFFSET, PEAKING_EQ)
        buffer.setFloat(CENTER_OFFSET, THREE_BAND_MID_CENTER_HZ)
        buffer.setFloat(GAIN_OFFSET, gainDb.coerceIn(-15.0, 6.0).toFloat())
        buffer.setFloat(BANDWIDTH_OFFSET, THREE_BAND_MID_BANDWIDTH)
        buffer.setFloat(Q_OFFSET, 0f)
        buffer.setFloat(SLOPE_OFFSET, 0f)
        buffer.setInt(CHANNEL_OFFSET, ALL_CHANNELS)
    }

    fun writeThreeBandHigh(buffer: Memory, gainDb: Double) {
        buffer.setInt(FILTER_OFFSET, HIGH_SHELF)
        buffer.setFloat(CENTER_OFFSET, THREE_BAND_HIGH_CENTER_HZ)
        buffer.setFloat(GAIN_OFFSET, gainDb.coerceIn(-15.0, 6.0).toFloat())
        buffer.setFloat(BANDWIDTH_OFFSET, 0f)
        buffer.setFloat(Q_OFFSET, 0f)
        buffer.setFloat(SLOPE_OFFSET, THREE_BAND_HIGH_SLOPE)
        buffer.setInt(CHANNEL_OFFSET, ALL_CHANNELS)
    }

    fun writeFreeverb(buffer: Memory, wet: Double, effect: TransitionEffect) {
        val roomSize = when (effect) {
            TransitionEffect.ReverbMidFade -> 0.72f
            TransitionEffect.ReverbEndCut -> 0.66f
            TransitionEffect.ReverbEndFade -> 0.80f
            else -> 0.70f
        }
        val wetMix = (wet.coerceIn(0.0, 1.0) * 0.55).toFloat()
        buffer.setFloat(DRY_MIX_OFFSET, 1.0f)
        buffer.setFloat(WET_MIX_OFFSET, wetMix)
        buffer.setFloat(ROOM_SIZE_OFFSET, roomSize)
        buffer.setFloat(DAMP_OFFSET, 0.45f)
        buffer.setFloat(WIDTH_OFFSET, 1.0f)
        buffer.setInt(MODE_OFFSET, 0)
        buffer.setInt(FREEVERB_CHANNEL_OFFSET, ALL_CHANNELS)
    }
}

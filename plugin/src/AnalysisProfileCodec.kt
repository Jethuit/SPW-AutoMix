package automix

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import kotlin.math.ceil
import kotlin.math.roundToInt

internal const val MAX_CACHED_PROFILE_SECONDS = 2 * 60 * 60
internal const val MAX_CACHED_WAVEFORM_BUCKETS = 2 * DspPcm.TRACK_LIMIT_SECONDS * 50

// Early caches may omit the last partial two-second window. Preserve it as-is in the archive only.
internal fun completeLoudness(duration: Double, levels: DoubleArray): Boolean =
    duration <= 1.0 || duration > DspPcm.TRACK_LIMIT_SECONDS || levels.size >= ceil(duration / 2.0).toInt()

internal class ProfileAudio(
    val duration: Double, val lufs: Double, val levels: DoubleArray,
    val key: DspTonality.Key?, val intro: DspTonality.Key?, val outro: DspTonality.Key?
) {
    fun valid(allowIncomplete: Boolean) = duration > 0.0 && duration <= MAX_CACHED_PROFILE_SECONDS &&
        lufs.isFinite() && (allowIncomplete || completeLoudness(duration, levels))
}

internal object AnalysisProfileCodec {
    private const val ESCAPE = 65535
    private const val MAX_BEATS = MAX_CACHED_PROFILE_SECONDS * 5 + 1

    fun audio(profile: DspProfile): ByteArray {
        val buffer = ByteArrayOutputStream()
        DataOutputStream(buffer).use { output ->
            output.writeDouble(profile.duration)
            output.writeDouble(profile.lufs)
            output.writeArray(profile.lufs2s)
            output.writeKey(profile.keyName, profile.camelot)
            output.writeKey(profile.introKey?.name, profile.introKey?.camelot)
            output.writeKey(profile.outroKey?.name, profile.outroKey?.camelot)
        }
        return AnalysisBlock.AUDIO.pack(buffer.toByteArray())
    }

    fun beats(profile: DspProfile): ByteArray {
        val buffer = ByteArrayOutputStream()
        DataOutputStream(buffer).use { output ->
            output.writeDouble(profile.bpm)
            output.writeDouble(profile.bpmConfidence)
            output.writeTimes(profile.beats)
            output.writeTimes(profile.downbeats)
            output.writeArray(profile.lowRatio1s)
            output.writeDouble(profile.lowRatioHead)
            output.writeDouble(profile.lowRatioTail)
            output.writeDouble(profile.introBpm ?: Double.NaN)
            output.writeDouble(profile.outroBpm ?: Double.NaN)
            output.writeUTF(profile.analyzer)
            output.writeUTF(profile.beatCoverage.name)
        }
        return AnalysisBlock.BEATS.pack(buffer.toByteArray())
    }

    private fun DataOutputStream.writeKey(name: String?, camelot: String?) {
        writeBoolean(name != null && camelot != null)
        if (name != null && camelot != null) {
            writeUTF(name)
            writeUTF(camelot)
        }
    }

    private fun DataInputStream.readKey() = if (readBoolean()) DspTonality.Key(readUTF(), readUTF()) else null

    private fun DataOutputStream.writeArray(values: DoubleArray) {
        writeInt(values.size)
        values.forEach(::writeDouble)
    }

    private fun DataInputStream.readArray(limit: Int): DoubleArray {
        val count = readInt()
        require(count in 0..limit)
        return DoubleArray(count) { readDouble().also { require(it.isFinite()) } }
    }

    // A long pause or a sub-millisecond point gets an exact double. Both sides resume from its rounded timestamp.
    private fun DataOutputStream.writeTimes(times: DoubleArray) {
        writeInt(times.size)
        var previous = 0
        for (time in times) {
            val millis = (time * 1000).roundToInt()
            val delta = millis - previous
            if (delta in 0 until ESCAPE && (millis / 1000.0).toBits() == time.toBits()) {
                writeShort(delta)
            } else {
                writeShort(ESCAPE)
                writeDouble(time)
            }
            previous = millis
        }
    }

    private fun DataInputStream.readTimes(): DoubleArray {
        val count = readInt()
        require(count in 0..MAX_BEATS)
        var previous = 0
        return DoubleArray(count) {
            val delta = readUnsignedShort()
            if (delta == ESCAPE) {
                val time = readDouble()
                require(time.isFinite())
                previous = (time * 1000).roundToInt()
                time
            } else {
                previous += delta
                previous / 1000.0
            }
        }
    }

    fun decode(audio: ByteArray, beats: ByteArray, allowIncomplete: Boolean = false): DspProfile? {
        // A newly analyzed engine can share its binary audio block with older JSON beat grids.
        return try {
            if (audio.isJson() && beats.isJson()) {
                val fields = LegacyAnalysisJson.parse(audio.decodeToString()) ?: return null
                val timing = LegacyAnalysisJson.parse(beats.decodeToString()) ?: return null
                return LegacyAnalysisJson.readProfile(kotlinx.serialization.json.JsonObject(fields + timing), allowIncomplete)
            }
            val common = if (audio.isJson()) {
                val json = LegacyAnalysisJson.parse(audio.decodeToString()) ?: return null
                LegacyAnalysisJson.readAudio(json) ?: return null
            } else {
                val input = DataInputStream((AnalysisBlock.AUDIO.unpack(audio) ?: return null).inputStream())
                val fields = ProfileAudio(input.readDouble(), input.readDouble(),
                    input.readArray(MAX_CACHED_PROFILE_SECONDS / 2 + 1), input.readKey(), input.readKey(), input.readKey())
                require(input.available() == 0)
                fields
            }
            if (!common.valid(allowIncomplete)) return null
            if (beats.isJson()) {
                val json = LegacyAnalysisJson.parse(beats.decodeToString()) ?: return null
                return LegacyAnalysisJson.readBeats(json, common)
            }
            val timing = DataInputStream((AnalysisBlock.BEATS.unpack(beats) ?: return null).inputStream())
            val profile = DspProfile(
                common.duration, timing.readDouble(), timing.readDouble(), timing.readTimes(), timing.readTimes(),
                common.key?.name, common.key?.camelot, common.lufs, common.levels,
                timing.readArray(MAX_CACHED_PROFILE_SECONDS + 1),
                timing.readDouble(), timing.readDouble(),
                introBpm = timing.readDouble().takeUnless { it.isNaN() },
                outroBpm = timing.readDouble().takeUnless { it.isNaN() },
                analyzer = timing.readUTF(), introKey = common.intro, outroKey = common.outro,
                beatCoverage = BeatCoverage.valueOf(timing.readUTF())
            )
            require(timing.available() == 0)
            require(profile.bpm in 30.0..300.0 && profile.bpmConfidence.isFinite())
            require(profile.lowRatioHead.isFinite() && profile.lowRatioTail.isFinite())
            require(profile.introBpm == null || profile.introBpm in 30.0..300.0)
            require(profile.outroBpm == null || profile.outroBpm in 30.0..300.0)
            profile
        } catch (_: IOException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private fun ByteArray.isJson() = firstOrNull { it.toInt() > 32 } == '{'.code.toByte()

    fun encodeWaveform(wave: DspWaveform): ByteArray {
        val bands = arrayOf(wave.peaks, wave.low, wave.mid, wave.high)
        val size = wave.peaks.size
        return ByteArray(size * bands.size) { bands[it / size][it % size].toByte() }
    }

    fun decodeWaveform(blob: ByteArray): DspWaveform? {
        val size = blob.size / 4
        if (size !in 1..MAX_CACHED_WAVEFORM_BUCKETS || blob.size != size * 4) return null
        fun band(index: Int) = IntArray(size) { blob[index * size + it].toInt() and 0xff }
        return DspWaveform(band(0), band(1), band(2), band(3))
    }
}

package automix

import kotlinx.serialization.json.JsonObject

/** A hash-only legacy entry can outlive its audio file. Keep the exact original if it cannot round-trip. */
internal data class LegacyRecord(
    val encoding: Int,
    val data: ByteArray,
    val timing: ByteArray? = null,
    val waveform: ByteArray? = null
) {
    fun profile(allowIncomplete: Boolean = false): DspProfile? {
        if (encoding >= PROFILE) return AnalysisProfileCodec.decode(data, timing ?: return null, allowIncomplete)
        val json = LegacyAnalysisJson.parse(data.decodeToString()) ?: return null
        return LegacyAnalysisJson.readProfile(json["analysis"] as? JsonObject ?: json)
    }

    fun wave(): DspWaveform? {
        if (encoding < PROFILE) {
            val json = LegacyAnalysisJson.parse(data.decodeToString()) ?: return null
            return LegacyAnalysisJson.readWaveform(json)
        }
        val raw = AnalysisBlock.WAVE.unpack(waveform ?: return null) ?: return null
        return AnalysisProfileCodec.decodeWaveform(raw)
    }

    fun original(): ByteArray? {
        if (encoding == RAW) return data
        if (encoding == MIX) return AnalysisBlock.MIX.unpack(data)
        val profile = profile(allowIncomplete = true) ?: return null
        val wave = if (waveform == null) null else wave() ?: return null
        return LegacyAnalysisJson.restore(profile, wave, encoding and SCOPE != 0, encoding and ANALYZER != 0)
            .toString().encodeToByteArray()
    }

    companion object {
        const val RAW = 0
        private const val MIX = 1
        private const val PROFILE = 2
        private const val SCOPE = 4
        private const val ANALYZER = 8

        fun convert(name: String, raw: ByteArray): LegacyRecord = try {
            convertChecked(name, raw)
        } catch (_: java.io.UTFDataFormatException) {
            LegacyRecord(RAW, raw)
        } catch (_: IllegalArgumentException) {
            LegacyRecord(RAW, raw)
        }

        private fun convertChecked(name: String, raw: ByteArray): LegacyRecord {
            val fallback = LegacyRecord(RAW, raw)
            val result = if (name.endsWith(".mix")) {
                LegacyRecord(MIX, AnalysisBlock.MIX.pack(raw))
            } else {
                val json = LegacyAnalysisJson.parse(raw.decodeToString()) ?: return fallback
                val fields = json["analysis"] as? JsonObject ?: json
                val profile = LegacyAnalysisJson.readProfile(fields, allowIncomplete = true) ?: return fallback
                val wave = if (fields === json) null else LegacyAnalysisJson.readWaveform(json) ?: return fallback
                var flags = PROFILE
                if ("beat_scope" in fields) flags = flags or SCOPE
                if ("analyzer" in fields) flags = flags or ANALYZER
                LegacyRecord(flags, AnalysisProfileCodec.audio(profile), AnalysisProfileCodec.beats(profile),
                    wave?.let { AnalysisBlock.WAVE.pack(AnalysisProfileCodec.encodeWaveform(it)) })
            }
            return if (raw.contentEquals(result.original())) result else fallback
        }
    }
}

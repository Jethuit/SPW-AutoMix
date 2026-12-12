package automix

import kotlinx.serialization.json.*

/** JSON is only used for importing previous formats and confirming the conversion is reversible. */
internal object LegacyAnalysisJson {
    fun parse(data: String): JsonObject? = try {
        Json.parseToJsonElement(data) as? JsonObject
    } catch (_: IllegalArgumentException) {
        null
    }

    private fun JsonObject.number(key: String) =
        getValue(key).jsonPrimitive.double.also { require(it.isFinite()) }

    private fun JsonObject.doubles(key: String, maxSize: Int): DoubleArray {
        val array = getValue(key).jsonArray
        require(array.size <= maxSize)
        return DoubleArray(array.size) { index ->
            array[index].jsonPrimitive.double.also { require(it.isFinite()) }
        }
    }

    private fun JsonObject.key(label: String): DspTonality.Key? {
        val fields = this[label] as? JsonObject ?: return null
        val name = fields["name"]?.jsonPrimitive?.contentOrNull ?: return null
        val camelot = fields["camelot"]?.jsonPrimitive?.contentOrNull ?: return null
        return DspTonality.Key(name, camelot)
    }

    private inline fun <T> readFields(block: () -> T): T? = try {
        block()
    } catch (_: IllegalArgumentException) {
        null
    } catch (_: NoSuchElementException) {
        null
    }

    fun readAudio(json: JsonObject): ProfileAudio? = readFields {
        ProfileAudio(json.number("duration"), json.number("lufs"),
            json.doubles("lufs_2s", MAX_CACHED_PROFILE_SECONDS / 2 + 1),
            json.key("key"), json.key("intro_key"), json.key("outro_key"))
    }

    fun readProfile(json: JsonObject?, allowIncomplete: Boolean = false): DspProfile? {
        if (json == null) return null
        val audio = readAudio(json) ?: return null
        if (!audio.valid(allowIncomplete)) return null
        return readBeats(json, audio)
    }

    fun readBeats(json: JsonObject, audio: ProfileAudio): DspProfile? = readFields {
        fun tempo(key: String) = (json[key] as? JsonPrimitive)?.doubleOrNull?.takeIf { it in 30.0..300.0 }
        DspProfile(
            audio.duration, json.number("bpm").also { require(it in 30.0..300.0) }, json.number("bpm_confidence"),
            json.doubles("beats", MAX_CACHED_PROFILE_SECONDS * 5 + 1),
            json.doubles("downbeats", MAX_CACHED_PROFILE_SECONDS * 5 + 1),
            audio.key?.name, audio.key?.camelot, audio.lufs, audio.levels,
            json.doubles("low_ratio_1s", MAX_CACHED_PROFILE_SECONDS + 1),
            json.number("low_ratio_head"), json.number("low_ratio_tail"),
            introBpm = tempo("intro_bpm"), outroBpm = tempo("outro_bpm"),
            analyzer = (json["analyzer"] as? JsonPrimitive)?.contentOrNull ?: "dsp",
            introKey = audio.intro, outroKey = audio.outro,
            beatCoverage = BeatCoverage.entries.firstOrNull {
                it.name == (json["beat_scope"] as? JsonPrimitive)?.contentOrNull
            } ?: BeatCoverage.Full
        )
    }

    fun readWaveform(json: JsonObject): DspWaveform? {
        fun ints(key: String): IntArray? {
            val array = json[key] as? JsonArray ?: return null
            if (array.size > MAX_CACHED_WAVEFORM_BUCKETS) return null
            val values = IntArray(array.size)
            for ((i, item) in array.withIndex()) {
                values[i] = (item as? JsonPrimitive)?.intOrNull?.takeIf { it in 0..255 } ?: return null
            }
            return values
        }
        val peaks = ints("peaks")?.takeIf { it.isNotEmpty() } ?: return null
        val low = ints("low") ?: return null
        val mid = ints("mid") ?: return null
        val high = ints("high") ?: return null
        if (low.size != peaks.size || mid.size != peaks.size || high.size != peaks.size) return null
        return DspWaveform(peaks, low, mid, high)
    }

    private fun DoubleArray.json() = JsonArray(map(::JsonPrimitive))

    private fun DspProfile.json(hasScope: Boolean, hasAnalyzer: Boolean) = buildJsonObject {
        put("duration", duration)
        put("bpm", bpm)
        put("bpm_confidence", bpmConfidence)
        put("beats", beats.json())
        put("downbeats", downbeats.json())
        put("key", if (keyName == null || camelot == null) JsonNull else buildJsonObject {
            put("name", keyName)
            put("camelot", camelot)
        })
        put("lufs", lufs)
        put("lufs_2s", lufs2s.json())
        put("low_ratio_1s", lowRatio1s.json())
        put("low_ratio_head", lowRatioHead)
        put("low_ratio_tail", lowRatioTail)
        introKey?.let { key -> put("intro_key", buildJsonObject {
            put("name", key.name)
            put("camelot", key.camelot)
        }) }
        outroKey?.let { key -> put("outro_key", buildJsonObject {
            put("name", key.name)
            put("camelot", key.camelot)
        }) }
        if (hasScope) put("beat_scope", beatCoverage.name)
        introBpm?.let { put("intro_bpm", it) }
        outroBpm?.let { put("outro_bpm", it) }
        if (hasAnalyzer) put("analyzer", analyzer)
    }

    fun restore(profile: DspProfile, wave: DspWaveform?, scope: Boolean, analyzer: Boolean): JsonObject {
        val analysis = profile.json(scope, analyzer)
        if (wave == null) return analysis
        return buildJsonObject {
            put("analysis", analysis)
            put("peaks", JsonArray(wave.peaks.map(::JsonPrimitive)))
            put("low", JsonArray(wave.low.map(::JsonPrimitive)))
            put("mid", JsonArray(wave.mid.map(::JsonPrimitive)))
            put("high", JsonArray(wave.high.map(::JsonPrimitive)))
        }
    }
}

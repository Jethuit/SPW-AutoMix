package automix

import kotlinx.serialization.json.*
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.TimeUnit
import kotlin.math.ceil

internal data class DspTrack(val profile: DspProfile, val waveform: DspWaveform)

internal class DspTrackCache(
    private val directory: Path,
    private val ffmpeg: () -> String,
    private val beatModel: BeatModelWorker? = null,
    private val analysisMode: () -> AnalysisAlgorithm = { AnalysisAlgorithm.Legacy }
) {
    private data class CacheKey(val source: Source, val mode: AnalysisAlgorithm)

    data class Source(val path: Path, val size: Long, val modifiedNanos: Long) {
        fun key(version: String): String {
            // Preserve Python's JSON escaping and separators when looking up an existing v4 cache.
            val quoted = JsonPrimitive(path.toString()).toString()
            val escaped = buildString {
                for (char in quoted) {
                    if (char < '\u007f') append(char)
                    else append("\\u").append(char.code.toString(16).padStart(4, '0'))
                }
            }
            val id = "[$escaped, $size, $modifiedNanos, \"$version\"]"
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(id.toByteArray(Charsets.UTF_8)))
        }
    }

    private val profiles = object : LinkedHashMap<CacheKey, DspProfile>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<CacheKey, DspProfile>) = size > 128
    }
    private val mixFeatures = object : LinkedHashMap<CacheKey, DspMixFeatures>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<CacheKey, DspMixFeatures>) = size > 24
    }

    private val waveforms = object : LinkedHashMap<Source, DspWaveform>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Source, DspWaveform>) = size > 8
    }

    private data class Paths(val profile: Path, val waveform: Path)

    private fun effectiveMode(): AnalysisAlgorithm =
        if (analysisMode() == AnalysisAlgorithm.Ai && beatModel != null) AnalysisAlgorithm.Ai else AnalysisAlgorithm.Legacy

    private fun profileVersion(mode: AnalysisAlgorithm): String =
        if (mode == AnalysisAlgorithm.Ai) AI_PROFILE_VERSION else LEGACY_PROFILE_VERSION

    private fun mixVersion(mode: AnalysisAlgorithm): String =
        if (mode == AnalysisAlgorithm.Ai) AI_MIX_VERSION else LEGACY_MIX_VERSION

    fun source(path: String): Source {
        val original = Path.of(path).toRealPath()
        val attrs = Files.readAttributes(original, BasicFileAttributes::class.java)
        require(attrs.isRegularFile) { "找不到可分析的音频文件" }
        return Source(original, attrs.size(), attrs.lastModifiedTime().to(TimeUnit.NANOSECONDS))
    }

    private fun paths(source: Source, version: String): Paths {
        val key = source.key(version)
        return Paths(directory.resolve("$key.profile.json"), directory.resolve("$key.json"))
    }

    fun profile(path: String): DspProfile {
        val track = source(path)
        val mode = effectiveMode()
        return cachedProfile(track, mode) ?: analyze(track, mode)
    }

    fun cachedProfile(path: String): DspProfile? {
        val track = try {
            source(path)
        } catch (_: IOException) {
            return null
        } catch (_: IllegalArgumentException) {
            return null
        }
        return cachedProfile(track, effectiveMode())
    }

    private fun cachedProfile(track: Source, mode: AnalysisAlgorithm): DspProfile? {
        val key = CacheKey(track, mode)
        synchronized(profiles) { profiles[key] }?.let { return it }
        val profile = readCachedProfile(track, mode) ?: return null
        synchronized(profiles) { profiles[key] = profile }
        return profile
    }

    private fun readCachedProfile(track: Source, mode: AnalysisAlgorithm): DspProfile? {
        val candidates = if (mode == AnalysisAlgorithm.Ai) {
            listOf(paths(track, AI_PROFILE_VERSION))
        } else {
            listOf(paths(track, LEGACY_PROFILE_VERSION), paths(track, "analysis-wave-v4"))
        }
        for (entry in candidates) {
            readProfile(readJson(entry.profile, PROFILE_CACHE_BYTES))?.takeIf { shouldCache(mode, it) }?.let { return it }
            readProfile(readJson(entry.waveform, WAVEFORM_CACHE_BYTES)?.get("analysis") as? JsonObject)
                ?.takeIf { shouldCache(mode, it) }?.let { return it }
        }
        return null
    }

    private fun readAnyCachedWaveform(track: Source): DspWaveform? {
        for (version in listOf(AI_PROFILE_VERSION, "analysis-wave-v6", LEGACY_PROFILE_VERSION, "analysis-wave-v4")) {
            val json = readJson(paths(track, version).waveform, WAVEFORM_CACHE_BYTES) ?: continue
            readWaveform(json)?.let { return it }
        }
        return null
    }

    private fun shouldCache(mode: AnalysisAlgorithm, profile: DspProfile): Boolean =
        mode != AnalysisAlgorithm.Ai || profile.analyzer != "dsp"

    fun track(path: String): DspTrack {
        val track = source(path)
        val mode = effectiveMode()
        val key = CacheKey(track, mode)
        synchronized(waveforms) { waveforms[track] }?.let { wave ->
            cachedProfile(track, mode)?.let { return DspTrack(it, wave) }
        }
        val target = paths(track, profileVersion(mode))
        val fullCandidates = if (mode == AnalysisAlgorithm.Ai) {
            listOf(target)
        } else {
            listOf(target, paths(track, "analysis-wave-v4"))
        }
        for (entry in fullCandidates) {
            val json = readJson(entry.waveform, WAVEFORM_CACHE_BYTES) ?: continue
            val profile = readProfile(json["analysis"] as? JsonObject) ?: continue
            if (!shouldCache(mode, profile)) continue
            val wave = readWaveform(json) ?: continue
            val current = synchronized(profiles) { profiles.getOrPut(key) { profile } }
            synchronized(waveforms) { waveforms[track] = wave }
            return DspTrack(current, wave)
        }
        val profile = cachedProfile(track, mode) ?: analyze(track, mode)
        val waveform = readAnyCachedWaveform(track)
            ?: DspAnalysis.waveform(DspPcm.read(ffmpeg(), track.path.toString(), 16_000, 1))
        require(waveform.peaks.isNotEmpty()) { "未解码出可分析的波形" }
        if (shouldCache(mode, profile)) {
            write(track, target.waveform, buildJsonObject {
                put("analysis", profile.json())
                put("peaks", waveform.peaks.json())
                put("low", waveform.low.json())
                put("mid", waveform.mid.json())
                put("high", waveform.high.json())
            })
        }
        synchronized(waveforms) { waveforms[track] = waveform }
        return DspTrack(profile, waveform)
    }

    fun mix(path: String): Pair<DspProfile, DspMixFeatures> {
        val track = source(path)
        val mode = effectiveMode()
        val key = CacheKey(track, mode)
        val existing = cachedProfile(track, mode)
        val target = mixPath(track, mixVersion(mode))
        if (existing != null) {
            val stored = synchronized(mixFeatures) { mixFeatures[key] }?.takeIf { it.loudness100ms != null }
                ?: readMix(target, existing, withLoudness = true)
            if (stored != null) {
                synchronized(mixFeatures) { mixFeatures[key] = stored }
                return existing to stored
            }
        }
        val samples = decodeProfile(track)
        val profile = existing ?: analyze(track, mode, samples)
        val features = DspMixAnalysis.extract(samples, profile)
        if (shouldCache(mode, profile)) {
            writeAtomic(track, target) { temp ->
                DataOutputStream(Files.newOutputStream(temp).buffered()).use { output ->
                    output.writeInt(features.times.size)
                    output.writeDouble(features.audibleStart)
                    output.writeDouble(features.audibleEnd)
                    features.times.forEach(output::writeDouble)
                    features.descriptors.forEach(output::writeFloat)
                    features.boundaries.forEach(output::writeFloat)
                    features.drops.forEach(output::writeFloat)
                    val levels = checkNotNull(features.loudness100ms)
                    output.writeInt(levels.size)
                    levels.forEach(output::writeFloat)
                }
            }
            synchronized(mixFeatures) { mixFeatures[key] = features }
        }
        return profile to features
    }

    fun cachedMix(path: String): Pair<DspProfile, DspMixFeatures?>? {
        val track = try {
            source(path)
        } catch (_: IOException) {
            return null
        } catch (_: IllegalArgumentException) {
            return null
        }
        val mode = effectiveMode()
        val key = CacheKey(track, mode)
        val profile = cachedProfile(track, mode) ?: return null
        val features = synchronized(mixFeatures) { mixFeatures[key] }
            ?: readMix(mixPath(track, mixVersion(mode)), profile, withLoudness = true)
            ?: if (mode == AnalysisAlgorithm.Legacy) readMix(mixPath(track, "mix-features-v1"), profile, withLoudness = false) else null
        if (features != null) synchronized(mixFeatures) { mixFeatures[key] = features }
        return profile to features
    }

    private fun mixPath(source: Source, version: String) = directory.resolve("${source.key(version)}.mix")

    private fun readMix(path: Path, profile: DspProfile, withLoudness: Boolean): DspMixFeatures? {
        return try {
            checkDspInterrupted()
            val bytes = Files.size(path)
            if (bytes > 1024 * 1024) return null
            DataInputStream(Files.newInputStream(path).buffered()).use { input ->
                val count = input.readInt()
                val width = DspMixFeatures.WIDTH
                if (count !in 1..5001) return null
                val baseBytes = 20L + count * (8 + 4 * (width + 2))
                if (withLoudness && bytes < baseBytes + 8 || !withLoudness && bytes != baseBytes) return null
                val first = input.readDouble()
                val last = input.readDouble()
                if (first !in 0.0..profile.duration || last !in first..profile.duration) return null
                val times = DoubleArray(count) { input.readDouble() }
                if (times.indices.any { times[it] !in 0.0..profile.duration ||
                        it > 0 && times[it] <= times[it - 1] }) return null
                if (profile.beats.size >= 2 && !DspMixAnalysis.featureGrid(profile).contentEquals(times)) return null
                fun values(size: Int) = FloatArray(size) { input.readFloat().also { require(it in 0f..1.001f) } }
                val descriptors = values(count * width)
                val boundaries = values(count)
                val drops = values(count)
                val levels = if (withLoudness) {
                    val size = input.readInt()
                    if (size !in 1..(DspPcm.TRACK_LIMIT_SECONDS * 10 + 1) || bytes != baseBytes + 4 + size * 4L ||
                        kotlin.math.abs(size - profile.duration * 10) > 1.02) return null
                    FloatArray(size) { input.readFloat().also { require(it in -125f..48f) } }
                } else null
                DspMixFeatures(times, descriptors, boundaries, drops, first, last, levels)
            }
        } catch (_: IOException) {
            checkDspInterrupted()
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private fun decodeProfile(source: Source) = DspPcm.read(ffmpeg(), source.path.toString(), 22_050, 1)

    private fun analyze(
        source: Source,
        mode: AnalysisAlgorithm,
        samples: FloatArray = decodeProfile(source)
    ): DspProfile {
        val worker = if (mode == AnalysisAlgorithm.Ai) beatModel else null
        val profile = DspAnalysis.profile(samples, worker)
        require(profile.duration > 0.0) { "未解码出可分析的音频" }
        // Never persist a DSP fallback result under the AI cache version so transient AI errors can retry.
        if (shouldCache(mode, profile)) {
            write(source, paths(source, profileVersion(mode)).profile, profile.json())
            synchronized(profiles) { profiles[CacheKey(source, mode)] = profile }
        }
        return profile
    }

    private fun write(track: Source, path: Path, value: JsonObject) =
        writeAtomic(track, path) { Files.writeString(it, value.toString()) }

    private fun writeAtomic(track: Source, path: Path, fill: (Path) -> Unit) {
        if (Thread.interrupted()) throw InterruptedException()
        require(source(track.path.toString()) == track) { "分析期间音频文件已改变" }
        Files.createDirectories(directory)
        val temporary = Files.createTempFile(directory, "analysis-", ".tmp")
        try {
            fill(temporary)
            checkDspInterrupted()
            require(source(track.path.toString()) == track) { "分析期间音频文件已改变" }
            try {
                Files.move(temporary, path, ATOMIC_MOVE, REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temporary, path, REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(temporary)
        }
    }

    private fun readJson(path: Path, maxBytes: Int): JsonObject? {
        return try {
            checkDspInterrupted()
            if (Files.size(path) > maxBytes) return null
            val data = Files.newInputStream(path).use { it.readNBytes(maxBytes + 1) }
            if (data.size > maxBytes) return null
            checkDspInterrupted()
            Json.parseToJsonElement(data.toString(Charsets.UTF_8)) as? JsonObject
        } catch (_: IOException) {
            checkDspInterrupted()
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private fun readProfile(json: JsonObject?): DspProfile? {
        if (json == null) return null
        return try {
            fun number(key: String) = json.getValue(key).jsonPrimitive.double.also { require(it.isFinite()) }
            fun doubles(key: String, maxSize: Int): DoubleArray {
                val array = json.getValue(key).jsonArray
                require(array.size <= maxSize)
                return DoubleArray(array.size) { index ->
                    array[index].jsonPrimitive.double.also { require(it.isFinite()) }
                }
            }
            val duration = number("duration").takeIf { it > 0.0 && it <= MAX_CACHED_PROFILE_SECONDS } ?: return null
            val bpm = number("bpm").takeIf { it in 30.0..300.0 } ?: return null
            val loudness = doubles("lufs_2s", MAX_CACHED_PROFILE_SECONDS / 2 + 1)
            // Refresh incomplete older profiles when a full analysis fits the current decode limit.
            if (duration > 1.0 && duration <= DspPcm.TRACK_LIMIT_SECONDS && loudness.size < ceil(duration / 2.0).toInt()) {
                return null
            }
            val key = json["key"] as? JsonObject
            val introBpm = (json["intro_bpm"] as? JsonPrimitive)?.doubleOrNull?.takeIf { it.isFinite() && it in 30.0..300.0 }
            val outroBpm = (json["outro_bpm"] as? JsonPrimitive)?.doubleOrNull?.takeIf { it.isFinite() && it in 30.0..300.0 }
            val analyzer = (json["analyzer"] as? JsonPrimitive)?.contentOrNull ?: "dsp"
            DspProfile(
                duration, bpm, number("bpm_confidence"), doubles("beats", MAX_CACHED_PROFILE_SECONDS * 5 + 1),
                doubles("downbeats", MAX_CACHED_PROFILE_SECONDS * 5 + 1),
                key?.get("name")?.jsonPrimitive?.contentOrNull,
                key?.get("camelot")?.jsonPrimitive?.contentOrNull,
                number("lufs"), loudness,
                doubles("low_ratio_1s", MAX_CACHED_PROFILE_SECONDS + 1),
                number("low_ratio_head"), number("low_ratio_tail"),
                introBpm = introBpm, outroBpm = outroBpm, analyzer = analyzer
            )
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: NoSuchElementException) {
            null
        }
    }

    private fun readWaveform(json: JsonObject): DspWaveform? {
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

    private fun IntArray.json() = JsonArray(map(::JsonPrimitive))
    private fun DoubleArray.json() = JsonArray(map(::JsonPrimitive))

    private fun DspProfile.json() = buildJsonObject {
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
        introBpm?.let { put("intro_bpm", it) }
        outroBpm?.let { put("outro_bpm", it) }
        put("analyzer", analyzer)
    }

    private companion object {
        const val AI_PROFILE_VERSION = "analysis-wave-v7"
        const val LEGACY_PROFILE_VERSION = "analysis-wave-v5"
        const val AI_MIX_VERSION = "mix-features-v4"
        const val LEGACY_MIX_VERSION = "mix-features-v2"
        const val PROFILE_CACHE_BYTES = 512 * 1024
        const val WAVEFORM_CACHE_BYTES = 2 * 1024 * 1024
        // Retain valid larger legacy entries while bounding parsed arrays before reusing them.
        const val MAX_CACHED_PROFILE_SECONDS = 2 * 60 * 60
        const val MAX_CACHED_WAVEFORM_BUCKETS = 2 * DspPcm.TRACK_LIMIT_SECONDS * 50
    }
}

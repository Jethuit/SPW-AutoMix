package automix

import kotlinx.serialization.json.*
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.lang.ref.SoftReference
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.math.ceil

internal data class DspTrack(val profile: DspProfile, val waveform: DspWaveform)

internal class DspTrackCache(
    private val directory: Path,
    private val beatModel: (AnalysisPriority) -> BeatModelWorker? = { null },
    private val analysisMode: () -> AnalysisAlgorithm = { AnalysisAlgorithm.Legacy },
    private val decode: (String) -> FloatArray = { DspPcm.read(it, DspLogMel.SAMPLE_RATE, 1) }
) : AutoCloseable {
    private data class CacheKey(
        val source: Source, val mode: AnalysisAlgorithm, val coverage: BeatCoverage = BeatCoverage.Full
    ) {
        val slot get() = "${mode.name}.v2.${coverage.name}"
    }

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

    private val database = TrackAnalysisDatabase(directory.resolve("tracks.sqlite3"))
    private val hasLegacyProfiles by lazy {
        Files.isDirectory(directory) && Files.newDirectoryStream(directory, "*.json").use { it.iterator().hasNext() }
    }
    private val scheduler = TrackAnalysisScheduler<CacheKey, DspTrackAnalysis>()
    private val recent = object : LinkedHashMap<CacheKey, DspTrackAnalysis>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<CacheKey, DspTrackAnalysis>) = size > 12
    }

    private val preparing = ConcurrentHashMap<Source, FutureTask<DspAnalysis.Prepared>>()
    private val prepared = object : LinkedHashMap<Source, SoftReference<DspAnalysis.Prepared>>(4, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Source, SoftReference<DspAnalysis.Prepared>>) = size > 2
    }

    fun source(path: String): Source {
        val original = Path.of(path).toRealPath()
        val attrs = Files.readAttributes(original, BasicFileAttributes::class.java)
        require(attrs.isRegularFile) { "找不到可分析的音频文件" }
        return Source(original, attrs.size(), attrs.lastModifiedTime().to(TimeUnit.NANOSECONDS))
    }

    private fun sourceOrNull(path: String): Source? = try {
        source(path)
    } catch (_: IOException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    private fun key(path: String, coverage: BeatCoverage): CacheKey {
        val mode = analysisMode()
        return CacheKey(source(path), mode, if (mode == AnalysisAlgorithm.Ai) coverage else BeatCoverage.Full)
    }

    fun profile(
        path: String, priority: AnalysisPriority = AnalysisPriority.Editor, coverage: BeatCoverage = BeatCoverage.Full
    ): DspProfile {
        val key = key(path, coverage)
        return try {
            full(key, priority).profile
        } catch (failure: IOException) {
            if (failure is AudioRuntimeException) throw failure
            cachedProfile(key) ?: throw failure
        }
    }

    fun cachedProfile(path: String): DspProfile? =
        sourceOrNull(path)?.let { cachedProfile(CacheKey(it, analysisMode())) }

    private fun cachedProfile(key: CacheKey): DspProfile? {
        val root = key.copy(coverage = BeatCoverage.Full)
        return synchronized(recent) { recent[root]?.profile ?: recent[key]?.profile }
            ?: parseProfile(database.profile(root.source, root.slot))
            ?: parseProfile(database.profile(key.source, key.mode.name))
            ?: legacyProfile(key)
    }

    fun mix(
        path: String, priority: AnalysisPriority = AnalysisPriority.Editor, coverage: BeatCoverage = BeatCoverage.Full
    ): Pair<DspProfile, DspMixFeatures> {
        val result = full(key(path, coverage), priority)
        return result.profile to result.mix
    }

    fun trackAndMix(path: String, coverage: BeatCoverage = BeatCoverage.Full): Pair<DspTrack, DspMixFeatures?> {
        val key = key(path, coverage)
        try {
            val result = full(key, AnalysisPriority.Editor)
            return DspTrack(result.profile, result.waveform) to result.mix
        } catch (failure: IOException) {
            if (failure is AudioRuntimeException) throw failure
            val profile = cachedProfile(key) ?: throw failure
            val wave = database.entry(key.source, key.mode.name)?.waveform?.let(::decodeWaveform)
                ?: legacyWaveform(key.source) ?: throw failure
            return DspTrack(profile, wave) to cachedMix(key)?.second
        }
    }

    fun cachedMix(path: String): Pair<DspProfile, DspMixFeatures?>? =
        sourceOrNull(path)?.let { cachedMix(CacheKey(it, analysisMode())) }

    private fun cachedMix(key: CacheKey): Pair<DspProfile, DspMixFeatures?>? {
        val root = key.copy(coverage = BeatCoverage.Full)
        readCached(root)?.let { return it.profile to it.mix }
        val stored = database.entry(key.source, key.mode.name)
        val profile = parseProfile(stored?.profile) ?: legacyProfile(key) ?: return null
        val features = stored?.mix?.let { readMix(it, profile, withLoudness = true) }
            ?: legacyMix(key, profile, allowOld = true)
        return profile to features
    }

    fun cachedTrackMetadata(paths: List<String>): Map<String, TrackAnalysisMetadata> {
        val sources = paths.distinct().mapNotNull { path ->
            checkDspInterrupted()
            sourceOrNull(path)?.let { path to it }
        }
        if (sources.isEmpty()) return emptyMap()
        val mode = analysisMode()
        return buildMap {
            val scopes = if (mode == AnalysisAlgorithm.Ai) BeatCoverage.entries else listOf(BeatCoverage.Full)
            for (scope in scopes) {
                val remaining = sources.filter { (path, _) -> path !in this }
                if (remaining.isNotEmpty()) {
                    val slot = CacheKey(remaining.first().second, mode, scope).slot
                    putAll(database.metadata(remaining, slot, includeBpm = scope == BeatCoverage.Full))
                }
            }
            val remaining = sources.filter { (path, _) -> path !in this }
            if (remaining.isNotEmpty()) putAll(database.metadata(remaining, mode.name))
            if (hasLegacyProfiles) {
                for ((path, source) in remaining) {
                    if (path in this) continue
                    val profile = legacyProfile(CacheKey(source, mode)) ?: continue
                    put(path, TrackAnalysisMetadata(profile))
                }
            }
        }
    }

    fun finishInBackground(path: String, partial: DspProfile): CompletableFuture<DspTrackAnalysis>? {
        val key = key(path, BeatCoverage.Full)
        if (key.mode != AnalysisAlgorithm.Ai) return null
        val edgeKey = key.copy(coverage = partial.beatCoverage)
        if (synchronized(recent) { recent[edgeKey]?.profile } !== partial) return null
        synchronized(recent) { recent[key] }?.let { return CompletableFuture.completedFuture(it) }
        return scheduler.offerIdle(key) { lane -> analyze(key, lane) }
    }

    private fun full(key: CacheKey, priority: AnalysisPriority): DspTrackAnalysis {
        return scheduler.await(key, priority) { lane -> analyze(key, lane) }
    }

    private fun analyze(key: CacheKey, lane: AnalysisPriority): DspTrackAnalysis {
        val root = key.copy(coverage = BeatCoverage.Full)
        readCached(root)?.let { return it }
        if (key != root) readCached(key)?.let { return it }

        val worker = if (key.mode == AnalysisAlgorithm.Ai) beatModel(lane) else null
        val edges = if (worker != null && key.coverage == BeatCoverage.Full) {
            listOf(BeatCoverage.Intro, BeatCoverage.Outro).mapNotNull { scope ->
                val edge = root.copy(coverage = scope)
                val profile = synchronized(recent) { recent[edge]?.profile }
                    ?: parseProfile(database.profile(edge.source, edge.slot))
                profile?.let { scope to it }
            }.toMap()
        } else emptyMap()
        val result = DspAnalysis.analyze(prepare(key.source), worker, key.coverage, edges)
        if (key.mode != AnalysisAlgorithm.Ai || result.profile.analyzer != "dsp") {
            val destination = if (result.profile.beatCoverage == BeatCoverage.Full) root else key
            val entry = TrackAnalysisDatabase.Entry(result.profile.json().toString(),
                encodeWaveform(result.waveform), encodeMix(result.mix))
            database.write(destination.source, destination.slot, result.profile, entry) {
                checkDspInterrupted()
                require(source(key.source.path.toString()) == key.source) { "分析期间音频文件已改变" }
            }
            synchronized(recent) { recent[destination] = result }
        }
        return result
    }

    private fun readCached(key: CacheKey): DspTrackAnalysis? {
        synchronized(recent) { recent[key] }?.let { return it }
        val stored = database.entry(key.source, key.slot) ?: return null
        val profile = parseProfile(stored.profile) ?: return null
        val wave = stored.waveform?.let(::decodeWaveform) ?: return null
        val mix = stored.mix?.let { readMix(it, profile, withLoudness = true) } ?: return null
        val result = DspTrackAnalysis(profile, wave, mix)
        return synchronized(recent) { recent.getOrPut(key) { result } }
    }

    private fun prepare(source: Source): DspAnalysis.Prepared {
        while (true) {
            checkDspInterrupted()
            synchronized(prepared) { prepared[source]?.get() }?.let { return it }
            val task = FutureTask {
                synchronized(prepared) { prepared[source]?.get() }?.let { return@FutureTask it }
                val input = DspAnalysis.Prepared(decode(source.path.toString()))
                synchronized(prepared) { prepared[source] = SoftReference(input) }
                input
            }
            val other = preparing.putIfAbsent(source, task)
            try {
                if (other == null) task.run()
                return (other ?: task).get()
            } catch (failure: ExecutionException) {
                val cause = failure.cause ?: failure
                if (other == null || cause !is InterruptedException) throw cause
            } finally {
                if (other == null) preparing.remove(source, task)
            }
        }
    }

    private fun legacyFile(source: Source, version: String, suffix: String) =
        directory.resolve("${source.key(version)}.$suffix")

    private fun legacyProfile(key: CacheKey): DspProfile? {
        if (!hasLegacyProfiles) return null
        val versions = if (key.mode == AnalysisAlgorithm.Ai) listOf(AI_PROFILE_VERSION)
            else listOf(LEGACY_PROFILE_VERSION, "analysis-wave-v4")
        for (version in versions) {
            val source = key.source
            val profile = readProfile(readJson(legacyFile(source, version, "profile.json"), PROFILE_CACHE_BYTES))
                ?: readProfile(readJson(legacyFile(source, version, "json"), WAVEFORM_CACHE_BYTES)?.get("analysis") as? JsonObject)
            if (profile != null && (key.mode != AnalysisAlgorithm.Ai || profile.analyzer != "dsp")) return profile
        }
        return null
    }

    private fun legacyWaveform(source: Source): DspWaveform? {
        if (!hasLegacyProfiles) return null
        for (version in listOf(AI_PROFILE_VERSION, "analysis-wave-v6", LEGACY_PROFILE_VERSION, "analysis-wave-v4")) {
            readJson(legacyFile(source, version, "json"), WAVEFORM_CACHE_BYTES)?.let(::readWaveform)?.let { return it }
        }
        return null
    }

    private fun legacyMix(key: CacheKey, profile: DspProfile, allowOld: Boolean): DspMixFeatures? {
        fun read(version: String, withLoudness: Boolean): DspMixFeatures? {
            val path = legacyFile(key.source, version, "mix")
            return try {
                Files.newInputStream(path).use { readMix(it.readNBytes(1024 * 1024 + 1), profile, withLoudness) }
            } catch (_: IOException) {
                checkDspInterrupted()
                null
            }
        }
        val version = if (key.mode == AnalysisAlgorithm.Ai) AI_MIX_VERSION else LEGACY_MIX_VERSION
        return read(version, withLoudness = true)
            ?: if (allowOld && key.mode == AnalysisAlgorithm.Legacy) read("mix-features-v1", withLoudness = false) else null
    }

    private fun parseProfile(value: String?): DspProfile? = try {
        value?.let { readProfile(Json.parseToJsonElement(it) as? JsonObject) }
    } catch (_: IllegalArgumentException) {
        null
    }

    private fun decodeWaveform(blob: ByteArray): DspWaveform? {
        val size = blob.size / 4
        if (size !in 1..MAX_CACHED_WAVEFORM_BUCKETS || blob.size != size * 4) return null
        fun band(index: Int) = IntArray(size) { blob[index * size + it].toInt() and 0xff }
        return DspWaveform(band(0), band(1), band(2), band(3))
    }

    private fun encodeWaveform(wave: DspWaveform): ByteArray {
        val bands = arrayOf(wave.peaks, wave.low, wave.mid, wave.high)
        val size = wave.peaks.size
        return ByteArray(size * bands.size) { bands[it / size][it % size].toByte() }
    }

    private fun encodeMix(features: DspMixFeatures): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { output ->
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
        return bytes.toByteArray()
    }

    override fun close() = scheduler.close()

    private fun readMix(blob: ByteArray, profile: DspProfile, withLoudness: Boolean): DspMixFeatures? {
        return try {
            checkDspInterrupted()
            val bytes = blob.size.toLong()
            if (bytes > 1024 * 1024) return null
            DataInputStream(ByteArrayInputStream(blob)).use { input ->
                val count = input.readInt()
                val width = DspMixFeatures.WIDTH
                if (count !in 1..MAX_CACHED_PROFILE_SECONDS * 6) return null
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
            fun key(label: String): DspTonality.Key? {
                val fields = json[label] as? JsonObject ?: return null
                val name = fields["name"]?.jsonPrimitive?.contentOrNull ?: return null
                val camelot = fields["camelot"]?.jsonPrimitive?.contentOrNull ?: return null
                return DspTonality.Key(name, camelot)
            }
            val globalKey = key("key")
            val introBpm = (json["intro_bpm"] as? JsonPrimitive)?.doubleOrNull?.takeIf { it.isFinite() && it in 30.0..300.0 }
            val outroBpm = (json["outro_bpm"] as? JsonPrimitive)?.doubleOrNull?.takeIf { it.isFinite() && it in 30.0..300.0 }
            val analyzer = (json["analyzer"] as? JsonPrimitive)?.contentOrNull ?: "dsp"
            DspProfile(
                duration, bpm, number("bpm_confidence"), doubles("beats", MAX_CACHED_PROFILE_SECONDS * 5 + 1),
                doubles("downbeats", MAX_CACHED_PROFILE_SECONDS * 5 + 1),
                globalKey?.name, globalKey?.camelot,
                number("lufs"), loudness,
                doubles("low_ratio_1s", MAX_CACHED_PROFILE_SECONDS + 1),
                number("low_ratio_head"), number("low_ratio_tail"),
                introBpm = introBpm, outroBpm = outroBpm, analyzer = analyzer,
                introKey = key("intro_key"), outroKey = key("outro_key"),
                beatCoverage = BeatCoverage.entries.firstOrNull {
                    it.name == (json["beat_scope"] as? JsonPrimitive)?.contentOrNull
                } ?: BeatCoverage.Full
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
        introKey?.let { key -> put("intro_key", buildJsonObject {
            put("name", key.name)
            put("camelot", key.camelot)
        }) }
        outroKey?.let { key -> put("outro_key", buildJsonObject {
            put("name", key.name)
            put("camelot", key.camelot)
        }) }
        put("beat_scope", beatCoverage.name)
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

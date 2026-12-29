package automix

import kotlinx.serialization.json.JsonPrimitive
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
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

internal data class DspTrack(val profile: DspProfile, val waveform: DspWaveform)

internal class DspTrackCache(
    cache: Path,
    private val beatModel: (AnalysisPriority) -> BeatModelWorker? = { null },
    private val analysisMode: () -> AnalysisAlgorithm = { AnalysisAlgorithm.Legacy },
    legacyCache: Path? = null,
    private val decode: (String) -> FloatArray = { DspPcm.read(it, DspLogMel.SAMPLE_RATE, 1) }
) : AutoCloseable {
    private data class CacheKey(
        val source: Source, val mode: AnalysisAlgorithm, val coverage: BeatCoverage = BeatCoverage.Full
    )

    private val legacy = LegacyAnalysisArchive(legacyCache ?: cache, cache.resolve("legacy.sqlite3"))
    private val cacheLock = ReentrantReadWriteLock(true)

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

    val databaseName = if (legacyCache == null) "tracks.sqlite3" else "analysis.sqlite3"
    private val database = TrackAnalysisDatabase(
        cache.resolve(databaseName),
        legacyCache?.resolve("tracks.sqlite3"), ::validLegacy
    )
    private val scheduler = TrackAnalysisScheduler<CacheKey, DspTrackAnalysis>()
    private val recent = object : LinkedHashMap<CacheKey, DspTrackAnalysis>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<CacheKey, DspTrackAnalysis>) = size > RECENT_CACHE_LIMIT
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

    private fun key(path: String, coverage: BeatCoverage, mode: AnalysisAlgorithm): CacheKey =
        CacheKey(source(path), mode, if (mode == AnalysisAlgorithm.Ai) coverage else BeatCoverage.Full)

    fun profile(
        path: String, priority: AnalysisPriority = AnalysisPriority.Editor, coverage: BeatCoverage = BeatCoverage.Full,
        mode: AnalysisAlgorithm = analysisMode()
    ): DspProfile {
        val key = key(path, coverage, mode)
        return try {
            full(key, priority, needMix = false).profile
        } catch (failure: IOException) {
            if (failure is AudioRuntimeException) throw failure
            cachedProfile(path, mode) ?: throw failure
        }
    }

    fun cachedProfile(path: String, mode: AnalysisAlgorithm = analysisMode()): DspProfile? {
        val key = CacheKey(sourceOrNull(path) ?: return null, mode)
        return readCached(key, needMix = false)?.profile ?: legacyProfile(key)
    }

    // A missing preview must never enqueue decoding or beat detection.
    fun cachedAnalysis(path: String, mode: AnalysisAlgorithm, coverage: BeatCoverage, needMix: Boolean): DspTrackAnalysis? {
        val full = CacheKey(sourceOrNull(path) ?: return null, mode)
        return readCached(full, needMix) ?: if (mode == AnalysisAlgorithm.Ai) {
            readCached(full.copy(coverage = coverage), needMix)
        } else null
    }

    fun mix(
        path: String, priority: AnalysisPriority = AnalysisPriority.Editor, coverage: BeatCoverage = BeatCoverage.Full,
        mode: AnalysisAlgorithm = analysisMode()
    ): Pair<DspProfile, DspMixFeatures> {
        val result = full(key(path, coverage, mode), priority, needMix = true)
        return result.profile to checkNotNull(result.mix)
    }

    fun trackAndMix(
        path: String, coverage: BeatCoverage = BeatCoverage.Full, needMix: Boolean = true,
        mode: AnalysisAlgorithm = analysisMode()
    ): Pair<DspTrack, DspMixFeatures?> {
        val key = key(path, coverage, mode)
        try {
            val result = full(key, AnalysisPriority.Editor, needMix)
            return DspTrack(result.profile, result.waveform) to result.mix
        } catch (failure: IOException) {
            if (failure is AudioRuntimeException) throw failure
            val root = key.copy(coverage = BeatCoverage.Full)
            val cached = readCached(root, needMix, allowOld = true) ?: readCached(key, needMix, allowOld = true)
            if (cached != null) return DspTrack(cached.profile, cached.waveform) to cached.mix
            val profile = legacyProfile(key) ?: throw failure
            val wave = legacyWaveform(key.source) ?: throw failure
            return DspTrack(profile, wave) to if (needMix) legacyMix(key, profile) else null
        }
    }

    fun cachedMix(path: String, mode: AnalysisAlgorithm = analysisMode()): Pair<DspProfile, DspMixFeatures?>? {
        val key = CacheKey(sourceOrNull(path) ?: return null, mode)
        readCached(key, needMix = true, allowOld = true)?.let { return it.profile to it.mix }
        val profile = legacyProfile(key) ?: return null
        return profile to legacyMix(key, profile)
    }

    fun cachedTrackMetadata(paths: List<String>): Map<String, TrackAnalysisMetadata> {
        val sources = paths.distinct().mapNotNull { path ->
            checkDspInterrupted()
            sourceOrNull(path)?.let { path to it }
        }
        if (sources.isEmpty()) return emptyMap()
        val mode = analysisMode()
        return buildMap {
            putAll(database.metadata(sources, mode))
            if (!legacy.isEmpty()) {
                for ((path, source) in sources) {
                    if (path in this) continue
                    val profile = legacyProfile(CacheKey(source, mode)) ?: continue
                    put(path, TrackAnalysisMetadata(profile))
                }
            }
        }
    }

    fun setPlaybackAnalysisEnabled(enabled: Boolean) = scheduler.setPlaybackEnabled(enabled)

    fun finishInBackground(
        path: String, partial: DspProfile, needMix: Boolean, playback: Boolean
    ): CompletableFuture<DspTrackAnalysis>? = cacheLock.read {
        if (partial.analyzer != "beat-this-small0") return null
        val root = CacheKey(source(path), AnalysisAlgorithm.Ai)
        val edge = root.copy(coverage = partial.beatCoverage)
        synchronized(recent) {
            recent[root]?.let { return CompletableFuture.completedFuture(it) }
            if (recent[edge]?.profile !== partial) return null
        }
        return scheduler.offerIdle(root, { lane -> analyze(root, lane, needMix) }, playback)
    }

    private fun full(key: CacheKey, priority: AnalysisPriority, needMix: Boolean): DspTrackAnalysis {
        val first = scheduler.await(key, priority) { lane -> analyze(key, lane, needMix) }
        // A G request can join a J flight. Only the missing descriptors need an additional pass.
        if (needMix && first.mix == null) {
            return scheduler.await(key, priority) { lane -> analyze(key, lane, needMix = true) }
        }
        return first
    }

    private fun analyze(key: CacheKey, lane: AnalysisPriority, needMix: Boolean): DspTrackAnalysis = cacheLock.read {
        // A reset may interrupt a worker that was already waiting on the read lock.
        checkDspInterrupted()
        val root = key.copy(coverage = BeatCoverage.Full)
        val cached = readCached(root, needMix) ?: if (key != root) readCached(key, needMix) else null
        if (cached != null && (!needMix || cached.mix != null)) return cached
        val input = prepare(key.source)
        val result = if (cached != null) {
            cached.copy(mix = DspMixAnalysis.extract(input.spectrum, cached.profile, input.transitionLoudness))
        } else {
            val worker = if (key.mode == AnalysisAlgorithm.Ai) beatModel(lane) else null
            val edges = if (worker != null && key.coverage == BeatCoverage.Full) {
                listOf(BeatCoverage.Intro, BeatCoverage.Outro).mapNotNull { scope ->
                    readCached(root.copy(coverage = scope), needMix = false)?.let { scope to it.profile }
                }.toMap()
            } else emptyMap()
            DspAnalysis.analyze(input, worker, key.coverage, edges, needMix)
        }
        if (key.mode == AnalysisAlgorithm.Ai && result.profile.analyzer == "dsp") return result
        val destination = key.copy(coverage = result.profile.beatCoverage)
        val entry = TrackAnalysisDatabase.Entry(result.profile,
            AnalysisProfileCodec.encodeWaveform(result.waveform), result.mix?.let(::encodeMix))
        checkDspInterrupted()
        require(source(key.source.path.toString()) == key.source) { "分析期间音频文件已改变" }
        if (!database.write(key.source, key.mode, destination.coverage, entry)) {
            return readCached(root, needMix) ?: result
        }
        if (destination == root && validLegacy(entry, root.mode, BeatCoverage.Full)) {
            try {
                if (!removeCoveredLegacy(root, result.mix != null)) database.markCompleted(LEGACY_TASK, 0L)
            } catch (failure: Exception) {
                checkDspInterrupted()
                System.err.println("AutoMix 历史缓存清理失败 · ${failure.message}")
            }
        }
        synchronized(recent) {
            if (destination == root) {
                recent.remove(root.copy(coverage = BeatCoverage.Intro))
                recent.remove(root.copy(coverage = BeatCoverage.Outro))
            }
            recent[destination] = result
        }
        result
    }

    private fun readCached(key: CacheKey, needMix: Boolean, allowOld: Boolean = false): DspTrackAnalysis? = cacheLock.read {
        val current = synchronized(recent) { recent[key] }
        if (current != null && (!needMix || current.mix != null)) return current
        val entry = database.entry(key.source, key.mode, key.coverage, needMix) ?: return current
        val profile = current?.profile ?: entry.profile
        val wave = current?.waveform ?: AnalysisProfileCodec.decodeWaveform(entry.waveform) ?: return null
        if (profile.beatCoverage != key.coverage) return null
        val old = entry.mixVersion == 2
        val features = when {
            entry.mix == null -> null
            entry.mixVersion == TrackAnalysisDatabase.MIX_VERSION -> readMix(entry.mix, profile, withLoudness = true)
            old && allowOld -> readMix(entry.mix, profile, withLoudness = true, oldFormat = true)
            else -> null
        }
        val result = DspTrackAnalysis(profile, wave, features)
        if (old && features != null) return result
        return synchronized(recent) {
            val existing = recent[key]
            if (existing != null && (existing.mix != null || features == null)) existing
            else result.also { recent[key] = it }
        }
    }

    private fun validLegacy(entry: TrackAnalysisDatabase.Entry, mode: AnalysisAlgorithm, scope: BeatCoverage): Boolean {
        val profile = entry.profile
        return profile.beatCoverage == scope && (mode != AnalysisAlgorithm.Ai || profile.analyzer != "dsp") &&
            entry.waveform.size in 4..MAX_CACHED_WAVEFORM_BUCKETS * 4 && entry.waveform.size % 4 == 0
    }

    fun pruneAnalysisCache(force: Boolean = false) = cacheLock.read {
        val checked = database.completed(LEGACY_TASK) != 0L
        val imported = legacy.archive()
        if (!legacy.isEmpty() && (force || imported || !checked)) {
            var complete = true
            for ((source, mode) in database.fullSources()) {
                checkDspInterrupted()
                val entry = database.entry(source, mode, BeatCoverage.Full, true) ?: continue
                if (!validLegacy(entry, mode, BeatCoverage.Full)) continue
                val profile = entry.profile
                val hasMix = entry.mixVersion == TrackAnalysisDatabase.MIX_VERSION &&
                    entry.mix?.let { readMix(it, profile, withLoudness = true) } != null
                if (!removeCoveredLegacy(CacheKey(source, mode), hasMix)) complete = false
            }
            if (complete) database.markCompleted(LEGACY_TASK, System.currentTimeMillis())
        }
        legacy.compact()
        database.compact()
    }

    fun checkpointIfIdle() = database.checkpointIfIdle()
    fun looseSize() = legacy.looseSize()
    fun trackCount() = database.count()

    fun clearAnalysis() = cacheLock.write {
        scheduler.cancelAll()
        database.clear()
        synchronized(recent) { recent.clear() }
        synchronized(prepared) { prepared.clear() }
        legacy.clear()
    }

    private fun removeCoveredLegacy(key: CacheKey, hasMix: Boolean): Boolean {
        if (legacy.isEmpty()) return true
        val profiles = if (key.mode == AnalysisAlgorithm.Ai) listOf(AI_PROFILE_VERSION)
            else listOf(LEGACY_PROFILE_VERSION, "analysis-wave-v4")
        val mixes = if (key.mode == AnalysisAlgorithm.Ai) listOf(AI_MIX_VERSION, "mix-features-v4")
            else listOf(LEGACY_MIX_VERSION, "mix-features-v2", "mix-features-v1")
        val names = buildList {
            for (version in profiles) {
                add(legacyName(key.source, version, "json"))
                add(legacyName(key.source, version, "profile.json"))
            }
            if (key.mode == AnalysisAlgorithm.Ai) {
                add(legacyName(key.source, "analysis-wave-v6", "json"))
                add(legacyName(key.source, "analysis-wave-v6", "profile.json"))
            }
            if (hasMix) for (version in mixes) add(legacyName(key.source, version, "mix"))
        }
        return try {
            legacy.remove(names)
            true
        } catch (failure: IOException) {
            checkDspInterrupted()
            System.err.println("AutoMix 旧缓存暂未回收 · ${failure.message}")
            false
        }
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

    private fun legacyName(source: Source, version: String, suffix: String) =
        "${source.key(version)}.$suffix"

    private fun legacyProfile(key: CacheKey): DspProfile? {
        if (legacy.isEmpty()) return null
        val versions = if (key.mode == AnalysisAlgorithm.Ai) listOf(AI_PROFILE_VERSION, "analysis-wave-v6")
            else listOf(LEGACY_PROFILE_VERSION, "analysis-wave-v4")
        for (version in versions) {
            val source = key.source
            val profile = legacy.profile(legacyName(source, version, "profile.json"), PROFILE_CACHE_BYTES)
                ?: legacy.profile(legacyName(source, version, "json"), WAVEFORM_CACHE_BYTES)
            if (profile != null && (key.mode != AnalysisAlgorithm.Ai || profile.analyzer != "dsp")) return profile
        }
        return null
    }

    private fun legacyWaveform(source: Source): DspWaveform? {
        if (legacy.isEmpty()) return null
        for (version in listOf(AI_PROFILE_VERSION, "analysis-wave-v6", LEGACY_PROFILE_VERSION, "analysis-wave-v4")) {
            legacy.waveform(legacyName(source, version, "json"), WAVEFORM_CACHE_BYTES)?.let { return it }
        }
        return null
    }

    private fun legacyMix(key: CacheKey, profile: DspProfile): DspMixFeatures? {
        fun read(version: String, withLoudness: Boolean, oldFormat: Boolean = false): DspMixFeatures? {
            return try {
                val bytes = legacy.read(legacyName(key.source, version, "mix"), 1024 * 1024) ?: return null
                readMix(bytes, profile, withLoudness, oldFormat)
            } catch (_: IOException) {
                checkDspInterrupted()
                null
            }
        }
        val version = if (key.mode == AnalysisAlgorithm.Ai) AI_MIX_VERSION else LEGACY_MIX_VERSION
        return read(version, withLoudness = true)
            ?: read(if (key.mode == AnalysisAlgorithm.Ai) "mix-features-v4" else "mix-features-v2",
                withLoudness = true, oldFormat = true)
            ?: if (key.mode == AnalysisAlgorithm.Legacy) read("mix-features-v1", withLoudness = false, oldFormat = true) else null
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
            features.phraseBoundaries.forEach(output::writeFloat)
            val levels = checkNotNull(features.loudness100ms)
            output.writeInt(levels.size)
            levels.forEach(output::writeFloat)
        }
        return bytes.toByteArray()
    }

    override fun close() {
        scheduler.close()
        try {
            database.close()
        } finally {
            legacy.close()
        }
    }

    private fun readMix(blob: ByteArray, profile: DspProfile, withLoudness: Boolean, oldFormat: Boolean = false): DspMixFeatures? {
        return try {
            checkDspInterrupted()
            val bytes = blob.size.toLong()
            if (bytes > 1024 * 1024) return null
            DataInputStream(ByteArrayInputStream(blob)).use { input ->
                val count = input.readInt()
                val width = DspMixFeatures.WIDTH
                if (count !in 1..MAX_CACHED_PROFILE_SECONDS * 6) return null
                val stride = if (oldFormat) 124 else 8 + 4 * (width + 3)
                val baseBytes = 20L + count * stride
                if (withLoudness && bytes < baseBytes + 8 || !withLoudness && bytes != baseBytes) return null
                val first = input.readDouble()
                val last = input.readDouble()
                if (first !in 0.0..profile.duration || last !in first..profile.duration) return null
                val times = DoubleArray(count) { input.readDouble() }
                if (times.indices.any { times[it] !in 0.0..profile.duration ||
                        it > 0 && times[it] <= times[it - 1] }) return null
                if (profile.beats.size >= 2 && !DspMixAnalysis.featureGrid(profile).contentEquals(times)) return null
                fun values(size: Int) = FloatArray(size) { input.readFloat().also { require(it in 0f..1.001f) } }
                // v2 lacks the percussion channel and separate phrase scores. Use it only as a fallback.
                val descriptors = if (oldFormat) {
                    val old = values(count * 27)
                    FloatArray(count * width).also { expanded ->
                        for (i in 0 until count) old.copyInto(expanded, i * width, i * 27, (i + 1) * 27)
                    }
                } else values(count * width)
                val boundaries = values(count)
                val drops = values(count)
                val phraseBoundaries = if (oldFormat) boundaries else values(count)
                val levels = if (withLoudness) {
                    val size = input.readInt()
                    if (size !in 1..(DspPcm.TRACK_LIMIT_SECONDS * 10 + 1) || bytes != baseBytes + 4 + size * 4L ||
                        kotlin.math.abs(size - profile.duration * 10) > 1.02) return null
                    FloatArray(size) { input.readFloat().also { require(it in -125f..48f) } }
                } else null
                DspMixFeatures(times, descriptors, boundaries, drops, first, last, levels, phraseBoundaries)
            }
        } catch (_: IOException) {
            checkDspInterrupted()
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private companion object {
        const val LEGACY_TASK = "legacy-files-v2"
        const val RECENT_CACHE_LIMIT = 96
        const val AI_PROFILE_VERSION = "analysis-wave-v7"
        const val LEGACY_PROFILE_VERSION = "analysis-wave-v5"
        const val AI_MIX_VERSION = "mix-features-v5"
        const val LEGACY_MIX_VERSION = "mix-features-v3"
        const val PROFILE_CACHE_BYTES = 512 * 1024
        const val WAVEFORM_CACHE_BYTES = 2 * 1024 * 1024
    }
}

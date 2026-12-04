package automix

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import java.io.ByteArrayInputStream
import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.Clip
import javax.sound.sampled.LineEvent
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.resume
import kotlin.math.roundToInt

internal data class TrackAnalysisMetadata(val bpm: Double?, val keyName: String?, val camelot: String?) {
    val keyLabel: String? get() = if (keyName != null && camelot != null) "$keyName · $camelot" else null

    val bpmLabel: String? get() = bpm?.let { "${formatBpm(it)} BPM" }

    companion object {
        fun formatBpm(value: Double): String {
            val tenths = (value * 10).roundToInt()
            return if (tenths % 10 == 0) (tenths / 10).toString() else "${tenths / 10}.${tenths % 10}"
        }
    }
}

internal data class PlaylistScanResult(
    val analyzed: Int,
    val firstTrackError: String?,
    val summaries: Map<Int, PlaylistTrackSummary>
)

internal sealed interface PlaylistTrackSummary

internal data class PlaylistSequenceResult(
    val matched: List<Int>,
    val all: List<Int>,
    val analyzed: Int,
    val weakLinks: Int
)

internal data class PairAnalysis(
    val a: DspTrack, val b: DspTrack, val recommendation: DspRecommendation,
    private val fullA: CompletableFuture<DspTrackAnalysis>? = null,
    private val fullB: CompletableFuture<DspTrackAnalysis>? = null
) {
    val hasPendingBeats get() = fullA != null || fullB != null

    suspend fun completedTracks(): Pair<DspTrack, DspTrack> {
        suspend fun result(future: CompletableFuture<DspTrackAnalysis>?, initial: DspTrack): DspTrack {
            if (future == null) return initial
            return suspendCancellableCoroutine { continuation ->
                future.whenComplete { complete, _ ->
                    val profile = complete?.profile?.takeIf { it.analyzer == "beat-this-small0" }
                    continuation.resume(if (profile == null) initial else DspTrack(profile, complete.waveform))
                }
            }
        }
        return result(fullA, a) to result(fullB, b)
    }
}

internal class Worker(
    private val cache: Path,
    private val analysisMode: () -> AnalysisAlgorithm = { AnalysisAlgorithm.Legacy },
    private val autoPauseHost: () -> Unit = {}
) {
    private var previewThread: Thread? = null
    private var clip: Clip? = null
    private var closed = false
    private var hostPlaying: Boolean? = null
    private var audition = 0L
    private val systemRuntime = Worker::class.java.getResource("/automix-system-runtime") != null
    private val runtimeDir: Path? by lazy {
        if (systemRuntime) {
            System.getenv("AUTOMIX_BEAT_DIR")?.takeIf { it.isNotBlank() }?.let(Path::of)
        } else {
            try {
                PortableRuntime.prepare(cache.resolveSibling("runtime"))
            } catch (e: IOException) {
                checkDspInterrupted()
                throw AudioRuntimeException("无法准备内置音频运行环境 · ${e.message}", e)
            }
        }
    }
    private val aiAvailable = !systemRuntime || !System.getenv("AUTOMIX_BEAT_DIR").isNullOrBlank()
    private val beatModels = if (aiAvailable) {
        AnalysisPriority.entries.associateWith { BeatModelWorker { runtimeDir } }
    } else emptyMap()
    private val tracks = DspTrackCache(cache, beatModels::get, {
        if (aiAvailable) analysisMode() else AnalysisAlgorithm.Legacy
    })

    private data class RecommendationKey(
        val a: DspProfile, val b: DspProfile, val algorithm: MixAlgorithm,
        val featuresA: DspMixFeatures?, val featuresB: DspMixFeatures?
    )

    // Profile identities change when a source file changes.
    private val recommendations = object : LinkedHashMap<RecommendationKey, DspRecommendation>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<RecommendationKey, DspRecommendation>) = size > 12
    }

    private data class PreviewKey(
        val a: DspTrackCache.Source, val b: DspTrackCache.Source, val plan: Plan, val window: TransitionWindow,
        val gains: PreviewGains
    )

    private var cachedKey: PreviewKey? = null
    private var cachedWav: ByteArray? = null

    @Synchronized fun playingChanged(playing: Boolean) {
        hostPlaying = playing
        if (playing) stopPreview()
    }

    @Synchronized fun stopPreview() {
        audition++
        previewThread?.interrupt()
        val old = clip
        clip = null
        old?.stop()
        old?.close()
    }

    @Synchronized fun isPlaying(): Boolean = clip?.isOpen == true

    @Synchronized fun positionSeconds(): Double? {
        val c = clip ?: return null
        return if (c.isOpen) c.microsecondPosition / 1_000_000.0 else null
    }

    @Synchronized fun seekSeconds(sec: Double): Boolean {
        val c = clip?.takeIf { it.isOpen } ?: return false
        c.seekTo(sec)
        if (!c.isRunning) c.start()
        return true
    }

    private fun Clip.seekTo(sec: Double) {
        microsecondPosition = (sec * 1_000_000.0).toLong().coerceIn(0L, (microsecondLength - 1).coerceAtLeast(0L))
    }

    @Synchronized private fun listen(wavBytes: ByteArray, key: PreviewKey, ticket: Long, position: () -> Double?) {
        check(!closed && audition == ticket) { "试听已取消" }
        stopPreview()
        val next = AudioSystem.getClip()
        try {
            AudioSystem.getAudioInputStream(ByteArrayInputStream(wavBytes)).use { next.open(it) }
            next.addLineListener { event ->
                if (event.type == LineEvent.Type.STOP) synchronized(this) {
                    if (clip === next && next.microsecondPosition >= next.microsecondLength - 50_000L) {
                        stopPreview()
                    }
                }
            }
            position()?.let { next.seekTo(it) }
            // A plugin enabled during playback may not have received an initial playback event yet.
            if (hostPlaying != false) autoPauseHost()
            clip = next
            next.start()
            cachedKey = key
            cachedWav = wavBytes
        } catch (e: Exception) {
            if (clip === next) clip = null
            next.close()
            throw e
        }
    }

    suspend fun planPair(a: String, b: String, algorithm: MixAlgorithm): Plan = coroutineScope {
        val pendingA = async {
            runInterruptible(Dispatchers.IO) { profile(a, algorithm, AnalysisPriority.Playback, BeatCoverage.Outro) }
        }
        val pendingB = async {
            runInterruptible(Dispatchers.IO) { profile(b, algorithm, AnalysisPriority.Playback, BeatCoverage.Intro) }
        }
        val first = pendingA.await()
        val second = pendingB.await()
        runInterruptible(Dispatchers.IO) {
            val plan = recommend(first, second, algorithm).plan
            queueCompletion(a, first.first)
            queueCompletion(b, second.first)
            plan
        }
    }

    suspend fun analyzePair(a: String, b: String, algorithm: MixAlgorithm): PairAnalysis = coroutineScope {
        val pendingA = async { runInterruptible(Dispatchers.IO) { tracks.trackAndMix(a, BeatCoverage.Outro) } }
        val pendingB = async { runInterruptible(Dispatchers.IO) { tracks.trackAndMix(b, BeatCoverage.Intro) } }
        val (first, featuresA) = pendingA.await()
        val (second, featuresB) = pendingB.await()
        runInterruptible(Dispatchers.IO) {
            val recommendation = recommend(first.profile to featuresA, second.profile to featuresB, algorithm)
            PairAnalysis(first, second, recommendation, queueCompletion(a, first.profile), queueCompletion(b, second.profile))
        }
    }

    private fun queueCompletion(path: String, profile: DspProfile): CompletableFuture<DspTrackAnalysis>? =
        if (profile.beatCoverage == BeatCoverage.Full) null else runCatching { tracks.finishInBackground(path, profile) }.getOrNull()

    private fun recommend(
        a: Pair<DspProfile, DspMixFeatures?>, b: Pair<DspProfile, DspMixFeatures?>, algorithm: MixAlgorithm
    ): DspRecommendation {
        val (first, featuresA) = a
        val (second, featuresB) = b
        val key = if (algorithm == MixAlgorithm.Spotify) RecommendationKey(first, second, algorithm, featuresA, featuresB)
            else RecommendationKey(first, second, algorithm, null, null)
        synchronized(recommendations) { recommendations[key] }?.let { return it }
        val result = if (algorithm == MixAlgorithm.Spotify) {
            SpotifyMixPlanning.transition(first, second, featuresA, featuresB)
        } else {
            DspPlanning.transition(first, second)
        }
        check(result.plan.valid()) { "自动过渡参数无效" }
        return synchronized(recommendations) { recommendations.getOrPut(key) { result } }
    }

    private fun profile(
        path: String, algorithm: MixAlgorithm, priority: AnalysisPriority, coverage: BeatCoverage = BeatCoverage.Full
    ): Pair<DspProfile, DspMixFeatures?> {
        if (algorithm == MixAlgorithm.Original) return tracks.profile(path, priority, coverage) to null
        return try {
            tracks.mix(path, priority, coverage)
        } catch (e: IOException) {
            checkDspInterrupted()
            if (e is AudioRuntimeException) throw e
            tracks.cachedMix(path) ?: throw e
        } catch (e: IllegalArgumentException) {
            // Older cached results can still supply tempo and cues if fresh analysis fails.
            tracks.cachedMix(path) ?: throw e
        }
    }

    suspend fun preAnalyze(path: String, algorithm: MixAlgorithm) = runInterruptible(Dispatchers.IO) {
        profile(path, algorithm, AnalysisPriority.Background)
        Unit
    }

    suspend fun scanPlaylist(
        paths: List<String?>, algorithm: MixAlgorithm, forSequence: Boolean, onProgress: (Int) -> Unit
    ): PlaylistScanResult {
        var firstError: String? = null
        var analyzed = 0
        val summaries = HashMap<Int, PlaylistTrackSummary>()
        val byPath = HashMap<String, PlaylistTrackSummary?>()
        for ((index, path) in paths.withIndex()) {
            coroutineContext.ensureActive()
            if (path != null) {
                try {
                    if (path !in byPath) {
                        byPath[path] = runInterruptible(Dispatchers.IO) {
                            val (profile, features) = profile(path, algorithm, AnalysisPriority.Background)
                            if (!forSequence) null else when (algorithm) {
                                MixAlgorithm.Spotify -> SpotifyMixPlanning.sequenceTrack(index, profile, features)
                                MixAlgorithm.Original -> DspPlanning.sequenceTrack(profile)
                            }
                        }
                    }
                    byPath[path]?.let { summaries[index] = it }
                    analyzed++
                } catch (e: IOException) {
                    coroutineContext.ensureActive()
                    if (e is AudioRuntimeException) throw e
                    if (firstError == null) firstError = e.message ?: "音频解码失败"
                } catch (e: IllegalArgumentException) {
                    if (firstError == null) firstError = e.message ?: "音频分析失败"
                }
            }
            onProgress(index + 1)
        }
        return PlaylistScanResult(analyzed, firstError, summaries)
    }

    suspend fun sequenceTracks(
        paths: List<String?>,
        algorithm: MixAlgorithm,
        anchorFirst: Boolean,
        scanned: Map<Int, PlaylistTrackSummary> = emptyMap()
    ): PlaylistSequenceResult {
        val result = runInterruptible(Dispatchers.IO) {
            if (algorithm == MixAlgorithm.Spotify) {
                val input = paths.mapIndexed { index, path ->
                    (scanned[index] as? SpotifyMixPlanning.Track)?.copy(index = index)
                        ?: path?.let(tracks::cachedMix)?.let { (profile, features) ->
                            SpotifyMixPlanning.sequenceTrack(index, profile, features)
                        }
                }
                SpotifyMixPlanning.sequence(input, anchorFirst)
            } else {
                val input = paths.mapIndexed { index, path ->
                    scanned[index] as? DspPlanning.SequenceTrack
                        ?: path?.let(tracks::cachedProfile)?.let(DspPlanning::sequenceTrack)
                }
                DspPlanning.sequenceSummaries(input, anchorFirst)
            }
        }
        check(result.all.size == paths.size && result.all.toSet() == paths.indices.toSet() &&
            result.matched.distinct().size == result.matched.size &&
            result.matched.all { it in paths.indices }) { "歌单排序结果无效" }
        return result
    }

    suspend fun cachedTrackMetadata(paths: List<String>): Map<String, TrackAnalysisMetadata> = runInterruptible(Dispatchers.IO) {
        tracks.cachedTrackMetadata(paths)
    }

    suspend fun preview(
        a: String,
        b: String,
        plan: Plan,
        window: TransitionWindow,
        gains: PreviewGains,
        position: () -> Double? = { null }
    ) = runInterruptible(Dispatchers.IO) {
        val key = PreviewKey(tracks.source(a), tracks.source(b), plan, window, gains)
        val thread = Thread.currentThread()
        val (ticket, hitBytes) = synchronized(this) {
            check(!closed) { "插件已停用" }
            previewThread?.interrupt()
            previewThread = thread
            ++audition to cachedWav?.takeIf { cachedKey == key }
        }

        val wav = try {
            hitBytes ?: run {
                val second = tracks.profile(b, coverage = BeatCoverage.Intro)
                DspPreview.render(a, b, second.duration, plan, window, gains)
            }
        } finally {
            synchronized(this) {
                if (previewThread === thread) previewThread = null
            }
        }
        if (Thread.interrupted()) throw InterruptedException()
        check(tracks.source(a) == key.a && tracks.source(b) == key.b) { "试听期间音频文件已改变" }
        listen(wav, key, ticket, position)
    }

    fun stop() {
        synchronized(this) {
            closed = true
            cachedWav = null
            cachedKey = null
            stopPreview()
        }
        tracks.close()
        // Close native beat workers off the caller thread so deactivation never stalls the UI.
        if (beatModels.isNotEmpty()) {
            Thread({ beatModels.values.forEach { runCatching { it.close() } } }, "AutoMix-BeatWorker-Close").apply {
                isDaemon = true
                start()
            }
        }
    }
}

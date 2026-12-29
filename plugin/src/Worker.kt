package automix

import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint.MediaItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.IOException
import java.nio.file.Path
import java.nio.file.Files
import java.time.LocalDate
import java.util.concurrent.CompletableFuture
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.BooleanControl
import javax.sound.sampled.Clip
import javax.sound.sampled.FloatControl
import javax.sound.sampled.LineEvent
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.resume
import kotlin.math.roundToInt
import kotlin.math.roundToLong

internal data class TrackAnalysisMetadata(val bpm: Double?, val keyName: String?, val camelot: String?) {
    constructor(profile: DspProfile) : this(
        profile.bpm.takeIf { profile.beatCoverage == BeatCoverage.Full }, profile.keyName, profile.camelot
    )

    val keyLabel: String? get() = if (keyName != null && camelot != null) "$keyName\u2002$camelot" else null

    val bpmLabel: String? get() = bpm?.let { "${formatBpm(it)}BPM" }

    companion object {
        fun formatBpm(value: Double): String {
            val tenths = (value * 10).roundToInt()
            return if (tenths % 10 == 0) (tenths / 10).toString() else "${tenths / 10}.${tenths % 10}"
        }
    }
}

internal data class PlaylistScanResult(
    val analyzed: Int,
    val firstTrackError: String?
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

internal data class StorageInfo(
    val tracks: Long,
    val database: Long,
    val journal: Long,
    val history: Long,
    val hostIndex: Long,
    val runtime: Long
) {
    val total get() = database + journal + history + hostIndex + runtime
}

internal class Worker(
    private val cache: Path,
    private val analysisMode: () -> AnalysisAlgorithm = { AnalysisAlgorithm.Legacy },
    legacyCache: Path? = null,
    private val geminiKeys: GeminiKeyStore? = null,
    private val onGeminiWarning: (Worker, String) -> Unit = { _, _ -> },
    private val masterVolume: () -> Float? = { null },
    private val autoPauseHost: () -> Unit = {}
) {
    private var previewThread: Thread? = null
    private var clip: Clip? = null
    @Volatile private var closed = false
    private var hostPlaying: Boolean? = null
    private var audition = 0L
    private val beatModels = AnalysisPriority.entries.associateWith {
        BeatModelWorker(cache.resolveSibling("runtime"))
    }
    private val tracks = DspTrackCache(cache, beatModels::get, analysisMode, legacyCache)
    private val scrubDirectory = cache.resolveSibling("scrub-ratios")

    private data class RecommendationKey(
        val a: DspProfile, val b: DspProfile, val algorithm: MixAlgorithm,
        val featuresA: DspMixFeatures?, val featuresB: DspMixFeatures?,
        val dropsA: Set<Double> = emptySet(), val dropsB: Set<Double> = emptySet()
    )

    // Profile identities change when a source file changes.
    private val recommendations = object : LinkedHashMap<RecommendationKey, DspRecommendation>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<RecommendationKey, DspRecommendation>) = size > 64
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
        syncPreviewVolume()
        if (clip !== c) return false
        c.seekTo(sec)
        if (!c.isRunning) c.start()
        return true
    }

    private fun Clip.seekTo(sec: Double) {
        microsecondPosition = (sec * 1_000_000.0).toLong().coerceIn(0L, (microsecondLength - 1).coerceAtLeast(0L))
    }

    private fun Clip.syncVolume() {
        val level = checkNotNull(masterVolume()) { "无法读取 SPW 主音量，已停止试听" }
        check(isControlSupported(FloatControl.Type.MASTER_GAIN) && isControlSupported(BooleanControl.Type.MUTE)) {
            "当前音频设备不支持试听音量或静音控制"
        }
        val gain = getControl(FloatControl.Type.MASTER_GAIN) as FloatControl
        val mute = getControl(BooleanControl.Type.MUTE) as BooleanControl
        applyPreviewVolume(gain, mute, level)
    }

    @Synchronized fun syncPreviewVolume() {
        val current = clip ?: return
        try {
            current.syncVolume()
        } catch (failure: Exception) {
            stopPreview()
            System.err.println("AutoMix 试听音量同步失败 · ${failure.message}")
        }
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
            // Read after rendering, even on a cache hit, and before pausing the host or starting the clip.
            next.syncVolume()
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
        val mode = analysisMode()
        val pendingA = async {
            runInterruptible(Dispatchers.IO) { profile(a, algorithm, AnalysisPriority.Playback, BeatCoverage.Outro, mode) }
        }
        val pendingB = async {
            runInterruptible(Dispatchers.IO) { profile(b, algorithm, AnalysisPriority.Playback, BeatCoverage.Intro, mode) }
        }
        val first = pendingA.await()
        val second = pendingB.await()
        runInterruptible(Dispatchers.IO) {
            val plan = recommend(a, b, first, second, algorithm).plan
            queueCompletion(a, first.first, algorithm, playback = true)
            queueCompletion(b, second.first, algorithm, playback = true)
            plan
        }
    }

    suspend fun analyzePair(
        a: String, b: String, algorithm: MixAlgorithm, following: Boolean = false
    ): PairAnalysis = coroutineScope {
        val mode = analysisMode()
        val needMix = algorithm != MixAlgorithm.Original
        val pendingA = async { runInterruptible(Dispatchers.IO) { tracks.trackAndMix(a, BeatCoverage.Outro, needMix, mode) } }
        val pendingB = async { runInterruptible(Dispatchers.IO) { tracks.trackAndMix(b, BeatCoverage.Intro, needMix, mode) } }
        val (first, featuresA) = pendingA.await()
        val (second, featuresB) = pendingB.await()
        runInterruptible(Dispatchers.IO) {
            val recommendation = recommend(a, b, first.profile to featuresA, second.profile to featuresB, algorithm)
            PairAnalysis(first, second, recommendation,
                queueCompletion(a, first.profile, algorithm, playback = following),
                queueCompletion(b, second.profile, algorithm, playback = following))
        }
    }

    fun setPlaybackAnalysisEnabled(enabled: Boolean) = tracks.setPlaybackAnalysisEnabled(enabled)

    private fun queueCompletion(
        path: String, profile: DspProfile, algorithm: MixAlgorithm, playback: Boolean = false
    ): CompletableFuture<DspTrackAnalysis>? {
        if (profile.beatCoverage == BeatCoverage.Full) return null
        return runCatching {
            tracks.finishInBackground(path, profile, algorithm != MixAlgorithm.Original, playback)
        }.getOrNull()
    }

    suspend fun cachedEditorPair(
        pathA: String, pathB: String, algorithm: MixAlgorithm, mode: AnalysisAlgorithm
    ): PairAnalysisSnapshot? = runInterruptible(Dispatchers.IO) {
        val needMix = algorithm != MixAlgorithm.Original
        val a = tracks.cachedAnalysis(pathA, mode, BeatCoverage.Outro, needMix) ?: return@runInterruptible null
        val b = tracks.cachedAnalysis(pathB, mode, BeatCoverage.Intro, needMix) ?: return@runInterruptible null
        val key = recommendationKey(pathA, pathB, a.profile to a.mix, b.profile to b.mix, algorithm)
        val prepared = synchronized(recommendations) { recommendations[key] }
        PairAnalysisSnapshot(
            DspTrack(a.profile, a.waveform).displayWave(outgoing = true),
            DspTrack(b.profile, b.waveform).displayWave(outgoing = false),
            prepared?.plan, prepared?.reasons.orEmpty()
        )
    }

    private fun recommendationKey(
        pathA: String, pathB: String,
        a: Pair<DspProfile, DspMixFeatures?>, b: Pair<DspProfile, DspMixFeatures?>, algorithm: MixAlgorithm
    ): RecommendationKey {
        val (first, featuresA) = a
        val (second, featuresB) = b
        return if (algorithm != MixAlgorithm.Original) {
            RecommendationKey(first, second, algorithm, featuresA, featuresB,
                SpotifyDrops.read(scrubDirectory, pathA, first), SpotifyDrops.read(scrubDirectory, pathB, second))
        } else RecommendationKey(first, second, algorithm, null, null)
    }

    private fun recommend(
        pathA: String, pathB: String,
        a: Pair<DspProfile, DspMixFeatures?>, b: Pair<DspProfile, DspMixFeatures?>, algorithm: MixAlgorithm
    ): DspRecommendation {
        val key = recommendationKey(pathA, pathB, a, b, algorithm)
        synchronized(recommendations) { recommendations[key] }?.let { return it }
        val (first, featuresA) = a
        val (second, featuresB) = b
        val result = when (algorithm) {
            MixAlgorithm.Original -> DspPlanning.transition(first, second)
            MixAlgorithm.Spotify -> SpotifyMixPlanning.transition(first, second, featuresA, featuresB, key.dropsA, key.dropsB)
        }
        check(result.plan.valid()) { "自动过渡参数无效" }
        return synchronized(recommendations) { recommendations.getOrPut(key) { result } }
    }

    private fun profile(
        path: String, algorithm: MixAlgorithm, priority: AnalysisPriority, coverage: BeatCoverage = BeatCoverage.Full,
        mode: AnalysisAlgorithm = analysisMode()
    ): Pair<DspProfile, DspMixFeatures?> {
        if (algorithm == MixAlgorithm.Original) return tracks.profile(path, priority, coverage, mode) to null
        return try {
            tracks.mix(path, priority, coverage, mode)
        } catch (e: IOException) {
            checkDspInterrupted()
            if (e is AudioRuntimeException) throw e
            tracks.cachedMix(path, mode) ?: throw e
        } catch (e: IllegalArgumentException) {
            // Older cached results can still supply tempo and cues if fresh analysis fails.
            tracks.cachedMix(path, mode) ?: throw e
        }
    }

    suspend fun preAnalyze(path: String, algorithm: MixAlgorithm) = runInterruptible(Dispatchers.IO) {
        profile(path, algorithm, AnalysisPriority.Background)
        Unit
    }

    suspend fun scanPlaylist(
        paths: List<String?>, algorithm: MixAlgorithm, onProgress: (Int) -> Unit
    ): PlaylistScanResult {
        val mode = analysisMode()
        val revision = analysisRevision.value
        var firstError: String? = null
        var analyzed = 0
        val scanned = HashSet<String>()
        for ((index, path) in paths.withIndex()) {
            coroutineContext.ensureActive()
            if (analysisRevision.value != revision) throw kotlinx.coroutines.CancellationException("分析缓存已清空")
            if (path != null) {
                try {
                    if (path !in scanned) {
                        runInterruptible(Dispatchers.IO) {
                            profile(path, algorithm, AnalysisPriority.Background, mode = mode)
                        }
                        scanned.add(path)
                    }
                    analyzed++
                } catch (e: IOException) {
                    coroutineContext.ensureActive()
                    AutoMixLog.failure("歌单分析 algorithm=$algorithm mode=$mode", e)
                    if (e is AudioRuntimeException) throw e
                    if (firstError == null) firstError = e.message ?: "音频解码失败"
                } catch (e: IllegalArgumentException) {
                    AutoMixLog.failure("歌单分析 algorithm=$algorithm mode=$mode", e)
                    if (firstError == null) firstError = e.message ?: "音频分析失败"
                }
            }
            onProgress(index + 1)
        }
        return PlaylistScanResult(analyzed, firstError)
    }

    suspend fun cachedTrackMetadata(paths: List<String>): Map<String, TrackAnalysisMetadata> = runInterruptible(Dispatchers.IO) {
        tracks.cachedTrackMetadata(paths)
    }

    suspend fun pruneAnalysisCache(force: Boolean = false) = runInterruptible(Dispatchers.IO) {
        runCatching { PortableRuntime.pruneIdle(cache.resolveSibling("runtime")) }
            .onFailure {
                if (force) throw it
                System.err.println("AutoMix 运行环境回收失败 · ${it.message}")
            }
        checkDspInterrupted()
        tracks.pruneAnalysisCache(force)
    }

    fun checkpointIfIdle() = tracks.checkpointIfIdle()

    val analysisRevision = MutableStateFlow(0)
    private val decisions = GeminiCache(cache.resolve("gemini.sqlite3"))
    fun embeddingUsage() = decisions.embeddingUsage()
    val automaticSong = MutableStateFlow<EmbeddingIndex.Song?>(null)
    val manualIndexing = MutableStateFlow(false)
    val usageRevision = MutableStateFlow(0)
    val analyzingClip = MutableStateFlow<String?>(null)
    // Playback uses a separate index. Bridge the interval until the editor reloads it.
    val automaticClips = MutableStateFlow<Set<String>>(emptySet())
    val failedClips = MutableStateFlow<Set<String>>(emptySet())
    val generatingPair = MutableStateFlow<Pair<String, String>?>(null)
    val presetRevision = MutableStateFlow(0)
    private val deciding = Mutex()
    private val indexing = Mutex()
    private var lastEmbeddingRequest = 0L
    private val automaticJobs = mutableMapOf<String, AutomaticJob>()

    // Playback and the editor can join the same work. Stop observing before the
    // caller publishes its final state, without cancelling the other consumer.
    private class AutomaticJob {
        val result = CompletableDeferred<GeneratedTransitions?>()
        val stage = MutableStateFlow("正在查找 AI 缓存…")

        suspend fun await(progress: (String) -> Unit) = coroutineScope {
            val observer = launch(start = CoroutineStart.UNDISPATCHED) {
                stage.collect { progress(it) }
            }
            try {
                result.await()
            } finally {
                observer.cancel()
            }
        }
    }


    suspend fun libraryIndex(
        anchor: MediaItem?, library: List<MediaItem>
    ) = runInterruptible(Dispatchers.IO) {
        EmbeddingIndex.load(anchor, library, tracks, decisions, analysisRevision.value)
    }

    // Keep only one page of 3072-dimensional vectors live while scanning large libraries.
    suspend fun nextSong(anchor: MediaItem, candidates: List<MediaItem>, checkPlaying: () -> Unit) =
        runInterruptible(Dispatchers.IO) {
            val ranking = AutomaticSongRanking()
            val mode = analysisMode()
            for (page in candidates.asSequence().chunked(512)) {
                checkPlaying()
                val index = EmbeddingIndex.load(anchor, page, tracks, decisions, analysisRevision.value)
                ranking.addPage(index)
            }
            if (!Files.isRegularFile(cache.resolve(tracks.databaseName))) {
                return@runInterruptible ranking.best { null }
            }
            ranking.best { path ->
                checkPlaying()
                tracks.cachedMix(path, mode)?.let { (profile, features) ->
                    val track = SpotifyMixPlanning.trackEdges(profile, features)
                    val timbre = features?.timbreMean(0.0, profile.duration)
                    AutomaticSongRanking.Audio(track, timbre)
                }
            }
        }

    suspend fun completePlayingSong(
        index: EmbeddingIndex, limit: Int, includeBody: Boolean = true,
        anchor: EmbeddingIndex.Song = index.songs.first(), checkPlaying: () -> Unit
    ): Boolean {
        val approved = if (includeBody) anchor.clips else listOf(anchor.head, anchor.tail)
        val missing = approved.filter { it.vector == null }
        if (missing.isEmpty()) return true
        val remaining = (limit - embeddingUsage()).coerceAtLeast(0)
        if (remaining < missing.size) {
            throw GeminiFailure("这首歌还需${missing.size}次请求，今日剩余${remaining}次，自动分析已暂停")
        }
        try {
            indexClips(index.revision, missing, null, automatic = SongSettings(limit), checkPlaying = checkPlaying) {}
        } finally {
            if (index.revision == analysisRevision.value && missing.any { it.vector != null }) automaticSong.value = anchor
        }
        return missing.all { it.vector != null }
    }

    private suspend fun geminiTrace(): GeminiTrace {
        val context = coroutineContext
        return GeminiTrace { message ->
            if (context.isActive) onGeminiWarning(this, message)
        }
    }

    // Only local failures may skip a song. Never treat a failed upload as a decoder error.
    private class UnavailableSong : IOException()
    class EmbeddingRequestFailure(val failure: GeminiFailure) : IOException(failure.message, failure)

    suspend fun indexClips(
        revision: Int, approved: List<EmbeddingIndex.Clip>, key: String?,
        automatic: SongSettings? = null, checkPlaying: (() -> Unit)? = null, progress: (Int) -> Unit
    ) {
        indexing.lock()
        val trace = geminiTrace()
        val batchContext = coroutineContext
        fun markFailed(id: String) {
            failedClips.value = (failedClips.value + id).toList().takeLast(128).toSet()
        }
        fun checkCache() {
            if (closed) throw CancellationException("插件已停用")
            if (revision != analysisRevision.value) throw GeminiFailure("分析缓存已清空，请重新预览分析列表。")
        }
        fun checkBatch() {
            batchContext.ensureActive()
            checkDspInterrupted()
            checkPlaying?.invoke()
            checkCache()
        }
        try {
            withContext(Dispatchers.IO) {
                checkBatch()
                // An approval or resume can race with a completed upload. Recheck the cache first.
                val byId = approved.associateBy { it.id }
                decisions.readBinary(GeminiCache.Store.Vector, byId.keys) { id, bytes ->
                    byId.getValue(id).vector = EmbeddingIndex.unpack(bytes)
                }
                val nextKey by lazy {
                    requestKeys(key) ?: throw GeminiFailure("请在插件配置保存 Gemini API Key，或输入临时密钥。")
                }
                val skipped = mutableSetOf<DspTrackCache.Source>()
                for ((i, clip) in approved.withIndex()) {
                    checkBatch()
                    if (clip.vector != null) {
                        progress(i + 1)
                        continue
                    }
                    fun checkSource() {
                        val source = try {
                            tracks.source(clip.source.path.toString())
                        } catch (_: IOException) {
                            throw UnavailableSong()
                        } catch (_: IllegalArgumentException) {
                            throw UnavailableSong()
                        }
                        if (source != clip.source) throw UnavailableSong()
                    }
                    fun ensureCurrent() {
                        checkBatch()
                        checkSource()
                    }

                    try {
                        if (clip.source in skipped) throw UnavailableSong()
                        ensureCurrent()
                        analyzingClip.value = clip.id
                        if (clip.id in failedClips.value) failedClips.value -= clip.id
                        val bytes = try {
                            runInterruptible { clip.request() }
                        } catch (failure: AudioRuntimeException) {
                            throw failure
                        } catch (_: IOException) {
                            throw UnavailableSong()
                        }
                        val keys = nextKey
                        // Keep 20 s samples below the default audio throughput budget.
                        val elapsed = (System.nanoTime() - lastEmbeddingRequest) / 1_000_000
                        if (lastEmbeddingRequest != 0L && elapsed < 1800) delay(1800 - elapsed)
                        ensureCurrent()
                        val reservedDay = if (automatic != null) {
                            val day = LocalDate.now()
                            if (!decisions.reserveEmbedding(automatic.uploadLimit, day)) {
                                throw GeminiFailure("已达到今日自动分析请求上限")
                            }
                            usageRevision.value++
                            day
                        } else null
                        var submitted = false
                        fun requestVector(): FloatArray {
                            val response = GeminiClient.send(keys, bytes, trace, embed = true, onUploadStart = {
                                submitted = true
                                lastEmbeddingRequest = System.nanoTime()
                            }, ensureCurrent = ::ensureCurrent)
                            return EmbeddingIndex.decode(response)
                        }
                        val vector = try {
                            // Keep a submitted automatic request on this IO thread until it
                            // returns. A queue change must not interrupt a response or hide a 429.
                            if (automatic != null) requestVector() else runInterruptible { requestVector() }
                        } catch (failure: Exception) {
                            if (failure is CancellationException || failure is InterruptedException || failure is UnavailableSong) {
                                throw failure
                            }
                            if (automatic == null) checkBatch()
                            synchronized(decisions) {
                                if (!closed && revision == analysisRevision.value) markFailed(clip.id)
                            }
                            throw EmbeddingRequestFailure(trace.failure(failure))
                        } finally {
                            // Return the original day's reservation only if no audio write was attempted.
                            if (!submitted && reservedDay != null) {
                                decisions.releaseEmbedding(reservedDay)
                                usageRevision.value++
                            }
                        }
                        // A completed vector belongs to the file, even if it just left the queue.
                        checkSource()
                        synchronized(decisions) {
                            if (automatic == null) checkBatch() else checkCache()
                            decisions.writeBinary(GeminiCache.Store.Vector, clip.id, EmbeddingIndex.pack(vector))
                            clip.vector = vector
                            if (automatic != null) {
                                automaticClips.value = approved.filter { it.vector != null }.mapTo(mutableSetOf()) { it.id }
                            }
                        }
                    } catch (_: UnavailableSong) {
                        checkBatch()
                        skipped.add(clip.source)
                        markFailed(clip.id)
                    }
                    progress(i + 1)
                }
                trace.finish("建库片段=${approved.size} 跳过歌曲=${skipped.size}")
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: EmbeddingRequestFailure) {
            throw failure
        } catch (failure: Exception) {
            throw trace.failure(failure)
        } finally {
            analyzingClip.value = null
            indexing.unlock()
        }
    }

    private fun requestKeys(temporary: String?, automaticTransition: Boolean = false): GeminiKeySource? {
        if (temporary != null) return { GeminiRequestKey(temporary) }
        return try {
            geminiKeys?.forRequests(automaticTransition)
        } catch (_: Exception) {
            throw GeminiFailure("无法读取已保存的密钥，请在插件配置的「Gemini API Key」中重新保存或清除。")
        }
    }

    private fun assessPair(
        analysis: GeminiPair, id: String, pathA: String, pathB: String, knownA: List<MusicCell>?,
        knownB: List<MusicCell>?, nextKey: GeminiKeySource, trace: GeminiTrace,
        ensureCurrent: () -> Unit
    ): PairAssessment {
        val bytes = analysis.request(pathA, pathB, knownA == null, knownB == null)
        val response = GeminiClient.send(nextKey, bytes, trace, ensureCurrent = ensureCurrent)
        trace.next("校验双曲结果")
        val answer = try {
            analysis.decode(response, knownA, knownB)
        } catch (_: Exception) {
            throw GeminiFailure("双曲判断不完整，请重试。")
        }
        synchronized(decisions) {
            ensureCurrent()
            decisions.writeBinary(GeminiCache.Store.Pair, id, answer.pack())
        }
        return answer
    }

    private fun readPresets(
        a: DspTrackCache.Source, b: DspTrackCache.Source, mode: AnalysisAlgorithm,
        gains: PreviewGains, sections: Boolean
    ): GeneratedTransitions? {
        val ids = listOf(
            AutomaticTransition.presetKey(a, b),
            AutomaticTransition.key(a, b, mode, gains, sections),
            AutomaticTransition.key(a, b, mode, gains, !sections)
        )
        var result: GeneratedTransitions? = null
        decisions.readBinary(GeminiCache.Store.Automatic, ids) { _, bytes ->
            if (result != null) return@readBinary
            result = runCatching { AutomaticTransition.unpackCandidates(bytes) }
                .onFailure { AutoMixLog.failure("忽略损坏的过渡预设缓存", it) }.getOrNull()
        }
        return result
    }

    suspend fun presetSources(pair: PairSnapshotKey) = runInterruptible(Dispatchers.IO) {
        tracks.source(pair.pathA) to tracks.source(pair.pathB)
    }

    // Local-only lookup for J/G, saved plans and drafts. Never start a Gemini request here.
    suspend fun cachedPresets(pair: PairSnapshotKey, gains: PreviewGains, sections: Boolean) =
        cachedPresets(presetSources(pair), pair.analysis, gains, sections)

    suspend fun cachedPresets(
        sources: Pair<DspTrackCache.Source, DspTrackCache.Source>, mode: AnalysisAlgorithm,
        gains: PreviewGains, sections: Boolean
    ) = runInterruptible(Dispatchers.IO) {
        readPresets(sources.first, sources.second, mode, gains, sections)
    }

    // Share the entire run, including the debounce and all candidates, between playback and the editor.
    suspend fun automaticTransitions(
        pathA: String, pathB: String, mode: AnalysisAlgorithm, gains: PreviewGains,
        request: AutomaticRequest, progress: (String) -> Unit
    ): GeneratedTransitions? {
        val (sourceA, sourceB) = runInterruptible(Dispatchers.IO) {
            tracks.source(pathA) to tracks.source(pathB)
        }
        val id = AutomaticTransition.key(sourceA, sourceB, mode, gains, request.settings.sections)
        val own = AutomaticJob()
        while (true) {
            coroutineContext.ensureActive()
            request.ensureCurrent()
            val existing = synchronized(automaticJobs) { automaticJobs.putIfAbsent(id, own) } ?: break
            try {
                val result = existing.await(progress)
                request.ensureCurrent()
                return result
            } catch (cancelled: CancellationException) {
                // The owner may have stopped playback or closed the editor while we still need the pair.
                coroutineContext.ensureActive()
                if (!existing.result.isCancelled) throw cancelled
            }
        }
        fun report(message: String) {
            own.stage.value = message
            progress(message)
        }

        val outcome = runCatching {
            val cached = runInterruptible(Dispatchers.IO) {
                readPresets(sourceA, sourceB, mode, gains, request.settings.sections)
            }
            val result = cached ?: run {
                report("正在准备 AI 过渡…")
                delay(2000)
                request.ensureCurrent()
                generateTransitions(pathA, pathB, null, null, null, gains, request, ::report)
            }
            request.ensureCurrent()
            result
        }
        // Remove before waking waiters so a cancelled owner can be replaced immediately.
        synchronized(automaticJobs) { automaticJobs.remove(id, own) }
        outcome.fold(own.result::complete, own.result::completeExceptionally)
        return outcome.getOrThrow()
    }

    suspend fun generateTransitions(
        pathA: String, pathB: String, requestedLengthA: Long?, requestedLengthB: Long?, key: String?, gains: PreviewGains,
        automatic: AutomaticRequest? = null, progress: (String) -> Unit = {}
    ): GeneratedTransitions? {
        val trace = geminiTrace()
        // Serialize rendering and recheck the cache after any previous analysis.
        if (deciding.isLocked) progress("正在等待上一组过渡分析完成…")
        deciding.lock()
        try {
            return runInterruptible(Dispatchers.IO) {
                val revision = analysisRevision.value
                val mode = analysisMode()
                val sourceA = tracks.source(pathA)
                val sourceB = tracks.source(pathB)
                fun ensureCurrent() {
                    checkDspInterrupted()
                    automatic?.ensureCurrent?.invoke()
                    if (revision != analysisRevision.value || mode != analysisMode() ||
                        tracks.source(pathA) != sourceA || tracks.source(pathB) != sourceB) {
                        throw GeminiFailure("音源或分析设置已变更，请重试。")
                    }
                }
                ensureCurrent()
                if (automatic != null) {
                    readPresets(sourceA, sourceB, mode, gains, automatic.settings.sections)?.let {
                        ensureCurrent()
                        trace.finish("自动过渡命中缓存")
                        return@runInterruptible it
                    }
                }
                generatingPair.value = pathA to pathB
                trace.next("全曲搜索段落变化")
                progress("正在寻找两首歌的过渡位置…")
                val priority = if (automatic == null) AnalysisPriority.Editor else AnalysisPriority.Background
                val (a, x) = profile(pathA, MixAlgorithm.Spotify, priority, BeatCoverage.Full, mode)
                val (b, y) = profile(pathB, MixAlgorithm.Spotify, priority, BeatCoverage.Full, mode)
                val lengthA = requestedLengthA ?: (a.duration * 1000).roundToLong()
                val lengthB = requestedLengthB ?: (b.duration * 1000).roundToLong()
                val levelsA = MixLoudness(a, x)
                val levelsB = MixLoudness(b, y)
                val tail = GeminiStructure(a, levelsA, lengthA, outgoing = true)
                val head = GeminiStructure(b, levelsB, lengthB, outgoing = false)
                val sections = automatic?.settings?.sections != false
                val eventA = if (sections) SectionSearch.find(a, x, tail, outgoing = true) else null
                val eventB = if (sections) SectionSearch.find(b, y, head, outgoing = false) else null
                ensureCurrent()
                val keys by lazy { requestKeys(key, automaticTransition = automatic != null) }
                var hits = 0
                var completed = 0
                var incomplete = false
                val midA = eventA?.let { GeminiStructure(a, levelsA, lengthA, true, it.time) }
                val midB = eventB?.let { GeminiStructure(b, levelsB, lengthB, false, it.time) }
                val cells = mutableMapOf<GeminiStructure, List<MusicCell>>()
                val advice = mutableMapOf<Pair<Double, Double>, PairAdvice>()
                fun known(clip: GeminiStructure, src: DspTrackCache.Source): List<MusicCell>? {
                    return cells[clip] ?: decisions.readLegacyStructure(src.key(clip.version))?.let {
                        runCatching { clip.decode(it) }.onFailure(trace::badCache).getOrNull()
                    }
                }
                // Each pair is judged in its own direction. Ask for missing structure in the same call.
                val combinations = listOfNotNull(tail, midA).flatMap { left ->
                    listOfNotNull(head, midB).map { right -> left to right }
                }
                val clips = combinations.size
                for ((left, right) in combinations) {
                    ensureCurrent()
                    val analysis = GeminiPair(left, right)
                    val id = analysis.key(sourceA, sourceB)
                    trace.next("双曲判断 ${advice.size + 1}/$clips")
                    progress("正在分析两首歌的衔接\u2002第${advice.size + 1}/${clips}组")
                    var cached: PairAssessment? = null
                    decisions.readBinary(GeminiCache.Store.Pair, listOf(id)) { _, bytes ->
                        cached = runCatching { analysis.unpack(bytes) }.onFailure(trace::badCache).getOrNull()
                    }
                    val result = cached
                    val assessment = if (result != null) {
                        hits++
                        result
                    } else {
                        if (automatic?.settings?.cacheOnly == true) {
                            throw GeminiFailure("自动生成 AI 过渡已关闭，缺少双曲分析数据。")
                        }
                        val nextKey = keys ?: return@runInterruptible null
                        try {
                            assessPair(analysis, id, pathA, pathB, known(left, sourceA),
                                known(right, sourceB), nextKey, trace, ::ensureCurrent)
                        } catch (e: IOException) {
                            ensureCurrent()
                            if (automatic != null || advice.isEmpty()) throw e
                            trace.failure(e)
                            incomplete = true
                            break
                        }
                    }
                    completed++
                    cells.putIfAbsent(left, assessment.out)
                    cells.putIfAbsent(right, assessment.into)
                    advice[left.start to right.start] = assessment.advice
                }
                fun passage(event: SectionSearch.Event?, clip: GeminiStructure?): SectionSearch.Passage? {
                    if (event == null || clip == null) return null
                    return cells[clip]?.let { SectionSearch.Passage(event, it) }
                }
                val passageA = passage(eventA, midA)
                val passageB = passage(eventB, midB)
                val scorer = RenderedMixScorer(pathA, pathB, b.duration) {
                    ensureCurrent()
                    trace.next("本地渲染评分")
                    progress("正在本机渲染并比较混音…")
                }
                trace.next("生成过渡方案", "clips=$clips cacheHits=$hits")
                progress("正在比较切点和混音方式…")
                val candidates = StructurePlanning.generateAcrossSections(
                    a, b, x, y, cells.getValue(tail), cells.getValue(head), lengthA, lengthB,
                    gains, scorer, passageA, passageB, advice
                )
                ensureCurrent()
                val options = candidates.filter { it.plan.fits(lengthA, lengthB) }
                if (automatic != null && scorer.rendered == 0) throw GeminiFailure("本地混音评分未完成。")
                if (automatic != null && options.isEmpty()) throw GeminiFailure("没有可用的自动过渡。")
                if (options.isNotEmpty()) {
                    val id = AutomaticTransition.presetKey(sourceA, sourceB)
                    val bytes = AutomaticTransition.packCandidates(options, incomplete)
                    synchronized(decisions) {
                        ensureCurrent()
                        decisions.writeBinary(GeminiCache.Store.Automatic, id, bytes)
                        presetRevision.value++
                    }
                }
                trace.finish("渲染数=${scorer.rendered} 过渡方案数=${options.size}")
                GeneratedTransitions(options, hits, scorer.rendered, clips = completed, incomplete = incomplete)
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            trace.finish("任务已取消")
            throw cancelled
        } catch (failure: Exception) {
            throw trace.failure(failure)
        } finally {
            generatingPair.value = null
            deciding.unlock()
        }
    }

    fun clearAnalysis() {
        stopPreview()
        tracks.clearAnalysis()
        synchronized(recommendations) { recommendations.clear() }
        synchronized(this) {
            cachedKey = null
            cachedWav = null
            synchronized(decisions) {
                decisions.clear()
                automaticSong.value = null
                automaticClips.value = emptySet()
                failedClips.value = emptySet()
                analysisRevision.value++
            }
        }
    }

    fun storageInfo(): StorageInfo {
        val count = tracks.trackCount()
        fun bytes(path: Path): Long = try {
            if (Files.isRegularFile(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) Files.size(path) else 0L
        } catch (_: java.nio.file.NoSuchFileException) {
            // SQLite may remove a sidecar between the directory lookup and the size check.
            0L
        }
        fun journals(name: String) = listOf("-wal", "-shm", "-journal").sumOf { bytes(cache.resolve(name + it)) }
        val runtime = cache.resolveSibling("runtime")
        val runtimeBytes = if (Files.isDirectory(runtime)) {
            Files.walk(runtime).use { files -> files.mapToLong { bytes(it) }.sum() }
        } else 0L
        val analysis = tracks.databaseName
        return StorageInfo(
            tracks = count,
            database = bytes(cache.resolve(analysis)) + bytes(cache.resolve("gemini.sqlite3")),
            journal = journals(analysis) + journals("legacy.sqlite3") + journals("gemini.sqlite3"),
            history = bytes(cache.resolve("legacy.sqlite3")) + tracks.looseSize(),
            hostIndex = bytes(cache.resolve("host-symbols.gz")),
            runtime = runtimeBytes
        )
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
        Thread({ beatModels.values.forEach { runCatching { it.close() } } }, "AutoMix-BeatWorker-Close").apply {
            isDaemon = true
            start()
        }
    }
}

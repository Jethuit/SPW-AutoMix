package automix

import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint.MediaItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import java.io.ByteArrayInputStream
import java.io.IOException
import java.nio.file.Path
import java.nio.file.Files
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
    val mode: AnalysisAlgorithm,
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
    private val masterVolume: () -> Float? = { null },
    private val autoPauseHost: () -> Unit = {}
) {
    private var previewThread: Thread? = null
    private var clip: Clip? = null
    private var closed = false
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
            queueCompletion(a, first.first, algorithm)
            queueCompletion(b, second.first, algorithm)
            plan
        }
    }

    suspend fun analyzePair(a: String, b: String, algorithm: MixAlgorithm): PairAnalysis = coroutineScope {
        val mode = analysisMode()
        val needMix = algorithm != MixAlgorithm.Original
        val pendingA = async { runInterruptible(Dispatchers.IO) { tracks.trackAndMix(a, BeatCoverage.Outro, needMix, mode) } }
        val pendingB = async { runInterruptible(Dispatchers.IO) { tracks.trackAndMix(b, BeatCoverage.Intro, needMix, mode) } }
        val (first, featuresA) = pendingA.await()
        val (second, featuresB) = pendingB.await()
        runInterruptible(Dispatchers.IO) {
            val recommendation = recommend(a, b, first.profile to featuresA, second.profile to featuresB, algorithm)
            PairAnalysis(first, second, recommendation, queueCompletion(a, first.profile, algorithm), queueCompletion(b, second.profile, algorithm))
        }
    }

    private fun queueCompletion(path: String, profile: DspProfile, algorithm: MixAlgorithm): CompletableFuture<DspTrackAnalysis>? =
        if (profile.beatCoverage == BeatCoverage.Full) null else runCatching { tracks.finishInBackground(path, profile, algorithm != MixAlgorithm.Original) }.getOrNull()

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
            prepared?.plan, prepared?.reasons.orEmpty(), prepared?.candidates.orEmpty()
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
            MixAlgorithm.Fusion -> FusionPlanning.transition(first, second, featuresA, featuresB, key.dropsA, key.dropsB)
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
        paths: List<String?>, algorithm: MixAlgorithm, forSequence: Boolean, onProgress: (Int) -> Unit
    ): PlaylistScanResult {
        val mode = analysisMode()
        val revision = analysisRevision.value
        var firstError: String? = null
        var analyzed = 0
        val summaries = HashMap<Int, PlaylistTrackSummary>()
        val byPath = HashMap<String, PlaylistTrackSummary?>()
        for ((index, path) in paths.withIndex()) {
            coroutineContext.ensureActive()
            if (analysisRevision.value != revision) throw kotlinx.coroutines.CancellationException("分析缓存已清空")
            if (path != null) {
                try {
                    if (path !in byPath) {
                        byPath[path] = runInterruptible(Dispatchers.IO) {
                            val (profile, features) = profile(path, algorithm, AnalysisPriority.Background, mode = mode)
                            if (!forSequence) null else when (algorithm) {
                                MixAlgorithm.Spotify, MixAlgorithm.Fusion -> SpotifyMixPlanning.sequenceTrack(index, profile, features)
                                MixAlgorithm.Original -> DspPlanning.sequenceTrack(profile)
                            }
                        }
                    }
                    byPath[path]?.let { summaries[index] = it }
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
        return PlaylistScanResult(analyzed, firstError, mode, summaries)
    }

    suspend fun sequenceTracks(
        paths: List<String?>,
        algorithm: MixAlgorithm,
        anchorFirst: Boolean,
        scanned: Map<Int, PlaylistTrackSummary> = emptyMap(),
        mode: AnalysisAlgorithm = analysisMode()
    ): PlaylistSequenceResult {
        val result = runInterruptible(Dispatchers.IO) {
            if (algorithm != MixAlgorithm.Original) {
                val input = paths.mapIndexed { index, path ->
                    (scanned[index] as? SpotifyMixPlanning.Track)?.copy(index = index)
                        ?: path?.let { tracks.cachedMix(it, mode) }?.let { (profile, features) ->
                            SpotifyMixPlanning.sequenceTrack(index, profile, features)
                        }
                }
                SpotifyMixPlanning.sequence(input, anchorFirst)
            } else {
                val input = paths.mapIndexed { index, path ->
                    scanned[index] as? DspPlanning.SequenceTrack
                        ?: path?.let { tracks.cachedProfile(it, mode) }?.let(DspPlanning::sequenceTrack)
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

    val analysisRevision = kotlinx.coroutines.flow.MutableStateFlow(0)
    private val decisions = GeminiCache(cache.resolve("gemini.sqlite3"))
    fun automaticUsage() = decisions.automaticUsage()
    fun embeddingUsage() = decisions.automaticUsage(budget = GeminiCache.Budget.Embedding)
    val automaticIndexRevision = kotlinx.coroutines.flow.MutableStateFlow(0)
    private val deciding = Mutex()
    private val indexing = Mutex()

    suspend fun libraryIndex(
        anchor: MediaItem, library: List<MediaItem>
    ) = runInterruptible(Dispatchers.IO) {
        EmbeddingIndex.load(anchor, library, tracks, decisions, analysisRevision.value)
    }

    // Keep only one page of 3072-dimensional vectors live while scanning large libraries.
    suspend fun nextSong(anchor: MediaItem, candidates: List<MediaItem>, checkPlaying: () -> Unit) =
        runInterruptible(Dispatchers.IO) {
            var best: EmbeddingIndex.Match? = null
            for (page in candidates.asSequence().chunked(512)) {
                checkPlaying()
                val index = EmbeddingIndex.load(anchor, page, tracks, decisions, analysisRevision.value)
                val next = index.rank(false, EmbeddingIndex.DIMENSIONS).firstOrNull() ?: continue
                if (best == null || next.similarity > best.similarity) best = next
            }
            best
        }

    suspend fun completePlayingSong(index: EmbeddingIndex, limit: Int, checkPlaying: () -> Unit) {
        val anchor = index.songs.first()
        val missing = listOf(anchor.head, anchor.tail).filter { it.vector == null }
        if (missing.isEmpty()) return
        if (limit <= 0 || embeddingUsage() + missing.size > limit) throw GeminiFailure("今日补建额度不足")
        indexClips(index, missing, null, automatic = SongSettings(limit), checkPlaying = checkPlaying) {}
        if (!anchor.ready) throw GeminiFailure("当前歌曲补建未完成")
    }

    suspend fun indexClips(
        index: EmbeddingIndex, approved: List<EmbeddingIndex.Clip>, key: String?,
        automatic: SongSettings? = null, checkPlaying: (() -> Unit)? = null, progress: (Int) -> Unit
    ): Int {
        if (!indexing.tryLock()) throw GeminiFailure("已有曲库建库任务，请稍后重试。")
        val trace = GeminiTrace()
        try {
            return runInterruptible(Dispatchers.IO) {
                val token = geminiKey(key) ?: throw GeminiFailure("请在插件配置保存 Gemini API Key，或输入临时密钥。")
                var failed = 0
                var lastRequest = 0L
                for ((i, clip) in approved.withIndex()) {
                    fun ensureCurrent() {
                        checkDspInterrupted()
                        checkPlaying?.invoke()
                        if (index.revision != analysisRevision.value || tracks.source(clip.source.path.toString()) != clip.source) {
                            throw GeminiFailure("文件或缓存已变化，请重新打开曲库匹配。")
                        }
                    }
                    ensureCurrent()
                    val bytes = try {
                        clip.request()
                    } catch (e: GeminiFailure) {
                        throw e
                    } catch (_: IOException) {
                        failed++
                        progress(i + 1)
                        continue
                    }
                    // Keep 20 s samples below the default audio throughput budget. Never auto-retry.
                    val elapsed = (System.nanoTime() - lastRequest) / 1_000_000
                    if (lastRequest != 0L && elapsed < 1800) Thread.sleep(1800 - elapsed)
                    ensureCurrent()
                    if (automatic != null) {
                        if (!decisions.reserveAutomatic(automatic.uploadLimit, budget = GeminiCache.Budget.Embedding)) {
                            throw GeminiFailure("今日补建额度已用完")
                        }
                        ensureCurrent()
                    }
                    lastRequest = System.nanoTime()
                    val vector = EmbeddingIndex.decode(GeminiCues.send(token, bytes, trace, embed = true))
                    ensureCurrent()
                    synchronized(decisions) {
                        if (index.revision != analysisRevision.value) throw GeminiFailure("分析缓存已清除。")
                        decisions.writeBinary(GeminiCache.Store.Vector, clip.id, EmbeddingIndex.pack(vector))
                        clip.vector = vector
                        if (automatic != null) automaticIndexRevision.value++
                    }
                    progress(i + 1)
                }
                trace.finish("建库片段=${approved.size} 解码跳过=$failed")
                failed
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            throw trace.failure(failure)
        } finally {
            indexing.unlock()
        }
    }

    private fun geminiKey(key: String?): String? = key ?: try {
        geminiKeys?.read()
    } catch (_: Exception) {
        throw GeminiFailure("无法读取已保存的密钥，请在插件配置的「Gemini API Key」中重新保存或清除。")
    }

    private fun assessPair(
        analysis: GeminiPair, id: String, pathA: String, pathB: String, knownA: List<MusicCell>?,
        knownB: List<MusicCell>?, token: String, trace: GeminiTrace, automatic: AutomaticRequest?, ensureCurrent: () -> Unit
    ): PairAssessment {
        val bytes = analysis.request(pathA, pathB, knownA == null, knownB == null)
        ensureCurrent()
        if (automatic != null) {
            if (!decisions.reserveAutomatic(automatic.settings.dailyLimit)) {
                throw GeminiFailure("已达到今日自动请求上限。")
            }
            ensureCurrent()
        }
        val response = GeminiCues.send(token, bytes, trace)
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

    suspend fun generateTransitions(
        pathA: String, pathB: String, requestedLengthA: Long?, requestedLengthB: Long?, key: String?, gains: PreviewGains,
        joint: Boolean = false, automatic: AutomaticRequest? = null, progress: (String) -> Unit = {}
    ): GeneratedTransitions? {
        require(automatic == null || joint)
        val trace = GeminiTrace()
        if (!deciding.tryLock()) throw trace.failure(GeminiFailure("上一组分析尚未完成，请稍后重试。"))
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
                val autoKey = automatic?.let {
                    AutomaticTransition.key(sourceA, sourceB, mode, gains, it.settings.sections)
                }
                if (autoKey != null) {
                    var cached: Plan? = null
                    decisions.readBinary(GeminiCache.Store.Automatic, listOf(autoKey)) { _, bytes ->
                        cached = runCatching { AutomaticTransition.unpack(bytes) }.onFailure(trace::badCache).getOrNull()
                    }
                    cached?.let {
                        ensureCurrent()
                        trace.finish("自动转场命中缓存")
                        return@runInterruptible GeneratedTransitions(listOf(FusionCandidate("Gemini", it)), 1, 0, 0, false, true)
                    }
                }
                trace.next("全曲搜索段落变化")
                progress("正在寻找两首歌的转场位置…")
                val priority = if (automatic == null) AnalysisPriority.Editor else AnalysisPriority.Background
                val (a, x) = profile(pathA, MixAlgorithm.Fusion, priority, BeatCoverage.Full, mode)
                val (b, y) = profile(pathB, MixAlgorithm.Fusion, priority, BeatCoverage.Full, mode)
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
                val apiKey by lazy { geminiKey(key) }
                var hits = 0
                var clips = 0
                var incomplete = false
                val scorer = RenderedMixScorer(pathA, pathB, b.duration) {
                    ensureCurrent()
                    trace.next("本地渲染评分")
                    progress("正在本机渲染并比较混音…")
                }
                fun generate(
                    out: List<MusicCell>, into: List<MusicCell>, middleA: SectionSearch.Passage?,
                    middleB: SectionSearch.Passage?, advice: Map<Pair<Double, Double>, PairAdvice>? = null
                ): GeneratedTransitions {
                    trace.next("生成转场方案", "joint=$joint clips=$clips cacheHits=$hits")
                    progress("正在比较切点和混音方式…")
                    val candidates = StructurePlanning.generateAcrossSections(a, b, x, y, out, into, lengthA, lengthB,
                        gains, scorer, middleA, middleB, advice)
                    ensureCurrent()
                    if (autoKey != null) {
                        if (scorer.rendered == 0) throw GeminiFailure("本地混音评分未完成。")
                        val best = candidates.firstOrNull { it.plan.fits(lengthA, lengthB) }
                            ?: throw GeminiFailure("没有可用的自动转场。")
                        synchronized(decisions) {
                            ensureCurrent()
                            decisions.writeBinary(GeminiCache.Store.Automatic, autoKey, AutomaticTransition.pack(best.plan))
                        }
                        trace.finish("自动转场 · 渲染数=${scorer.rendered} · ${best.label}")
                        return GeneratedTransitions(listOf(best), hits, scorer.rendered, clips, false, true)
                    }
                    trace.finish("渲染数=${scorer.rendered} 转场方案数=${candidates.size}")
                    return GeneratedTransitions(candidates, hits, scorer.rendered, clips, incomplete, joint)
                }
                if (joint) {
                    val midA = eventA?.let { GeminiStructure(a, levelsA, lengthA, true, it.time) }
                    val midB = eventB?.let { GeminiStructure(b, levelsB, lengthB, false, it.time) }
                    val cells = mutableMapOf<GeminiStructure, List<MusicCell>>()
                    val advice = mutableMapOf<Pair<Double, Double>, PairAdvice>()
                    fun known(clip: GeminiStructure, src: DspTrackCache.Source): List<MusicCell>? {
                        return cells[clip] ?: decisions.read(src.key(clip.version))?.let {
                            runCatching { clip.decode(it) }.onFailure(trace::badCache).getOrNull()
                        }
                    }
                    // Each pair is judged in its own direction. Ask for missing structure in the same call.
                    val combinations = listOfNotNull(tail, midA).flatMap { left ->
                        listOfNotNull(head, midB).map { right -> left to right }
                    }
                    clips = combinations.size
                    for ((left, right) in combinations) {
                        ensureCurrent()
                        val analysis = GeminiPair(left, right)
                        val id = analysis.key(sourceA, sourceB)
                        trace.next("双曲判断 ${advice.size + 1}/$clips")
                        progress("正在分析两首歌的衔接 · 第 ${advice.size + 1} / $clips 组")
                        var cached: PairAssessment? = null
                        decisions.readBinary(GeminiCache.Store.Pair, listOf(id)) { _, bytes ->
                            cached = runCatching { analysis.unpack(bytes) }.onFailure(trace::badCache).getOrNull()
                        }
                        val result = cached
                        val assessment = if (result != null) {
                            hits++
                            result
                        } else {
                            if (automatic != null) {
                                val limit = automatic.settings.dailyLimit
                                if (limit == 0) throw GeminiFailure("仅用缓存，缺少双曲分析。")
                                if (decisions.automaticUsage() >= limit) throw GeminiFailure("已达到今日自动请求上限。")
                            }
                            val token = apiKey ?: return@runInterruptible null
                            try {
                                assessPair(analysis, id, pathA, pathB, known(left, sourceA),
                                    known(right, sourceB), token, trace, automatic, ::ensureCurrent)
                            } catch (e: IOException) {
                                ensureCurrent()
                                if (automatic != null || advice.isEmpty()) throw e
                                trace.failure(e)
                                incomplete = true
                                break
                            }
                        }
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
                    return@runInterruptible generate(cells.getValue(tail), cells.getValue(head), passageA, passageB, advice)
                }
                fun analyze(path: String, source: DspTrackCache.Source, clip: GeminiStructure): List<MusicCell>? {
                    clips++
                    progress("正在分析第 $clips 个乐段…")
                    val id = source.key(clip.version)
                    val cached = decisions.read(id)?.let {
                        runCatching { clip.decode(it) }.onFailure(trace::badCache).getOrNull()
                    }
                    if (cached != null) {
                        hits++
                        return cached
                    }
                    val token = apiKey ?: return null
                    val bytes = clip.request(path)
                    ensureCurrent()
                    val response = GeminiCues.post(token, bytes, trace)
                    trace.next("校验乐段结构")
                    val cells = try {
                        clip.decode(response)
                    } catch (_: Exception) {
                        throw GeminiFailure("乐段结果不完整，请重试。已保留当前方案。")
                    }
                    ensureCurrent()
                    synchronized(decisions) {
                        if (revision == analysisRevision.value) decisions.write(id, response)
                    }
                    return cells
                }
                trace.next("识别 A 曲尾段")
                val out = analyze(pathA, sourceA, tail)
                trace.next("识别 B 曲开头")
                val into = analyze(pathB, sourceB, head)
                if (out == null || into == null) {
                    trace.finish("等待输入密钥，未上传")
                    return@runInterruptible null
                }
                fun extra(path: String, source: DspTrackCache.Source, clip: GeminiStructure, event: SectionSearch.Event): SectionSearch.Passage? {
                    trace.next("识别候选段落")
                    return try {
                        val cells = analyze(path, source, clip) ?: return null
                        SectionSearch.Passage(event, cells)
                    } catch (e: IOException) {
                        ensureCurrent()
                        trace.failure(e)
                        incomplete = true
                        null
                    }
                }
                val middleA = eventA?.let {
                    extra(pathA, sourceA, GeminiStructure(a, levelsA, lengthA, true, it.time), it)
                }
                val middleB = eventB?.let {
                    extra(pathB, sourceB, GeminiStructure(b, levelsB, lengthB, false, it.time), it)
                }
                if (!incomplete && (eventA != null && middleA == null || eventB != null && middleB == null)) {
                    trace.finish("等待输入密钥，未上传")
                    return@runInterruptible null
                }
                generate(out, into, middleA, middleB)
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            trace.finish("任务已取消")
            throw cancelled
        } catch (failure: Exception) {
            throw trace.failure(failure)
        } finally {
            deciding.unlock()
        }
    }

    suspend fun findCues(
        pathA: String, pathB: String, lengthA: Long, lengthB: Long,
        key: String?, refresh: Boolean
    ): GeminiResult? {
        val trace = GeminiTrace()
        if (!deciding.tryLock()) throw trace.failure(GeminiFailure("上一组切点仍在分析，请稍后重试。"))
        try {
            return runInterruptible(Dispatchers.IO) {
                val revision = analysisRevision.value
                val mode = analysisMode()
                trace.next("读取音源", "mode=$mode refresh=$refresh")
                val sourceA = tracks.source(pathA)
                val sourceB = tracks.source(pathB)
                trace.next("分析 A 轨")
                val (a, x) = profile(pathA, MixAlgorithm.Fusion, AnalysisPriority.Editor, BeatCoverage.Outro, mode)
                trace.next("分析 B 轨")
                val (b, y) = profile(pathB, MixAlgorithm.Fusion, AnalysisPriority.Editor, BeatCoverage.Intro, mode)
                trace.next("生成候选切点")
                val local = recommend(pathA, pathB, a to x, b to y, MixAlgorithm.Fusion).candidates
                val windows = FusionPlanning.geminiWindows(a, b, x, y, lengthA, lengthB, local)
                val (out, into, bars) = windows
                trace.next("校验候选", "A=${out.points.size} B=${into.points.size} bars=$bars")
                val version = "${DecisionAudio.CACHE_ID}:3:$mode:$bars:${windows.seconds}"
                val id = sourceA.key("$version:$out") + sourceB.key("$version:$into")
                fun ensureCurrent() {
                    checkDspInterrupted()
                    if (revision != analysisRevision.value || mode != analysisMode() ||
                        tracks.source(pathA) != sourceA || tracks.source(pathB) != sourceB) {
                        throw GeminiFailure("音源或分析设置已变更，请重试。")
                    }
                }
                trace.next("读取转场缓存")
                val cached = if (refresh) null else decisions.read(id)?.let {
                    runCatching { GeminiCues.decode(it, windows, a, b, cached = true) }.onFailure(trace::badCache).getOrNull()
                }
                var response: String? = null
                val result = cached ?: run {
                    trace.next("读取 Gemini 密钥")
                    val apiKey = geminiKey(key)
                    if (apiKey == null) {
                        trace.finish("等待输入密钥，未上传")
                        return@runInterruptible null
                    }
                    val bytes = GeminiCues.request(pathA, pathB, windows, trace)
                    trace.next("检查上传条件", "requestBytes=${bytes.size}")
                    ensureCurrent()
                    val answer = GeminiCues.post(apiKey, bytes, trace)
                    trace.next("校验 Gemini 切点和混法")
                    response = answer
                    try {
                        GeminiCues.decode(answer, windows, a, b)
                    } catch (_: IllegalArgumentException) {
                        throw GeminiFailure("返回的切点或混法无效，已保留当前方案。")
                    } catch (_: NoSuchElementException) {
                        throw GeminiFailure("返回的切点或混法不完整，已保留当前方案。")
                    }
                }
                trace.next("检查转场时长", "cacheHit=${result.cached} cuesClear=${result.cuesClear} mixClear=${result.mixClear}")
                val plan = result.plan
                if (!plan.fits(lengthA, lengthB)) throw GeminiFailure("切点剩余时长不足，已保留当前方案。")
                ensureCurrent()
                response?.let { answer ->
                    trace.next("写入转场缓存")
                    synchronized(decisions) {
                        if (revision == analysisRevision.value) decisions.write(id, answer)
                    }
                }
                trace.finish("转场分析成功 bars=${plan.bars}")
                result
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            trace.finish("任务已取消")
            throw cancelled
        } catch (failure: Exception) {
            throw trace.failure(failure)
        } finally {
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

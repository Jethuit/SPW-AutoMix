@file:OptIn(
    androidx.compose.runtime.InternalComposeApi::class,
    androidx.compose.ui.ExperimentalComposeUiApi::class,
    com.moriafly.salt.ui.UnstableSaltUiApi::class,
    com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class
)
package automix

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.*
import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint.MediaItem
import com.xuncorp.spw.workshop.api.WorkshopApi
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlin.math.*

internal data class TrackWaves(
    val low: IntArray,
    val source: DspWaveform,
    val beats: DoubleArray,
    val downbeats: DoubleArray,
    val duration: Double,
    val lufs: Double,
    val keyLabel: String?
) {
    val mid get() = source.mid
    val high get() = source.high
}

internal fun DspTrack.displayWave(outgoing: Boolean, previous: TrackWaves? = null): TrackWaves {
    val key = if (outgoing) profile.outroKey else profile.introKey
    // The overview and the detailed deck use the same low-frequency samples.
    val low = if (previous != null && previous.source === waveform) previous.low else {
        IntArray(waveform.peaks.size) { i -> max(waveform.peaks[i], waveform.low.getOrElse(i) { 0 }) }
    }
    return TrackWaves(
        low, waveform, profile.beats, profile.downbeats, profile.duration, profile.lufs,
        key?.let { "${it.name} · ${it.camelot}" } ?: TrackAnalysisMetadata(profile).keyLabel
    )
}

internal suspend fun PairAnalysis.editorSnapshot(previous: PairAnalysisSnapshot?) = withContext(Dispatchers.Default) {
    PairAnalysisSnapshot(
        a.displayWave(outgoing = true, previous = previous?.waveA),
        b.displayWave(outgoing = false, previous = previous?.waveB),
        recommendation.plan, recommendation.reasons, recommendation.candidates
    )
}

internal data class PairAnalysisSnapshot(
    val waveA: TrackWaves,
    val waveB: TrackWaves,
    val autoPlan: Plan?,
    val reasons: List<String>,
    val candidates: List<FusionCandidate> = emptyList()
)

internal class EditorLibrary(val tracks: List<MediaItem>) {
    val paths = tracks.associate { playlistRowKey(it.id) to it.path }
    private val loadedAt = System.nanoTime()

    fun freshForFirstOpen(): Boolean = tracks.isNotEmpty() &&
        System.nanoTime() - loadedAt < java.util.concurrent.TimeUnit.SECONDS.toNanos(15)
}

internal data class PairSnapshotKey(
    val pair: String,
    val pathA: String,
    val pathB: String,
    val mode: MixAlgorithm,
    val analysis: AnalysisAlgorithm = AnalysisAlgorithm.Legacy,
    val revision: Int = 0
)

internal data class EditorPair(
    val outgoing: MediaItem?,
    val incoming: MediaItem?,
    val rowKeys: Pair<String, String>? = null
) {
    fun isSameSelection(other: EditorPair): Boolean =
        outgoing?.id == other.outgoing?.id && incoming?.id == other.incoming?.id &&
            (rowKeys == null || other.rowKeys == null || rowKeys == other.rowKeys)

    companion object {
        fun displayed(queue: QueueView, pinned: EditorPair?) =
            pinned ?: EditorPair(
                queue.nextPair?.first ?: queue.entries.firstOrNull { it.displayIndex == queue.currentIndex }?.item,
                queue.nextPair?.second,
                queue.nextPairQueueIds?.let { (a, b) -> a.toString() to b.toString() }
            )
    }
}

internal class AutoMixUiCache {
    var initialLoad: Deferred<EditorLibrary?>? = null
    var catalog: EditorLibrary? = null
    val library get() = catalog?.tracks.orEmpty()
    val initialized get() = catalog != null
    var queueSource: Any? = null
    var queue: QueueView = QueueView()
    var playlists: List<SpwPlaylist> = emptyList()
    var selectedPlaylistId: String? = null
    var pinnedPair: EditorPair? = null
    val covers = PlaylistCoverStore()
    private val metadata = mutableStateMapOf<String, TrackAnalysisMetadata>()
    private val metadataOrder = LinkedHashSet<String>()
    val trackMetadata: Map<String, TrackAnalysisMetadata> get() = metadata
    val pairCache = object : LinkedHashMap<PairSnapshotKey, PairAnalysisSnapshot>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<PairSnapshotKey, PairAnalysisSnapshot>) = size > 12
    }
    val editHistories = object : LinkedHashMap<String, TransitionEditHistory>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, TransitionEditHistory>) = size > 64
    }
    val drafts = mutableStateMapOf<String, Plan>()

    fun putTrackMetadata(path: String, value: TrackAnalysisMetadata?) {
        metadataOrder.remove(path)
        if (value == null) {
            metadata.remove(path)
            return
        }
        metadataOrder.add(path)
        if (metadata[path] != value) metadata[path] = value
        if (metadataOrder.size > 1024) {
            val oldest = metadataOrder.first()
            metadataOrder.remove(oldest)
            metadata.remove(oldest)
        }
    }

    fun clearMetadata() {
        metadata.clear()
        metadataOrder.clear()
    }

    var analysisRevision by mutableStateOf(0)
        private set

    fun clearAnalysis() {
        analysisRevision++
        pairCache.clear()
        clearMetadata()
    }

    fun clearEdits() {
        drafts.clear()
        editHistories.clear()
        clearAnalysis()
    }
}

internal fun normPathStr(p: String): String = p.trim().replace('/', '\\').lowercase()


internal enum class PlanWrite { Save, Delete }

internal data class SpwPlaylistTrack(
    val item: MediaItem,
    val syncTrackId: String,
    val memberIndex: Int = 0,
    val rowKey: String = syncTrackId
)
internal data class PlaylistMember(val syncTrackId: String, val path: String?)

internal data class SpwPlaylist(
    val id: String,
    val title: String,
    val tracks: List<SpwPlaylistTrack>,
    val members: List<PlaylistMember>,
    val trackSort: Int = 0,
    val descending: Boolean = false
)

internal class EditorLibraryState(
    internal val plugin: MainPlugin,
    private val cache: AutoMixUiCache,
    private val scope: CoroutineScope,
    private val canCommitState: State<Boolean>
) {
    var catalog by mutableStateOf(cache.catalog)
        private set
    val library get() = catalog?.tracks.orEmpty()
    var queue by mutableStateOf(if (cache.queueSource === plugin.bridge?.queueStates()?.value) cache.queue else QueueView())
        private set
    var playlists by mutableStateOf(cache.playlists)
        private set
    var selectedPlaylistId by mutableStateOf(cache.selectedPlaylistId)
        private set
    var playlistNote by mutableStateOf("")
        private set
    var scanJob by mutableStateOf<Job?>(null)
        private set
    var scanProgress by mutableStateOf<Pair<Int, Int>?>(null)
        private set
    var scanningQueue by mutableStateOf(false)
        private set
    var applyingQueueOrder by mutableStateOf(false)
        private set
    var scanNote by mutableStateOf("")
        private set
    private var pinnedPair by mutableStateOf(cache.pinnedPair)
    val writingPlans = mutableStateMapOf<String, PlanWrite>()
    val following get() = pinnedPair == null
    val displayedPair get() = EditorPair.displayed(queue, pinnedPair)
    var playlistTab by mutableStateOf("recommend")
        private set
    val trackMetadata get() = cache.trackMetadata
    var query by mutableStateOf("")
    var choosingStart by mutableStateOf(false)
        private set
    val pickingStart get() = choosingStart || displayedPair.outgoing == null
    val panelView get() = when {
        query.isNotBlank() -> "search"
        playlistTab == "recommend" && pickingStart -> "library"
        else -> playlistTab
    }

    fun openStartPicker() {
        query = ""
        choosingStart = true
        selectTab("recommend")
    }

    fun chooseTrack(track: MediaItem, asStart: Boolean = pickingStart) {
        val pair = displayedPair
        if (asStart) {
            showPair(EditorPair(track, pair.incoming?.takeUnless { it.id == track.id }))
            query = ""
            selectTab("recommend")
        } else if (track.id != pair.outgoing?.id) {
            showPair(EditorPair(pair.outgoing, track))
        }
    }

    fun putTrackMetadata(path: String, value: TrackAnalysisMetadata) = cache.putTrackMetadata(path, value)
    val savedPairLibraryReady get() = cache.initialized && !refreshing
    val covers get() = cache.covers
    private var metadataRevision by mutableStateOf(0)
    var message by mutableStateOf(if (cache.initialized) "" else "正在读取队列与曲库…")
        private set
    var queueNote by mutableStateOf("")
        private set
    var refreshing by mutableStateOf(!cache.initialized)
        private set
    var movingQueue by mutableStateOf(false)
        private set
    var movingPlaylist by mutableStateOf(false)
        private set
    val activePlaylist get() = playlists.firstOrNull { it.id == selectedPlaylistId }

    fun hasUnsavedDraft(key: String, savedPlan: Plan?): Boolean =
        plugin.drafts[key]?.let { it != savedPlan } == true

    private val queueEntries get() = queue.entries

    fun showPair(selection: EditorPair?) {
        choosingStart = false
        pinnedPair = selection
        cache.pinnedPair = selection
    }

    fun selectPair(selection: EditorPair) {
        if (!choosingStart && pinnedPair == null && selection.isSameSelection(displayedPair)) return
        showPair(selection)
    }

    fun selectPair(pair: Pair<MediaItem, MediaItem>, keys: Pair<String, String>? = null) =
        selectPair(EditorPair(pair.first, pair.second, keys))

    fun selectTab(tab: String) {
        playlistTab = tab
    }

    suspend fun awaitMotionSettled() {
        if (!canCommitState.value) snapshotFlow { canCommitState.value }.first { it }
    }

    private suspend fun buildSpwPlaylists(bridge: HostPlayback, tracks: List<MediaItem>): List<SpwPlaylist> =
        withContext(Dispatchers.IO) {
            val sources = bridge.loadPlaylists()
            val byId = tracks.associateBy { it.id }
            val byPath = tracks.associateBy { normPathStr(it.path) }
            sources.map { source ->
                val entries = source.tracks.map { track ->
                    val item = (track.id?.let(byId::get)) ?: track.path?.let { byPath[normPathStr(it)] }
                    PlaylistMember(track.syncTrackId, item?.path ?: track.path?.takeIf { it.isNotBlank() }) to item
                }
                val seenSyncIds = mutableMapOf<String, Int>()
                val mapped = entries.mapIndexedNotNull { memberIndex, (entry, item) ->
                    item?.let {
                        val occurrence = seenSyncIds[entry.syncTrackId] ?: 0
                        seenSyncIds[entry.syncTrackId] = occurrence + 1
                        SpwPlaylistTrack(it, entry.syncTrackId, memberIndex, "${entry.syncTrackId}#$occurrence")
                    }
                }
                SpwPlaylist(source.id, source.title, mapped, entries.map { it.first }, source.sort, source.descending)
            }
        }

    private suspend fun loadSpwPlaylists(tracks: List<MediaItem>) {
        if (tracks.isEmpty()) {
            val cleared = playlists.map { playlist ->
                playlist.copy(tracks = emptyList(), members = playlist.members.map { it.copy(path = null) })
            }
            playlists = cleared
            cache.playlists = cleared
        }
        val bridge = plugin.bridge ?: return
        try {
            val parsed = buildSpwPlaylists(bridge, tracks)
            awaitMotionSettled()
            playlists = parsed
            cache.playlists = parsed
            if (selectedPlaylistId == null || parsed.none { it.id == selectedPlaylistId }) {
                val nextId = (parsed.firstOrNull { it.tracks.size >= 2 } ?: parsed.firstOrNull())?.id
                selectedPlaylistId = nextId
                cache.selectedPlaylistId = nextId
            }
            playlistNote = ""
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            playlistNote = e.message ?: "读取歌单失败"
        }
    }

    private suspend fun refreshLists(deferCommit: Boolean = false) {
        if (!cache.initialized || !deferCommit) refreshing = true
        try {
            val initial = if (deferCommit) cache.initialLoad?.await() else null
            cache.initialLoad = null
            // A player can remain open for hours before the first editor visit.
            val fresh = initial?.takeIf { it.freshForFirstOpen() }
            val previous = catalog
            val next = fresh ?: plugin.loadEditorLibrary(plugin.worker)
            val unchanged = previous === next || withContext(Dispatchers.Default) { previous?.tracks == next.tracks }
            val bridge = plugin.bridge
            val states = bridge?.queueStates()
            val source = states?.value
            val mapped = if (unchanged && queue === cache.queue && cache.queueSource === source) queue else {
                withContext(Dispatchers.Default) { bridge?.queueView(source, next.tracks) ?: QueueView() }
            }
            if (deferCommit) awaitMotionSettled()
            if (!unchanged) catalog = next
            cache.catalog = catalog
            if (states?.value === source) {
                queue = mapped
                cache.queue = mapped
                cache.queueSource = source
            }
            message = if (next.tracks.size < 2) "曲库不足两首歌曲" else ""
            loadSpwPlaylists(next.tracks)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            message = "读取曲库失败，请检查曲库读取权限"
        } finally {
            refreshing = false
        }
    }

    fun savedPairLabel(key: String): String {
        val tracks = plugin.savedTracks(key)
        if (tracks == null) {
            val ids = splitPairKey(key) ?: return key
            return "${ids.first} → ${ids.second}"
        }
        fun name(track: SavedTrack) = listOf(track.title, track.artist).filter(String::isNotBlank)
            .joinToString(" · ").ifBlank { track.path }
        return "${name(tracks.outgoing)} → ${name(tracks.incoming)}"
    }

    fun savedTracks(key: String) = plugin.savedTracks(key)

    fun confirmPair(key: String, a: MediaItem, b: MediaItem) {
        val expected = plugin.plans.value[key] ?: return
        val target = pairKey(a.id, b.id)
        if (key in writingPlans || target in writingPlans) return
        writingPlans[key] = PlanWrite.Save
        writingPlans[target] = PlanWrite.Save
        scope.launch {
            try {
                withContext(Dispatchers.IO) { plugin.confirmPair(key, expected, a, b) }
                WorkshopApi.ui.toast("曲对已关联", WorkshopApi.Ui.ToastType.Success)
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                WorkshopApi.ui.toast(failure.message ?: "关联失败", WorkshopApi.Ui.ToastType.Error)
            } finally {
                writingPlans.remove(key)
                writingPlans.remove(target)
            }
        }
    }

    fun removeSavedPair(key: String) {
        val saved = plugin.plans.value[key] ?: return
        if (key in writingPlans) return
        writingPlans[key] = PlanWrite.Delete
        scope.launch {
            try {
                withContext(Dispatchers.IO) { plugin.remove(key) }
                if (plugin.drafts[key] == saved) plugin.drafts.remove(key)
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                val reason = failure.message ?: failure.javaClass.simpleName
                WorkshopApi.ui.toast("删除失败 · $reason", WorkshopApi.Ui.ToastType.Error)
            } finally {
                writingPlans.remove(key)
            }
        }
    }

    fun handleMoveQueue(fromIdx: Int, toIdx: Int, onRejected: () -> Unit) {
        val bridge = plugin.bridge
        if (bridge == null || movingQueue || scanningQueue || fromIdx !in queueEntries.indices ||
            toIdx !in queueEntries.indices || fromIdx == toIdx) {
            onRejected()
            return
        }
        val from = queueEntries[fromIdx]
        val to = queueEntries[toIdx]
        val snapshot = queue
        movingQueue = true
        queueNote = "正在同步队列顺序…"
        scope.launch {
            var confirmed = false
            try {
                confirmed = bridge.moveQueueItem(snapshot, from, to)
                if (confirmed) bridge.rescheduleAutomix()
                queueNote = if (confirmed) "已同步 SPW 播放队列顺序" else "队列顺序未确认，请刷新后重试"
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                queueNote = "播放队列调整失败 · ${e.cause?.message ?: e.message ?: e.javaClass.simpleName}"
            } finally {
                if (!confirmed) onRejected()
                movingQueue = false
            }
        }
    }

    fun handleMovePlaylist(playlistId: String, fromIdx: Int, toIdx: Int, onRejected: () -> Unit) {
        if (movingPlaylist || plugin.bridge?.canReorderPlaylists != true) {
            onRejected()
            return
        }
        val pl = playlists.firstOrNull { it.id == playlistId }
        if (pl == null || scanJob != null || pl.tracks.size != pl.members.size ||
            fromIdx !in pl.tracks.indices || toIdx !in pl.tracks.indices || fromIdx == toIdx) {
            onRejected()
            return
        }
        val nextTracks = pl.tracks.toMutableList()
            .apply { add(toIdx, removeAt(fromIdx)) }
            .mapIndexed { idx, track -> track.copy(memberIndex = idx) }
        val switchedSort = pl.trackSort != 0 || pl.descending
        movingPlaylist = true
        playlistNote = "正在同步歌单顺序…"
        playlists = playlists.map {
            if (it.id == playlistId) it.copy(
                tracks = nextTracks,
                members = nextTracks.map { track -> PlaylistMember(track.syncTrackId, track.item.path) },
                trackSort = 0,
                descending = false
            ) else it
        }
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    plugin.bridge?.reorderPlaylist(playlistId, nextTracks.map { it.syncTrackId })
                        ?: Result.failure(IllegalStateException("宿主桥接未就绪"))
                }
                result.onSuccess {
                    playlistNote = if (switchedSort) {
                        "已同步 SPW 歌单顺序（已切换为自定义正序）"
                    } else {
                        "已同步 SPW 歌单顺序"
                    }
                }.onFailure { err ->
                    playlistNote = "歌单排序写回失败：${err.message ?: err.javaClass.simpleName}"
                    loadSpwPlaylists(library)
                }
            } finally {
                movingPlaylist = false
            }
        }
    }

    fun scanTracks(paths: List<String?>, queueOrder: QueueOrder? = null) {
        if (scanJob != null) return
        val bridge = plugin.bridge
        val scanAlgorithm = plugin.algorithm.value
        val total = paths.size
        scanningQueue = queueOrder != null
        if (scanningQueue) queueNote = "" else scanNote = ""
        scanProgress = 0 to total
        fun report(text: String) {
            if (queueOrder == null) scanNote = text else queueNote = text
        }
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val scan = plugin.worker.scanPlaylist(paths, scanAlgorithm, forSequence = queueOrder != null) { done ->
                    scanProgress = done to total
                }
                metadataRevision++
                if (scan.analyzed == 0) {
                    report(listOfNotNull("没有可分析的歌曲", scan.firstTrackError).joinToString(" · "))
                    return@launch
                }
                if (queueOrder == null) {
                    report("扫描完成 · 已分析 ${scan.analyzed}/$total 首" +
                        if (scan.analyzed < total) " · ${total - scan.analyzed} 首无法分析" else "")
                    return@launch
                }

                val anchored = queueOrder.fixedPrefix > 0
                val result = plugin.worker.sequenceTracks(
                    paths,
                    scanAlgorithm,
                    anchorFirst = anchored,
                    scanned = scan.summaries,
                    mode = scan.mode
                )
                if (result.analyzed < 2) {
                    report("可分析的歌曲不足两首")
                    return@launch
                }
                val fixed = queueOrder.fixedPrefix
                val offset = (fixed - 1).coerceAtLeast(0)
                val target = queueOrder.ids.take(fixed) + result.all.map { it + offset }
                    .filter { it >= fixed }.map { queueOrder.ids[it] }
                ensureActive()
                applyingQueueOrder = true
                val outcome = withContext(NonCancellable + Dispatchers.IO) {
                    checkNotNull(bridge).reorderUpcoming(queueOrder, target)
                }
                report(when {
                    !outcome.complete && outcome.moves > 0 -> "宿主队列已变化，已停止重排 · 已确认 ${outcome.moves} 次移动"
                    !outcome.complete -> "宿主队列已变化，请重新重排"
                    outcome.moves == 0 -> "当前队列已是推荐顺序"
                    else -> "已重排接下来 ${target.size - fixed} 首歌曲"
                })
            } catch (e: CancellationException) {
                if (!applyingQueueOrder) report("扫描已取消")
                throw e
            } catch (e: Exception) {
                val error = if (queueOrder == null) "扫描失败" else "队列重排失败"
                report("$error · ${e.cause?.message ?: e.message ?: e.javaClass.simpleName}")
            } finally {
                applyingQueueOrder = false
                scanningQueue = false
                scanProgress = null
                scanJob = null
            }
        }
        scanJob = job
        job.start()
    }

    fun reorderUpcomingQueue() {
        if (movingQueue || refreshing || plugin.bridge?.canReorderQueue != true) return
        val snapshot = QueueOrder(queue.order, queue.currentIndex, queue.shuffled)
        if (snapshot.shuffled || snapshot.ids.size - snapshot.fixedPrefix < 2) return
        val pathsById = queue.entries.associate { it.queueId to it.item.path }
        val keys = snapshot.ids.drop((snapshot.fixedPrefix - 1).coerceAtLeast(0))
        scanTracks(keys.map(pathsById::get), snapshot)
    }

    fun playFromList(action: (HostPlayback) -> Unit) {
        val bridge = plugin.bridge ?: return
        try {
            plugin.worker.stopPreview()
            action(bridge)
        } catch (e: Exception) {
            val reason = e.cause?.message ?: e.message ?: "宿主播放接口不可用"
            WorkshopApi.ui.toast("播放歌曲失败 · $reason", WorkshopApi.Ui.ToastType.Error)
        }
    }

    fun queueNextTracks(tracks: List<MediaItem>) {
        val bridge = plugin.bridge ?: return
        if (tracks.isEmpty()) return
        try {
            bridge.addTracksToPlayNext(tracks)
        } catch (e: Exception) {
            val reason = e.cause?.message ?: e.message ?: "宿主队列接口不可用"
            WorkshopApi.ui.toast("添加到下一首失败 · $reason", WorkshopApi.Ui.ToastType.Error)
        }
    }

    fun queueNextFromQueue(entry: QueueTrackEntry) {
        val bridge = plugin.bridge ?: return
        if (movingQueue || scanningQueue) return
        movingQueue = true
        scope.launch {
            try {
                if (!bridge.moveQueueTrackToNext(entry)) {
                    WorkshopApi.ui.toast("无法调整下一首，请刷新队列后重试", WorkshopApi.Ui.ToastType.Warning)
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                val reason = e.cause?.message ?: e.message ?: "宿主队列接口不可用"
                WorkshopApi.ui.toast("设置下一首失败 · $reason", WorkshopApi.Ui.ToastType.Error)
            } finally {
                movingQueue = false
            }
        }
    }


    fun choosePlaylist(id: String) {
        selectedPlaylistId = id
        cache.selectedPlaylistId = id
        scanNote = ""
        playlistNote = ""
    }

    var libraryRefresh by mutableStateOf(0)
        private set

    fun refreshFromPanel() {
        refreshing = true
        queueNote = ""
        scope.launch {
            refreshLists()
            libraryRefresh++
            metadataRevision++
        }
    }

    @Composable
    fun Observe(host: HostPlayback?, analysisAlgorithm: AnalysisAlgorithm, playlistScroll: LazyListState) {
        var lastAnalysisMode by remember(cache) { mutableStateOf(analysisAlgorithm) }
        LaunchedEffect(analysisAlgorithm) {
            if (analysisAlgorithm != lastAnalysisMode) {
                lastAnalysisMode = analysisAlgorithm
                cache.clearMetadata()
                metadataRevision++
            }
        }
        val activePlaylist = activePlaylist
        LaunchedEffect(plugin, host) { refreshLists(deferCommit = true) }

        LaunchedEffect(host, catalog) {
            val bridge = host ?: return@LaunchedEffect
            val tracks = catalog?.tracks ?: return@LaunchedEffect
            val states = bridge.queueStates()
            states.collect { state ->
                if (state === cache.queueSource && queue === cache.queue) return@collect
                val next = withContext(Dispatchers.Default) { bridge.queueView(state, tracks) }
                awaitMotionSettled()
                // The state can advance while mapping the library or waiting for the page animation.
                if (states.value == state) {
                    queue = next
                    cache.queue = next
                    cache.queueSource = state
                }
            }
        }

        val libraryPaths = catalog?.paths.orEmpty()
        val metadataPathsByKey = remember(panelView, queueEntries, activePlaylist, libraryPaths) {
            when (panelView) {
                "queue" -> queueEntries.associate { playlistRowKey(it.queueId.toString()) to it.item.path }
                "playlists" -> activePlaylist?.tracks.orEmpty().associate { playlistRowKey(it.rowKey) to it.item.path }
                "search", "library", "recommend" -> libraryPaths
                else -> emptyMap()
            }
        }
        val metadataRequest by rememberUpdatedState(Triple(metadataRevision, playlistScroll, metadataPathsByKey))
        val selectedMetadataPaths by rememberUpdatedState(listOfNotNull(displayedPair.outgoing?.path, displayedPair.incoming?.path))
        val revision = cache.analysisRevision
        LaunchedEffect(plugin, revision) {
            snapshotFlow<Pair<Int, Set<String>>?> {
                if (!canCommitState.value) return@snapshotFlow null
                val (revision, scroll, pathsByKey) = metadataRequest
                revision to buildSet<String> {
                    addAll(selectedMetadataPaths)
                    scroll.layoutInfo.visibleItemsInfo.forEach { item ->
                        (item.key as? String)?.let(pathsByKey::get)?.let(::add)
                    }
                }
            }.collect { request ->
                val (_, paths) = request ?: return@collect
                for (batch in paths.chunked(30)) {
                    val before = batch.associateWith { trackMetadata[it] }
                    val cached = try {
                        plugin.worker.cachedTrackMetadata(batch)
                    } catch (failure: CancellationException) {
                        throw failure
                    } catch (_: Exception) {
                        break
                    }
                    awaitMotionSettled()
                    if (cache.analysisRevision != revision) return@collect
                    for (path in batch) {
                        // A pair can finish analysis while the cache lookup is in progress.
                        if (trackMetadata[path] === before[path]) {
                            cache.putTrackMetadata(path, cached[path])
                        }
                    }
                }
            }
        }

    }
}

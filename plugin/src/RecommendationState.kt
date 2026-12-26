@file:OptIn(com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class)
package automix

import androidx.compose.runtime.*
import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint.MediaItem
import kotlinx.coroutines.*

internal class AnalysisBatch(val songs: List<EmbeddingIndex.Song>) {
    val clips = songs.flatMap { listOf(it.head, it.tail) }.filter { it.vector == null }.distinctBy { it.id }
    val audioMs = clips.sumOf { it.endMs - it.startMs }
}

internal class RecommendationState(
    private val editor: EditorLibraryState,
    private val scope: CoroutineScope
) {
    var index by mutableStateOf<EmbeddingIndex?>(null)
        private set
    var matches by mutableStateOf<List<EmbeddingIndex.Match>>(emptyList())
        private set
    var matching by mutableStateOf(false)
        private set
    var message by mutableStateOf("")
        private set
    var pending by mutableStateOf<AnalysisBatch?>(null)
    var running by mutableStateOf<AnalysisBatch?>(null)
        private set
    var completed by mutableStateOf(0)
        private set
    var ready by mutableStateOf(0)
        private set
    var page by mutableStateOf(0)
    private var job by mutableStateOf<Job?>(null)
    private var reload by mutableStateOf(0)

    fun request(limit: Int) {
        val current = index ?: return
        if (running != null || pending != null) return
        val songs = current.songs
        val byId = songs.associateBy { it.item.id }
        val queue = editor.queue
        val ordered = sequence {
            yield(songs.first())
            for (entry in queue.entries) {
                if (entry.displayIndex >= queue.currentIndex) byId[entry.item.id]?.let { yield(it) }
            }
            for (entry in editor.activePlaylist?.tracks.orEmpty()) byId[entry.item.id]?.let { yield(it) }
            for (entry in queue.entries) byId[entry.item.id]?.let { yield(it) }
            yieldAll(songs)
        }.distinctBy { it.item.id }.filterNot { it.ready }.take(limit).toList()
        if (ordered.isNotEmpty()) pending = AnalysisBatch(ordered)
    }

    fun stop() {
        job?.cancel()
    }

    fun confirm(batch: AnalysisBatch, key: String?) {
        val current = index ?: return
        if (pending !== batch || running != null) return
        if (editor.displayedPair.outgoing != null) editor.showPair(editor.displayedPair)
        pending = null
        running = batch
        completed = 0
        message = ""
        job = scope.launch {
            try {
                val failed = editor.plugin.worker.indexClips(current, batch.clips, key) { completed = it }
                if (failed > 0) message = "有 $failed 段音频无法解码，已跳过。"
            } catch (cancelled: CancellationException) {
                message = "已停止，完成的片段已保留。"
                throw cancelled
            } catch (failure: Exception) {
                message = (failure as? GeminiFailure)?.message ?: "分析失败，请稍后重试。"
            } finally {
                running = null
                reload++
            }
        }
    }

    @Composable
    fun Observe(anchor: MediaItem?, library: List<MediaItem>, dimensions: Int) {
        val worker = editor.plugin.worker
        val automatic by worker.automaticIndexRevision.collectAsState()
        LaunchedEffect(automatic, reload, editor.libraryRefresh) {
            if (anchor == null || running != null) return@LaunchedEffect
            pending = null
            try {
                val snapshot = worker.libraryIndex(anchor, library)
                editor.awaitMotionSettled()
                if (index == null) message = ""
                index = snapshot
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                message = (failure as? GeminiFailure)?.message ?: "无法读取曲库，仍可手动选歌。"
            }
        }
        val current = index
        LaunchedEffect(current, completed, dimensions) {
            if (current == null) return@LaunchedEffect
            // Manual indexing publishes each vector before advancing the progress counter.
            ready = withContext(Dispatchers.Default) { current.songs.count { it.ready } }
            if (ready < 2 || !current.songs.first().ready) {
                matching = false
                matches = emptyList()
                return@LaunchedEffect
            }
            matching = true
            try {
                matches = runInterruptible(Dispatchers.Default) {
                    current.rank(all = false, size = dimensions, limit = current.songs.size)
                }
            } finally {
                matching = false
            }
            if (page * RECOMMENDATION_PAGE_SIZE >= matches.size) page = 0
        }
        val batch = pending
        if (batch != null && !LocalAutoMixPageClosing.current) {
            key(batch) {
                ConfirmAnalysis(editor.plugin, batch, { pending = null }) { token -> confirm(batch, token) }
            }
        }
    }
}

internal const val RECOMMENDATION_PAGE_SIZE = 12

@Composable
internal fun rememberRecommendations(editor: EditorLibraryState): RecommendationState {
    val worker = editor.plugin.worker
    val revision by worker.analysisRevision.collectAsState()
    val dimensions by editor.plugin.recommendationDimensions.collectAsState()
    val library = editor.library
    val anchor = editor.displayedPair.outgoing ?: library.firstOrNull()
    // Keep the job alive across B-track previews, search and tab changes. A new source invalidates the batch.
    return key(anchor?.id, anchor?.path, editor.catalog, revision) {
        val scope = rememberCoroutineScope()
        val state = remember { RecommendationState(editor, scope) }
        state.Observe(anchor, library, dimensions)
        state
    }
}

@file:OptIn(com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class)
package automix

import androidx.compose.runtime.*
import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint.MediaItem
import kotlinx.coroutines.*

internal class AnalysisBatch(val songs: List<EmbeddingIndex.Song>, val revision: Int) {
    val clips = songs.flatMap { it.clips }.filter { it.vector == null }.distinctBy { it.id }
    val audioMs = clips.sumOf { it.endMs - it.startMs }
}

internal data class LibraryProgress(val total: Int, val complete: Int, val skipped: Int) {
    val remaining get() = total - complete
}

internal class RecommendationState(
    private val editor: EditorLibraryState,
    val manual: ManualLibraryAnalysis?
) {
    var index by mutableStateOf<EmbeddingIndex?>(null)
        private set
    var matches by mutableStateOf<List<EmbeddingIndex.Match>>(emptyList())
        private set
    var matching by mutableStateOf(false)
        private set
    var message by mutableStateOf("")
        private set
    var pending: AnalysisBatch?
        get() = editor.pendingAnalysis
        set(value) { editor.pendingAnalysis = value }
    val running get() = manual?.status?.batch
    val completed get() = manual?.status?.completed ?: 0
    var ready by mutableStateOf(0)
        private set
    var vectorRevision by mutableStateOf(0)
        private set
    var progress by mutableStateOf<LibraryProgress?>(null)
        private set
    var page by mutableStateOf(0)
    private var mergedClips = 0

    fun batch(limit: Int, edgesMissingOnly: Boolean = false): AnalysisBatch? {
        val current = index ?: return null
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
        }.distinctBy { it.item.id }.filterNot { if (edgesMissingOnly) it.ready else it.complete }
            .take(limit).toList()
        return ordered.takeIf { it.isNotEmpty() }?.let { AnalysisBatch(it, current.revision) }
    }

    fun request(limit: Int, edgesMissingOnly: Boolean = false) {
        if (running == null && pending == null) pending = batch(limit, edgesMissingOnly)
    }

    fun confirm(batch: AnalysisBatch, key: String?) {
        if (pending !== batch || running != null) return
        pending = null
        manual?.start(batch, key)
    }

    @Composable
    fun Observe(anchor: MediaItem?, library: List<MediaItem>) {
        val worker = editor.plugin.worker
        val automatic by worker.automaticSong.collectAsState()
        val batchRunning = running
        LaunchedEffect(manual?.status?.revision, editor.libraryRefresh) {
            if (anchor == null) return@LaunchedEffect
            try {
                val snapshot = worker.libraryIndex(anchor, library)
                editor.awaitMotionSettled()
                message = ""
                mergedClips = 0
                index = snapshot
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                message = (failure as? GeminiFailure)?.message ?: "无法读取曲库，仍可手动选歌。"
            }
        }
        val current = index
        val done = completed
        LaunchedEffect(current, batchRunning, done, automatic) {
            if (current == null) return@LaunchedEffect
            // Merge only matching source IDs without reloading the entire library per song.
            automatic?.let { song ->
                val target = current.byPath[normPathStr(song.item.path)] ?: return@let
                for (clip in target.clips) {
                    if (clip.vector == null) clip.vector = song.clips.firstOrNull { it.id == clip.id }?.vector
                }
            }
            // A reopened editor has a separate index. Copy only newly processed clips.
            if (batchRunning != null && batchRunning.revision == current.revision) {
                for (i in mergedClips until done) {
                    val clip = batchRunning.clips[i]
                    val target = current.byPath[normPathStr(clip.source.path.toString())] ?: continue
                    val vector = clip.vector ?: continue
                    target.clips.firstOrNull { it.id == clip.id }?.vector = vector
                }
                mergedClips = done
            } else {
                mergedClips = 0
            }
            val counts = withContext(Dispatchers.Default) {
                current.songs.count { it.ready } to current.songs.count { it.complete }
            }
            ready = counts.first
            progress = LibraryProgress(current.songs.size, counts.second, current.skipped)
            vectorRevision++
        }
        val mode = editor.recommendationMode
        val showMatches = editor.panelView == "recommend"
        LaunchedEffect(current, vectorRevision, mode, showMatches) {
            if (current == null || !showMatches) return@LaunchedEffect
            if (ready < 2 || current.songs.firstOrNull()?.ready != true) {
                matching = false
                matches = emptyList()
                return@LaunchedEffect
            }
            matching = true
            try {
                matches = runInterruptible(Dispatchers.Default) {
                    current.rank(all = false, limit = current.songs.size, mode = mode)
                }
            } finally {
                matching = false
            }
            if (page * RECOMMENDATION_PAGE_SIZE >= matches.size) page = 0
        }
    }
}

internal const val RECOMMENDATION_PAGE_SIZE = 12

@Composable
internal fun rememberRecommendations(editor: EditorLibraryState): RecommendationState {
    val worker = editor.plugin.worker
    val revision by worker.analysisRevision.collectAsState()
    val library = editor.library
    val anchor = editor.displayedPair.outgoing ?: library.firstOrNull()
    // Only the recommendation view depends on the current source.
    val recommendations = key(anchor?.id, anchor?.path, editor.catalog, revision) {
        val state = remember { RecommendationState(editor, editor.plugin.manualAnalysis) }
        state.Observe(anchor, library)
        state
    }
    val batch = editor.pendingAnalysis
    if (batch != null && !LocalAutoMixPageClosing.current) {
        key(batch) {
            ConfirmAnalysis(editor.plugin, batch, { editor.pendingAnalysis = null }) { token ->
                recommendations.confirm(batch, token)
            }
        }
    }
    return recommendations
}

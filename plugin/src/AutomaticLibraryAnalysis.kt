@file:OptIn(com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class)
package automix

import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint.MediaItem
import com.xuncorp.spw.workshop.api.WorkshopApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull
import java.time.LocalDate
import java.util.concurrent.TimeUnit

internal suspend fun playbackLibrary(): List<MediaItem> = runInterruptible(Dispatchers.IO) {
    WorkshopApi.library.getAllTracks().toCompletableFuture().get(8, TimeUnit.SECONDS)
        .filter { it.id.isNotBlank() && it.path.isNotBlank() }
}

// Use the host's playback order, including shuffled and circular queues. Never
// substitute a title match or expand the window to compensate for missing files.
internal fun analysisWindow(library: List<MediaItem>, tracks: List<PlaybackTrack>): List<MediaItem> {
    val byPath = library.associateBy { normPathStr(it.path) }
    return tracks.distinctBy { normPathStr(it.path) }.mapNotNull { byPath[normPathStr(it.path)] }
}

internal fun analysisDays(intervalMillis: Long): Flow<LocalDate> = flow {
    // emit and delay both honour cancellation. SPW's inlined currentCoroutineContext() throws on entry.
    while (true) {
        emit(LocalDate.now())
        delay(intervalMillis)
    }
}.distinctUntilChanged()

internal class AutomaticLibraryAnalysis(
    private val worker: Worker,
    private val preferences: StateFlow<MatchingPreferences>,
    private val message: MutableStateFlow<String>,
    private val paused: StateFlow<String?>,
    private val pause: (String) -> Unit
) {
    private data class Window(
        val current: PlayingSlot,
        val following: List<PlaybackTrack>,
        val settings: SongSettings,
        val keyVersion: Int,
        val day: LocalDate,
        val revision: Int
    )

    private val finishedCurrent = MutableStateFlow<Pair<PlayingSlot, Int>?>(null)
    val enabled get() = preferences.value.analysis != null && paused.value == null

    // Matching may need the current track but must never wait for the rest of the queue.
    suspend fun awaitCurrent(slot: PlayingSlot) {
        withTimeoutOrNull(30_000L) {
            combine(finishedCurrent, preferences, worker.manualIndexing, paused) { done, options, manual, reason ->
                done == (slot to worker.analysisRevision.value) || options.analysis == null || manual || reason != null
            }.first { it }
        }
    }

    suspend fun follow(host: HostPlayback, playing: StateFlow<Boolean>, keyRevision: StateFlow<Int>) {
        val queue = host.queueStates()
        val days = analysisDays(60_000L)
        val permission = combine(preferences, worker.manualIndexing, paused) { saved, manual, reason ->
            saved.analysis.takeUnless { manual || reason != null }
        }.distinctUntilChanged()
        val cache = combine(days, worker.analysisRevision) { day, revision -> day to revision }
        combine(queue, playing, permission, keyRevision, cache) { snapshot, active, options, version, (day, revision) ->
            if (!active || options == null) return@combine null
            val current = host.playingSlot(snapshot, includeRepeatOne = true) ?: return@combine null
            Window(current, host.followingTracks(snapshot, options.ahead), options, version, day, revision)
        }.distinctUntilChanged().collectLatest { window ->
            finishedCurrent.value = null
            if (window == null) {
                message.value = when {
                    paused.value != null -> "自动分析已暂停，请在向量曲库中继续。"
                    worker.manualIndexing.value -> "手动分析中，后台已暂停"
                    else -> "等待播放"
                }
                return@collectLatest
            }
            val options = window.settings
            val revision = window.revision
            var skipped = 0
            val currentPath = normPathStr(window.current.track.path)
            fun checkCurrent() {
                val snapshot = queue.value
                if (!playing.value || host.automixEnabled() != true || paused.value != null ||
                    preferences.value.analysis != options || worker.manualIndexing.value ||
                    keyRevision.value != window.keyVersion || worker.analysisRevision.value != revision ||
                    host.playingSlot(snapshot, includeRepeatOne = true) != window.current ||
                    host.followingTracks(snapshot, options.ahead) != window.following) {
                    throw CancellationException("自动分析范围已变化")
                }
            }
            suspend fun analyze(index: EmbeddingIndex, song: EmbeddingIndex.Song, group: String) {
                val complete = if (options.includeBody) song.complete else song.ready
                if (complete) return
                checkCurrent()
                message.value = "$group\u2002${song.item.title}"
                if (!worker.completePlayingSong(index, options.uploadLimit, options.includeBody, song, ::checkCurrent)) {
                    skipped++
                }
            }

            try {
                message.value = "正在检查播放队列…"
                delay(2000L)
                checkCurrent()
                val library = playbackLibrary()
                val selected = analysisWindow(library, listOf(window.current.track) + window.following)
                val current = selected.firstOrNull { normPathStr(it.path) == currentPath }
                if (current != null) {
                    val index = worker.libraryIndex(null, listOf(current))
                    skipped += index.skipped
                    index.songs.firstOrNull()?.let { analyze(index, it, "正在分析当前歌曲") }
                }
                finishedCurrent.value = window.current to revision
                val upcoming = selected.filter { normPathStr(it.path) != currentPath }
                for (page in upcoming.chunked(64)) {
                    checkCurrent()
                    val index = worker.libraryIndex(null, page)
                    skipped += index.skipped
                    for (song in index.songs) analyze(index, song, "正在分析待播歌曲")
                }
                if (options.idleLibrary) {
                    val handled = selected.mapTo(mutableSetOf()) { normPathStr(it.path) }
                    val remaining = library.asSequence().filter { normPathStr(it.path) !in handled }
                    for (page in remaining.chunked(64)) {
                        checkCurrent()
                        val index = worker.libraryIndex(null, page)
                        skipped += index.skipped
                        for (song in index.songs) analyze(index, song, "正在补齐曲库")
                    }
                }
                checkCurrent()
                val summary = when {
                    options.idleLibrary -> "已检查全部曲库"
                    current == null -> "当前歌曲不在本地曲库"
                    options.ahead == 0 -> "已检查当前歌曲"
                    else -> "已检查当前歌曲和待播范围"
                }
                message.value = if (skipped == 0) summary else "$summary 已跳过${skipped}首"
            } catch (cancelled: CancellationException) {
                message.value = "已暂停"
                throw cancelled
            } catch (failure: Worker.EmbeddingRequestFailure) {
                pause(failure.message ?: "请求失败，请检查网络和密钥。")
            } catch (failure: GeminiFailure) {
                // Local request limits are checked again on the next date or budget change.
                message.value = failure.message ?: "自动分析失败"
            } catch (failure: Exception) {
                AutoMixLog.failure("后台曲库分析", failure)
                pause("读取曲库失败，请检查曲库后继续。")
            } finally {
                finishedCurrent.value = window.current to revision
            }
        }
    }
}

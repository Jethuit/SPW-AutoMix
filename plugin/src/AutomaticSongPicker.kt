@file:OptIn(com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class)
package automix

import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint.MediaItem
import com.xuncorp.spw.workshop.api.WorkshopApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.runInterruptible
import java.util.Locale
import java.util.concurrent.TimeUnit

internal data class SongSettings(val uploadLimit: Int = 0) {
    init { require(uploadLimit in 0..10000) }
    companion object {
        fun read(value: String) = value.toIntOrNull()?.takeIf { it in 0..10000 }?.let(::SongSettings)
    }
}

internal data class PlayingSlot(val queueId: Int, val track: PlaybackTrack)

internal class SongQueue(private val items: List<PlaybackTrack?>, val current: Int) {
    fun indexOf(song: MediaItem): Int {
        val path = normPathStr(song.path)
        return items.indexOfFirst { it != null && (it.id == song.id || normPathStr(it.path) == path) }
    }

    // Filter before ranking so even a long played prefix cannot hide eligible results.
    fun remaining(library: List<MediaItem>): List<MediaItem> {
        val played = items.take(current + 1).filterNotNull()
        val ids = played.mapTo(HashSet()) { it.id }
        val paths = played.mapTo(HashSet()) { normPathStr(it.path) }
        return library.filter { it.id !in ids && normPathStr(it.path) !in paths }
    }
}

internal class AutomaticSongPicker(
    private val worker: Worker,
    private val settings: StateFlow<SongSettings?>,
    private val message: MutableStateFlow<String>,
    private val settled: MutableStateFlow<PlayingSlot?>
) {
    suspend fun follow(
        host: HostPlayback, playing: StateFlow<Boolean>, keyRevision: StateFlow<Int>,
        position: () -> Pair<String, Long>?, hasSavedTransition: (UpcomingTransition) -> Boolean
    ) {
        val queue = host.queueStates()
        // Ignore the queue update caused by our own move and all later manual edits for this slot.
        combine(queue, playing, settings) { state, active, options ->
            Triple(if (options == null) null else host.playingSlot(state), active, options)
        }.distinctUntilChanged().collectLatest { (slot, active, options) ->
            if (slot != settled.value || options == null) settled.value = null
            if (options == null || slot == null || !active) {
                message.value = if (active && options != null) "单曲循环或没有可用的播放项" else "等待播放"
                return@collectLatest
            }
            if (settled.value == slot) {
                message.value = "本首已处理，保留当前顺序"
                return@collectLatest
            }
            val snapshot = queue.value ?: return@collectLatest
            val revision = worker.analysisRevision.value
            val keyVersion = keyRevision.value
            fun checkPlaying() {
                if (!playing.value || settings.value != options || worker.analysisRevision.value != revision ||
                    keyRevision.value != keyVersion || queue.value !== snapshot || host.playingSlot(snapshot) != slot) {
                    throw GeminiFailure("播放队列或设置已变化")
                }
                if (host.upcomingTransition(snapshot)?.let(hasSavedTransition) == true) throw GeminiFailure("保留已保存的转场")
                if (position()?.first != slot.track.id) throw GeminiFailure("播放歌曲已变化")
            }
            message.value = "正在匹配下一首…"
            try {
                delay(2000)
                checkPlaying()
                val view = host.songQueue(snapshot) ?: return@collectLatest
                val library = runInterruptible(Dispatchers.IO) {
                    WorkshopApi.library.getAllTracks().toCompletableFuture().get(8, TimeUnit.SECONDS)
                        .filter { it.id.isNotBlank() && it.path.isNotBlank() }
                }
                val path = normPathStr(slot.track.path)
                val anchor = library.firstOrNull { it.id == slot.track.id && normPathStr(it.path) == path }
                    ?: library.firstOrNull { normPathStr(it.path) == path }
                    ?: throw GeminiFailure("当前歌曲不在本地曲库")
                fun checkWindow() {
                    checkPlaying()
                    val now = position()?.second ?: throw GeminiFailure("无法确认播放进度")
                    if (now + 10000 >= anchor.duration) throw GeminiFailure("临近切歌")
                }
                checkWindow()
                val index = worker.libraryIndex(anchor, emptyList())
                if (!index.songs.first().ready) {
                    if (options.uploadLimit == 0) throw GeminiFailure("当前歌曲未建库")
                    message.value = "正在补建当前歌曲…"
                    worker.completePlayingSong(index, options.uploadLimit, ::checkWindow)
                }
                val best = worker.nextSong(anchor, view.remaining(library), ::checkWindow)
                    ?: throw GeminiFailure("没有其他已建库的未播歌曲")
                checkWindow()
                val existing = view.indexOf(best.b)
                if (!host.selectNextSong(snapshot, best.b, ::checkWindow)) {
                    throw GeminiFailure("未能确认下一首")
                }
                val action = when (existing) {
                    view.current + 1 -> "保留"
                    -1 -> "插入"
                    else -> "前移"
                }
                val score = String.format(Locale.ROOT, "%.3f", best.similarity)
                message.value = "$action · ${best.b.title} · 相似度 $score"
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                val reason = (failure as? GeminiFailure)?.message ?: "匹配失败"
                message.value = "$reason · 沿用队列"
                if (failure !is GeminiFailure) AutoMixLog.failure("自动选歌", failure)
            } finally {
                if (playing.value && settings.value == options && host.playingSlot(queue.value) == slot) {
                    settled.value = slot
                }
            }
        }
    }
}

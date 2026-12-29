@file:OptIn(com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class)
package automix

import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint.MediaItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.onEach
import java.util.Locale

internal data class SongSettings(
    val uploadLimit: Int = 0,
    val includeBody: Boolean = false,
    val ahead: Int = 0,
    val idleLibrary: Boolean = false
) {
    init {
        require(uploadLimit in 0..10000 && ahead in 0..10000)
    }
    companion object {
        fun read(value: String) = value.toIntOrNull()?.takeIf { it in 0..10000 }?.let(::SongSettings)
    }
}

internal enum class MatchingState { FirstUse, Enabled, Disabled }

internal const val DEFAULT_EMBEDDING_LIMIT = 800

// Save both choices atomically. Only older grants depend on the matching switch.
internal data class MatchingPreferences(
    val state: MatchingState = MatchingState.FirstUse,
    val autoAnalyze: Boolean = false,
    val dailyLimit: Int = DEFAULT_EMBEDDING_LIMIT,
    val includeBody: Boolean = false,
    val ahead: Int = 10,
    val idleLibrary: Boolean = false,
    val legacy: Boolean = false
) {
    init { require(dailyLimit in 1..10000 && ahead in 0..10000) }

    val analysis: SongSettings?
        get() = when {
            !autoAnalyze || state == MatchingState.FirstUse -> null
            legacy && state != MatchingState.Enabled -> null
            legacy -> SongSettings(dailyLimit, includeBody)
            else -> SongSettings(dailyLimit, includeBody, ahead, idleLibrary)
        }

    // Compare the visible controls, ignoring inactive fields and numeric formatting.
    fun analysisChange(auto: Boolean, queue: Boolean, aheadText: String, idle: Boolean): MatchingPreferences? {
        val active = analysis
        val count = when {
            !auto -> ahead
            !queue -> 0
            else -> aheadText.toIntOrNull()?.takeIf { it in 1..10000 } ?: return null
        }
        if (!auto && active == null) return null
        if (auto && active != null && count == active.ahead && idle == active.idleLibrary) return null
        return MatchingPreferences(
            state = if (state == MatchingState.FirstUse) MatchingState.Disabled else state,
            autoAnalyze = auto,
            dailyLimit = dailyLimit,
            includeBody = auto,
            ahead = count,
            idleLibrary = auto && idle
        )
    }

    fun encode(): String {
        val mode = when {
            !autoAnalyze -> "local"
            includeBody -> "auto4"
            else -> "auto"
        }
        val base = "${state.name}:$mode:$dailyLimit"
        return if (legacy) base else "$base:$ahead:$idleLibrary"
    }

    companion object {
        fun read(value: String): MatchingPreferences {
            // Previous versions stored "off", 0 (local only), or the active upload limit.
            val legacy = SongSettings.read(value)
            if (legacy != null) {
                return MatchingPreferences(
                    state = MatchingState.Enabled,
                    autoAnalyze = legacy.uploadLimit > 0,
                    dailyLimit = legacy.uploadLimit.takeIf { it > 0 } ?: DEFAULT_EMBEDDING_LIMIT,
                    legacy = legacy.uploadLimit > 0
                )
            }
            val parts = value.split(':')
            if (parts.size != 3 && parts.size != 5) return MatchingPreferences()
            val state = MatchingState.entries.firstOrNull { it.name == parts[0] } ?: return MatchingPreferences()
            val auto = when (parts[1]) {
                "auto", "auto4" -> true
                "local" -> false
                else -> return MatchingPreferences()
            }
            val limit = parts[2].toIntOrNull()?.takeIf { it in 1..10000 } ?: return MatchingPreferences()
            if (parts.size == 3) {
                return MatchingPreferences(state, auto, limit, includeBody = parts[1] == "auto4", legacy = auto)
            }
            val ahead = parts[3].toIntOrNull()?.takeIf { it in 0..10000 } ?: return MatchingPreferences()
            val idle = parts[4].toBooleanStrictOrNull() ?: return MatchingPreferences()
            if (parts[1] == "auto") return MatchingPreferences()
            return MatchingPreferences(state, auto, limit, includeBody = auto, ahead = ahead, idleLibrary = idle)
        }
    }
}

internal data class PlayingSlot(val queueId: Int, val track: PlaybackTrack)

internal class SongQueue(
    val items: List<PlaybackTrack?>, val current: Int,
    private val reserved: Collection<PlaybackTrack> = emptyList()
) {
    fun indexOf(song: MediaItem): Int {
        val path = normPathStr(song.path)
        return items.indexOfFirst { it != null && normPathStr(it.path) == path }
    }

    // Filter before ranking so even a long played prefix cannot hide eligible results.
    @JvmOverloads fun remaining(
        library: List<MediaItem>, after: Int = current, skipped: Collection<PlaybackTrack> = emptyList()
    ): List<MediaItem> {
        require(after in current..items.lastIndex)
        val excluded = items.take(after + 1).filterNotNull() + reserved + skipped
        val ids = excluded.mapTo(HashSet()) { it.id }
        val paths = excluded.mapTo(HashSet()) { normPathStr(it.path) }
        // A stale queue ID must neither move another file nor insert a duplicate ID.
        val queuedPaths = items.filterNotNull().associate { it.id to normPathStr(it.path) }
        return library.filter { song ->
            val path = normPathStr(song.path)
            val queuedPath = queuedPaths[song.id]
            song.id !in ids && path !in paths && (queuedPath == null || queuedPath == path)
        }
    }

    suspend fun savedNext(
        remaining: List<MediaItem>,
        savedKey: (UpcomingTransition) -> String?,
        rank: suspend (List<MediaItem>) -> MediaItem?
    ): MediaItem? {
        val from = items[current] ?: return null
        // selectNextSong moves the first row with this path. A stale queue ID is
        // safe only when that exact row resolves to the same verified library pair.
        val firstRow = mutableMapOf<String, Int>()
        for (index in current + 1..items.lastIndex) {
            val row = items[index] ?: continue
            firstRow.putIfAbsent(normPathStr(row.path), index)
        }
        val candidates = remaining.filter { song ->
            val key = savedKey(UpcomingTransition(from, PlaybackTrack(song.id, song.path))) ?: return@filter false
            val index = firstRow[normPathStr(song.path)] ?: return@filter true
            val row = items[index] ?: return@filter false
            savedKey(UpcomingTransition(from, row)) == key
        }.sortedBy { firstRow[normPathStr(it.path)] ?: Int.MAX_VALUE }
        if (candidates.size <= 1) return candidates.firstOrNull()
        // Stable queue order breaks ties and works even without a vector library.
        return rank(candidates) ?: candidates.first()
    }
}

internal class AutomaticSongPicker(
    private val worker: Worker,
    private val enabled: StateFlow<Boolean>,
    private val analysis: AutomaticLibraryAnalysis,
    private val message: MutableStateFlow<String>,
    private val settled: MutableStateFlow<PlayingSlot?>
) {
    suspend fun follow(
        host: HostPlayback, playing: StateFlow<Boolean>, keyRevision: StateFlow<Int>,
        position: () -> Pair<String, Long>?, awaitSavedPlans: suspend () -> Unit,
        savedKey: (UpcomingTransition) -> String?
    ) {
        val queue = host.queueStates()
        var previous: PlayingSlot? = null
        val observed = queue.onEach { state ->
            if (queue.value === state) {
                val current = host.playingSlot(state, includeRepeatOne = true)
                host.expireManualChoice(previous, current, state)
                previous = current
            }
        }
        // Ignore the queue update caused by our own move and all later manual edits for this slot.
        data class Selection(val slot: PlayingSlot?, val active: Boolean, val matching: Boolean, val revision: Int)
        combine(observed, playing, enabled, worker.analysisRevision) { state, active, matching, revision ->
            Selection(if (matching) host.playingSlot(state) else null, active, matching, revision)
        }.distinctUntilChanged().collectLatest { (slot, active, matching, revision) ->
            if (slot != settled.value || !matching) settled.value = null
            if (!matching || slot == null || !active) {
                message.value = if (active && matching) "单曲循环或没有可用的播放项" else "等待播放"
                return@collectLatest
            }
            val snapshot = queue.value ?: return@collectLatest
            if (host.playingSlot(snapshot) != slot) return@collectLatest
            if (host.hasManualChoice(snapshot, slot) || settled.value == slot) {
                settled.value = slot
                message.value = "本首已处理，保留当前顺序"
                return@collectLatest
            }
            val keyVersion = keyRevision.value
            fun checkPlaying() {
                if (!playing.value || !enabled.value || worker.analysisRevision.value != revision ||
                    keyRevision.value != keyVersion || queue.value !== snapshot || host.playingSlot(snapshot) != slot) {
                    throw GeminiFailure("播放队列或设置已变化")
                }
                if (host.hasManualChoice(snapshot, slot)) throw GeminiFailure("保留手动指定的下一首")
                if (host.upcomingTransition(snapshot)?.let(savedKey) != null) throw GeminiFailure("保留已保存的过渡")
                if (position()?.first != slot.track.id) throw GeminiFailure("播放歌曲已变化")
            }
            message.value = "正在匹配下一首…"
            try {
                delay(2000)
                awaitSavedPlans()
                checkPlaying()
                val view = host.songQueue(snapshot) ?: return@collectLatest
                val library = playbackLibrary()
                val anchor = QueueTrackIndex(library).resolve(slot.track.id, slot.track.path)
                    ?: throw GeminiFailure("当前歌曲不在本地曲库")
                fun checkWindow() {
                    checkPlaying()
                    val now = position()?.second ?: throw GeminiFailure("无法确认播放进度")
                    if (now + 10000 >= anchor.duration) throw GeminiFailure("临近切歌")
                }
                checkWindow()
                val remaining = view.remaining(library)
                val saved = view.savedNext(remaining, savedKey) { candidates ->
                    worker.nextSong(anchor, candidates, ::checkWindow)?.b
                }
                val next: MediaItem
                val reason: String
                if (saved != null) {
                    next = saved
                    reason = "已保存的过渡"
                } else {
                    var song = worker.libraryIndex(anchor, emptyList()).songs.first()
                    if (!song.complete && analysis.enabled) {
                        message.value = "等待当前歌曲分析完成…"
                        analysis.awaitCurrent(slot)
                        checkWindow()
                        song = worker.libraryIndex(anchor, emptyList()).songs.first()
                    }
                    if (!song.ready) throw GeminiFailure("当前歌曲尚未分析")
                    val best = worker.nextSong(anchor, remaining, ::checkWindow)
                        ?: throw GeminiFailure("没有其他已分析的未播歌曲")
                    next = best.b
                    reason = "首尾相似度" + String.format(Locale.ROOT, "%.3f", best.similarity)
                }
                val existing = view.indexOf(next)
                val savedPair = saved?.let {
                    UpcomingTransition(slot.track, view.items.getOrNull(existing) ?: PlaybackTrack(it.id, it.path))
                }
                fun checkSelection() {
                    checkWindow()
                    if (host.automixEnabled() != true) throw CancellationException("Morvanium 未开启")
                    if (savedPair != null && savedKey(savedPair) == null) {
                        throw GeminiFailure("保存方案已变化")
                    }
                }
                checkSelection()
                if (!host.selectNextSong(snapshot, next, ::checkSelection)) {
                    throw GeminiFailure("未能确认下一首")
                }
                val action = when (existing) {
                    view.current + 1 -> "保留"
                    -1 -> "插入"
                    else -> "前移"
                }
                message.value = "$action\u2002${next.title}\u2002$reason"
                AutoMixLog.info("自动选歌 · $action · $reason")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                val reason = (failure as? GeminiFailure)?.message ?: "匹配失败"
                message.value = "$reason\u2002沿用队列"
                if (failure is GeminiFailure) AutoMixLog.info("自动选歌 · 沿用队列")
                else AutoMixLog.failure("自动选歌", failure)
            } finally {
                if (worker.analysisRevision.value == revision && playing.value && enabled.value &&
                    host.automixEnabled() == true && host.playingSlot(queue.value) == slot) {
                    settled.value = slot
                }
            }
        }
    }
}

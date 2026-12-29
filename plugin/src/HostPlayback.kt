package automix

import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint.MediaItem
import com.xuncorp.spw.workshop.api.hook.MethodHookParam
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import kotlin.math.*

internal data class QueueTrackEntry(
    val item: MediaItem,
    val displayIndex: Int,
    val queueId: Int,
    val sourceId: String?,
    val sourcePath: String?
)

internal data class QueueView(
    val entries: List<QueueTrackEntry> = emptyList(),
    val order: List<Int> = emptyList(),
    val currentIndex: Int = -1,
    val nextPair: Pair<MediaItem, MediaItem>? = null,
    val nextPairNote: String = "当前没有可编辑的下一首",
    val shuffled: Boolean = false,
    val nextPairQueueIds: Pair<Int, Int>? = null
)

internal data class PlaybackTrack(val id: String, val path: String)

internal data class UpcomingTransition(val from: PlaybackTrack, val to: PlaybackTrack) {
    val key = pairKey(from.id, to.id)
}

// Publish the library index, active plans and audio references as one snapshot.
internal class PlaybackPlans(
    val active: Map<String, Plan> = emptyMap(),
    val sources: Map<String, SavedPairTracks> = emptyMap(),
    val paths: QueueTrackIndex = QueueTrackIndex(emptyList())
) {
    fun libraryKey(pair: UpcomingTransition): String? {
        val a = paths.resolve(pair.from.id, pair.from.path) ?: return null
        val b = paths.resolve(pair.to.id, pair.to.path) ?: return null
        return pairKey(a.id, b.id)
    }

    fun savedKey(pair: UpcomingTransition): String? {
        if (active.isEmpty()) return null
        val key = libraryKey(pair) ?: return null
        if (key !in active || sources[key]?.matchesPaths(pair.from.path, pair.to.path) != true) return null
        return key
    }

    fun find(pair: UpcomingTransition): Plan? = savedKey(pair)?.let(active::get)

    fun forPlayback(pair: UpcomingTransition?): Map<String, Plan> {
        if (pair == null) return emptyMap()
        val plan = find(pair) ?: return emptyMap()
        return mapOf(pair.key to plan)
    }
}

internal data class PreparedAutoMix @JvmOverloads constructor(
    val key: String,
    val plan: Plan,
    val algorithm: MixAlgorithm,
    val analysis: AnalysisAlgorithm = AnalysisAlgorithm.Legacy,
    val revision: Int = 0,
    val gemini: Plan? = null
)

internal class HostPlayback(symbols: HostSymbols) {
    private val mix = runCatching { HostMixTargets(symbols) }
    private val queue = runCatching { HostQueueTargets(symbols) }
    private val queueEdits = Mutex()
    private val manualChoices = ConcurrentHashMap<PlayingSlot, PlayingSlot>()
    val replacements = SongReplacementHistory()
    private val trackPlayback = runCatching { HostTrackPlayback(symbols) }
    private val playlist = runCatching { HostPlaylistTargets(symbols) }
    private val playlistReader = runCatching { HostPlaylistReader(symbols) }
    private val reschedule = runCatching { HostRescheduleTargets(symbols, mix.getOrNull()?.schedule) }
    val replayGain = runCatching { HostReplayGain(symbols) }.getOrNull()
    private val volumeReader = runCatching {
        val config = symbols.resolve(symbols.named("com.xuncorp.voxzen.util.AppConfig"))
        val instance = config.getField("INSTANCE")
        val getter = config.getMethod("getVolume")
        val read: () -> Float = { getter.invoke(instance.get(null)) as Float }
        read
    }.getOrNull()

    // AppConfig exposes the same Compose float state used by the slider and volume hotkeys.
    fun masterVolume(): Float? = runCatching { volumeReader?.invoke() }.getOrNull()?.takeIf(Float::isFinite)

    val liveHighPass = MutableStateFlow(false)
    val liveThreeBand = MutableStateFlow(false)
    val liveReverb = MutableStateFlow(false)
    @Volatile var liveFxController: HostLiveFxController? = null
    val planner get() = mix.getOrThrow().planner
    val automixToggle get() = reschedule.getOrThrow().toggleMethod
    val canPlayTracks get() = trackPlayback.isSuccess
    val canQueueNext get() = trackPlayback.getOrNull()?.canQueueNext == true
    val canInsertReplacement get() = canQueueNext && queue.getOrNull()?.canRemoveEntry == true
    val queueNotifications get() = trackPlayback.getOrNull()?.queueNotifications
    val canReorderPlaylists get() = playlist.isSuccess
    val canReorderQueue get() = queue.isSuccess
    val canReorderShuffledQueue get() = queue.getOrNull()?.canMoveShuffled == true
    val warnings = listOf("过渡" to mix, "队列" to queue, "歌单读取" to playlistReader,
        "歌单排序" to playlist, "立即重排过渡" to reschedule)
        .mapNotNull { (role, result) -> result.exceptionOrNull()?.let { "$role\u2002${it.message ?: it.javaClass.simpleName}" } }

    private fun fmtCue(ms: Long): String {
        val sec = max(0L, ms / 1000L)
        return "%d:%02d.%03d".format(java.util.Locale.ROOT, sec / 60L, sec % 60L, max(0L, ms) % 1000L)
    }

    fun queueStates(): StateFlow<*> = queue.getOrNull()?.states() ?: unavailableQueue

    private val unavailableQueue: StateFlow<*> = kotlinx.coroutines.flow.MutableStateFlow<Any?>(null)

    private data class QueueSelection(val items: List<*>, val current: Int, val next: Int, val mode: String)

    private fun HostQueueTargets.selection(state: Any, normal: List<*>): QueueSelection {
        val mode = (queueMode.get(state) as Enum<*>).name
        val random = mode == "Random"
        val items = if (random) randomQueue.get(state) as List<*> else normal
        val current = if (random) randomIndex.getInt(state) else normalIndex.getInt(state)
        val next = when {
            current !in items.indices || mode == "RepeatOne" -> -1
            current + 1 < items.size -> current + 1
            mode == "Circle" && items.size > 1 -> 0
            else -> -1
        }
        return QueueSelection(items, current, next, mode)
    }

    fun currentTransition(): UpcomingTransition? =
        runCatching { upcomingTransition(queueStates().value) }.getOrNull()

    fun upcomingTransition(state: Any?): UpcomingTransition? {
        val targets = queue.getOrNull() ?: return null
        if (state == null) return null
        return runCatching { with(targets) {
            val selection = selection(state, normalQueue.get(state) as List<*>)
            val a = playbackTrack(selection.items.getOrNull(selection.current)) ?: return@runCatching null
            val b = playbackTrack(selection.items.getOrNull(selection.next)) ?: return@runCatching null
            UpcomingTransition(a, b).takeIf { a.id != b.id }
        } }.getOrNull()
    }

    private fun HostQueueTargets.playbackTrack(item: Any?): PlaybackTrack? {
        val media = item?.let(queueMedia::get) ?: return null
        val id = mediaId.get(media) as? String ?: return null
        val path = mediaPath.get(media) as? String ?: return null
        return PlaybackTrack(id, path).takeIf { id.isNotBlank() && path.isNotBlank() }
    }

    private fun HostQueueTargets.slot(row: Any?): PlayingSlot? {
        val track = playbackTrack(row) ?: return null
        return PlayingSlot(queueItemId.getInt(row), track)
    }

    private fun HostQueueTargets.nextSlot(state: Any): PlayingSlot? {
        val view = selection(state, normalQueue.get(state) as List<*>)
        // Repeat-one disables matching but an explicit edit still applies when it is turned off.
        val next = if (view.mode == "RepeatOne") view.current + 1 else view.next
        return slot(view.items.getOrNull(next))
    }

    // A queue row identifies the requested occurrence even when a song appears twice.
    fun rememberManualNext(state: Any, playing: PlayingSlot, track: PlaybackTrack, rowId: Int?): Boolean {
        if (playingSlot(state, includeRepeatOne = true) != playing) return false
        val next = queue.getOrNull()?.nextSlot(state) ?: return false
        if (rowId != null && next.queueId != rowId) return false
        if (next.track.id != track.id || normPathStr(next.track.path) != normPathStr(track.path)) return false
        manualChoices[playing] = next
        return true
    }

    fun hasManualChoice(state: Any, playing: PlayingSlot): Boolean {
        val chosen = manualChoices[playing] ?: return false
        return playingSlot(state, includeRepeatOne = true) == playing && queue.getOrNull()?.nextSlot(state) == chosen
    }

    // Only the picker observes playback advancement, including while matching is disabled.
    fun expireManualChoice(previous: PlayingSlot?, current: PlayingSlot?, state: Any?) {
        if (previous != null && previous != current) manualChoices.remove(previous)
        if (current != null && state != null) {
            val chosen = manualChoices[current] ?: return
            if (queue.getOrNull()?.nextSlot(state) != chosen) manualChoices.remove(current, chosen)
        }
    }

    fun playingSlot(state: Any?, includeRepeatOne: Boolean = false): PlayingSlot? {
        val targets = queue.getOrNull() ?: return null
        if (state == null) return null
        return with(targets) {
            val view = selection(state, normalQueue.get(state) as List<*>)
            if (!includeRepeatOne && view.mode == "RepeatOne") return null
            slot(view.items.getOrNull(view.current))
        }
    }

    fun songQueue(state: Any): SongQueue? {
        val targets = queue.getOrNull() ?: return null
        return with(targets) {
            val view = selection(state, normalQueue.get(state) as List<*>)
            if (view.current !in view.items.indices || view.mode == "RepeatOne") return null
            val items = view.items.map { playbackTrack(it) }
            // An earlier automatic pick must not pull either half of a chosen future pair forward.
            if (manualChoices.isEmpty()) return SongQueue(items, view.current)
            val reserved = mutableSetOf<PlaybackTrack>()
            for (index in view.current + 1 until view.items.lastIndex) {
                val anchor = slot(view.items[index]) ?: continue
                val chosen = manualChoices[anchor] ?: continue
                if (slot(view.items[index + 1]) == chosen) {
                    reserved.add(anchor.track)
                    reserved.add(chosen.track)
                }
            }
            SongQueue(items, view.current, reserved)
        }
    }

    fun followingTracks(state: Any?, count: Int): List<PlaybackTrack> {
        val targets = queue.getOrNull() ?: return emptyList()
        if (state == null) return emptyList()
        return runCatching { with(targets) {
            val selection = selection(state, normalQueue.get(state) as List<*>)
            if (selection.next < 0) return@runCatching emptyList()
            val result = ArrayList<PlaybackTrack>(count)
            for (offset in 0 until minOf(count, selection.items.size - 1)) {
                val index = selection.next + offset
                val slot = if (selection.mode == "Circle") index % selection.items.size else index
                selection.items.getOrNull(slot)?.let { playbackTrack(it) }?.let(result::add)
            }
            result.distinctBy(PlaybackTrack::path)
        } }.getOrDefault(emptyList())
    }

    fun queueView(state: Any?, library: List<MediaItem>): QueueView {
        val targets = queue.getOrNull() ?: return QueueView(nextPairNote = "当前宿主的播放队列不可用")
        if (state == null) return QueueView(nextPairNote = "播放队列为空")
        return runCatching { with(targets) {
            val raw = normalQueue.get(state) as List<*>
            val selection = selection(state, raw)
            val order = selection.items.map { queueItemId.getInt(it) }

            // A resolved row can trigger an automatic audio upload. IDs can change on a
            // library rescan, so only use them to disambiguate entries for the same file.
            val paths = QueueTrackIndex(library)
            val entries = selection.items.mapIndexedNotNull { idx, qItem ->
                val media = qItem?.let(queueMedia::get) ?: return@mapIndexedNotNull null
                val id = mediaId.get(media) as? String
                val path = (mediaPath.get(media) as? String)?.takeIf { it.isNotBlank() }
                    ?: return@mapIndexedNotNull null
                val item = paths.resolve(id, path) ?: return@mapIndexedNotNull null
                QueueTrackEntry(item, idx, order[idx], id, path)
            }
            val isRandom = selection.mode == "Random"
            val currentIndex = selection.current
            val byQueueId = entries.associateBy { it.queueId }
            fun itemAt(index: Int) = selection.items.getOrNull(index)
                ?.let { byQueueId[queueItemId.getInt(it)]?.item }
            val a = itemAt(selection.current)
            val b = itemAt(selection.next)
            val pair = if (a != null && b != null && a.id != b.id) a to b else null
            val note = when {
                raw.isEmpty() -> "播放队列为空"
                selection.mode == "RepeatOne" -> "正在单曲循环"
                selection.next < 0 -> if (isRandom) "随机队列暂无可确定的下一首" else "当前没有下一首"
                a == null || b == null -> "当前歌曲或下一首未匹配到本地文件"
                pair == null -> "当前歌曲和下一首是同一首"
                else -> "当前过渡\u2002${a.title} → ${b.title}"
            }
            val pairQueueIds = pair?.let { order[selection.current] to order[selection.next] }
            QueueView(entries, order, currentIndex, pair, note, shuffled = isRandom, nextPairQueueIds = pairQueueIds)
        } }.getOrElse { e ->
            QueueView(nextPairNote = "队列读取失败\u2002${e.cause?.javaClass?.simpleName ?: e.javaClass.simpleName}")
        }
    }

    fun playQueueTrack(entry: QueueTrackEntry) {
        val targets = queue.getOrThrow()
        val (index, shuffled) = targets.states().value?.let { targets.playbackIndex(it, entry) }
            ?: error("该歌曲已不在当前队列，请刷新后重试")
        trackPlayback.getOrThrow().playQueueIndex(index, shuffled)
    }

    fun playPlaylistTrack(tracks: List<MediaItem>, index: Int) =
        trackPlayback.getOrThrow().playPlaylist(tracks, index)

    suspend fun addTracksToPlayNext(tracks: List<MediaItem>) {
        if (tracks.isEmpty()) return
        withQueueEdit { insertManualNext(tracks) }
    }

    private suspend fun insertManualNext(tracks: List<MediaItem>) {
        val states = queueStates()
        val before = states.value
        val playing = playingSlot(before, includeRepeatOne = true)
        trackPlayback.getOrThrow().addNext(tracks)
        rescheduleAutomix()
        if (playing == null) return
        val first = tracks.first()
        val expected = PlaybackTrack(first.id, first.path)
        // The host assigns fresh row IDs asynchronously. Finish acknowledging an already
        // submitted command even if the editor closes, before releasing the queue lock.
        withContext(NonCancellable) {
            val confirmed = withTimeoutOrNull(2000L) {
                states.first { updated ->
                    if (playingSlot(updated, includeRepeatOne = true) != playing) return@first true
                    updated != null && updated !== before && rememberManualNext(updated, playing, expected, null)
                }
            }
            // No update is required if the host already had this song in the next slot.
            if (confirmed == null) states.value?.let { rememberManualNext(it, playing, expected, null) }
        }
    }

    /** Moves an existing queue item directly after the current track when ordered, or queues next in shuffle mode. */
    suspend fun moveQueueTrackToNext(entry: QueueTrackEntry): Boolean = withQueueEdit {
        val targets = queue.getOrNull() ?: return@withQueueEdit false
        val states = targets.states()
        val current = states.value ?: return@withQueueEdit false
        val (from, shuffled) = targets.playbackIndex(current, entry) ?: return@withQueueEdit false
        if (shuffled) {
            if (!canQueueNext) return@withQueueEdit false
            insertManualNext(listOf(entry.item))
            return@withQueueEdit true
        }
        val order = targets.order(current)
        val cur = targets.normalIndex.getInt(current)
        if (from !in order.indices || cur !in order.indices || from == cur) return@withQueueEdit false
        val playing = playingSlot(current, includeRepeatOne = true)
        val chosen = with(targets) { playbackTrack((normalQueue.get(current) as List<*>)[from]) }
        if (from == cur + 1) {
            if (playing != null && chosen != null) rememberManualNext(current, playing, chosen, entry.queueId)
            return@withQueueEdit true
        }
        val to = if (from > cur) cur + 1 else cur
        val expected = order.toMutableList().apply { add(to, removeAt(from)) }
        targets.move(from, to)
        val updated = withContext(NonCancellable) {
            withTimeoutOrNull(2000L) { states.first { it != null && targets.order(it) != order } }
        }
        if (updated == null || targets.order(updated) != expected) return@withQueueEdit false
        if (playing != null && chosen != null) rememberManualNext(updated, playing, chosen, entry.queueId)
        rescheduleAutomix()
        true
    }

    private suspend fun <T> withQueueEdit(edit: suspend () -> T): T {
        queueEdits.lock()
        try {
            return edit()
        } finally {
            queueEdits.unlock()
        }
    }

    /** Never put a second copy of a queued track into the random or normal order. */
    suspend fun selectNextSong(
        snapshot: Any, song: MediaItem, checkPlaying: () -> Unit, manualAfter: Int? = null
    ): Boolean = withQueueEdit {
        val targets = queue.getOrNull() ?: return@withQueueEdit false
        val states = targets.states()
        if (states.value !== snapshot) return@withQueueEdit false
        val view = songQueue(snapshot) ?: return@withQueueEdit false
        val from = view.indexOf(song)
        val after = manualAfter ?: view.current
        val shuffled = targets.isShuffled(snapshot)
        val order = targets.order(snapshot, shuffled)
        if (after !in view.current..order.lastIndex || from in 0..after) return@withQueueEdit false
        // SPW can only insert a new item after the playing row. Future edits only move later rows.
        if (after != view.current && from < 0) return@withQueueEdit false
        val to = after + 1
        if (from == to) return@withQueueEdit manualAfter == null
        val previous = if (manualAfter != null) with(targets) {
            if (from < 0 && !canInsertReplacement) return@withQueueEdit false
            val original = selection(snapshot, normalQueue.get(snapshot) as List<*>)
            val index = if (after == view.current) original.next else to
            slot(original.items.getOrNull(index)) ?: return@withQueueEdit false
        } else null
        val playing = playingSlot(snapshot) ?: return@withQueueEdit false
        val anchorTrack = view.items.getOrNull(after) ?: return@withQueueEdit false
        val chosenTrack = view.items.getOrNull(from) ?: PlaybackTrack(song.id, song.path)
        val movedOrder = if (from < 0) null else order.toMutableList().apply { add(to, removeAt(from)) }
        fun confirmed(state: Any): Boolean {
            if (targets.isShuffled(state) != shuffled || playingSlot(state) != playing) return false
            val actual = targets.order(state, shuffled)
            if (movedOrder != null) {
                if (actual != movedOrder) return false
            } else if (actual.size != order.size + 1 || actual[to] in order ||
                actual.toMutableList().apply { removeAt(to) } != order) return false
            val result = songQueue(state) ?: return false
            val row = result.items.getOrNull(to) ?: return false
            return result.items.getOrNull(after) == anchorTrack && row.id == chosenTrack.id &&
                normPathStr(row.path) == normPathStr(chosenTrack.path) && result.indexOf(song) == to
        }
        checkPlaying()
        if (states.value !== snapshot) return@withQueueEdit false
        // The host cannot retract a submitted command when the editor closes. Keep the
        // queue lock through acknowledgement and the synchronous history update below.
        val updated = withContext(NonCancellable) {
            withTimeoutOrNull(2000L) {
                if (from < 0) {
                    if (!canQueueNext) return@withTimeoutOrNull null
                    trackPlayback.getOrThrow().addNext(listOf(song))
                } else if (shuffled) {
                    if (!targets.moveShuffled(snapshot, order[from], order[to])) return@withTimeoutOrNull null
                } else {
                    targets.move(from, to)
                }
                states.first { it != null && it !== snapshot && confirmed(it) }
            }
        } ?: return@withQueueEdit false
        val newOrder = targets.order(updated, shuffled)
        if (previous != null) {
            with(targets) {
                val items = selection(updated, normalQueue.get(updated) as List<*>).items
                val anchor = slot(items[after]) ?: return@withQueueEdit false
                val chosen = slot(items[to]) ?: return@withQueueEdit false
                val activeIds = newOrder.drop(view.current).toHashSet()
                manualChoices.keys.removeIf { it.queueId !in activeIds }
                manualChoices[anchor] = chosen
                replacements.record(order, newOrder, shuffled, SongReplacement(after, from, anchor, previous, chosen))
            }
        }
        if (after == view.current) rescheduleAutomix()
        true
    }

    suspend fun undoReplacement(
        snapshot: Any, step: SongReplacement, checkSelection: () -> Unit
    ): Boolean = withQueueEdit {
        val targets = queue.getOrNull() ?: return@withQueueEdit false
        val states = targets.states()
        val playing = playingSlot(snapshot) ?: return@withQueueEdit false
        val shuffled = targets.isShuffled(snapshot)
        val order = targets.order(snapshot, shuffled)
        val after = step.after
        if (states.value !== snapshot || replacements.latest(order, shuffled, after) !== step ||
            targets.index(snapshot, shuffled) > after) return@withQueueEdit false

        val restored = step.restoreOrder(order)
        val previousIndex = if (after == restored.lastIndex) 0 else after + 1
        with(targets) {
            val view = selection(snapshot, normalQueue.get(snapshot) as List<*>)
            val previousRow = order.indexOf(step.previous.queueId)
            if (slot(view.items.getOrNull(after)) != step.anchor ||
                slot(view.items.getOrNull(after + 1)) != step.chosen ||
                slot(view.items.getOrNull(previousRow)) != step.previous ||
                restored[previousIndex] != step.previous.queueId) return@withQueueEdit false
        }
        checkSelection()
        if (states.value !== snapshot) return@withQueueEdit false
        withContext(NonCancellable) {
            withTimeoutOrNull(2000L) {
                when {
                    step.inserted -> {
                        if (!targets.removeEntry(snapshot, step.chosen)) return@withTimeoutOrNull null
                    }
                    shuffled -> {
                        val before = restored.getOrNull(step.from + 1)
                        if (!targets.moveShuffled(snapshot, step.chosen.queueId, before)) return@withTimeoutOrNull null
                    }
                    else -> targets.move(after + 1, step.from)
                }
                states.first { state ->
                    if (state == null || state === snapshot || targets.isShuffled(state) != shuffled ||
                        targets.order(state, shuffled) != restored || playingSlot(state) != playing) return@first false
                    with(targets) {
                        val view = selection(state, normalQueue.get(state) as List<*>)
                        slot(view.items.getOrNull(after)) == step.anchor &&
                            slot(view.items.getOrNull(previousIndex)) == step.previous
                    }
                }
            }
        } ?: return@withQueueEdit false
        replacements.restored(step, restored)
        manualChoices[step.anchor] = step.previous
        if (step.anchor == playing) rescheduleAutomix()
        true
    }

    suspend fun moveQueueItem(snapshot: QueueView, from: QueueTrackEntry, to: QueueTrackEntry): Boolean = withQueueEdit {
        val targets = queue.getOrNull() ?: return@withQueueEdit false
        val states = targets.states()
        val current = states.value ?: return@withQueueEdit false
        val order = snapshot.order
        val shuffled = snapshot.shuffled
        if (targets.isShuffled(current) != shuffled || targets.order(current, shuffled) != order ||
            targets.index(current, shuffled) != snapshot.currentIndex ||
            order.getOrNull(from.displayIndex) != from.queueId || order.getOrNull(to.displayIndex) != to.queueId) return@withQueueEdit false
        val expected = order.toMutableList().apply { add(to.displayIndex, removeAt(from.displayIndex)) }
        val playing = playingSlot(current, includeRepeatOne = true)
        val updated = withContext(NonCancellable) {
            withTimeoutOrNull(2000L) {
                if (shuffled) {
                    val before = expected.getOrNull(to.displayIndex + 1)
                    if (!targets.moveShuffled(current, from.queueId, before)) return@withTimeoutOrNull null
                } else {
                    targets.move(from.displayIndex, to.displayIndex)
                }
                states.first { it == null || targets.isShuffled(it) != shuffled || targets.order(it, shuffled) != order }
            }
        } ?: return@withQueueEdit false
        if (targets.isShuffled(updated) != shuffled || targets.order(updated, shuffled) != expected) return@withQueueEdit false
        if (playing != null && from.sourceId != null && from.sourcePath != null) {
            val moved = PlaybackTrack(from.sourceId, from.sourcePath)
            rememberManualNext(updated, playing, moved, from.queueId)
        }
        true
    }

    /** Persist custom playlist track order back to SPW's native PlaylistRepository and switch sort to Custom ascending. */
    suspend fun reorderPlaylist(playlistId: String, orderedSyncTrackIds: List<String>): Result<Unit> {
        return try {
            val targets = playlist.getOrThrow()
            val repo = targets.repository()
            val updates = orderedSyncTrackIds.mapIndexed { idx, syncId ->
                targets.orderUpdate.newInstance(playlistId, syncId, idx)
            }
            suspendCoroutineUninterceptedOrReturn<Any?> { cont ->
                targets.saveOrders.invoke(repo, updates, cont)
            }
            suspendCoroutineUninterceptedOrReturn<Any?> { cont ->
                targets.setSort.invoke(repo, playlistId, targets.customSort, cont)
            }
            suspendCoroutineUninterceptedOrReturn<Any?> { cont ->
                targets.setDescending.invoke(repo, playlistId, false, cont)
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Result.failure(e.cause ?: e)
        }
    }

    suspend fun loadPlaylists(): List<HostPlaylist> = playlistReader.getOrThrow().read()

    /** Force SPW's Pisces engine to clear its cached preparedAutomix and re-plan if AutoMix is enabled. */
    @JvmOverloads
    fun rescheduleAutomix(affectedKey: String? = null, expectedSession: Any? = null): Boolean =
        runCatching { reschedule.getOrNull()?.refresh(affectedKey, expectedSession) == true }.getOrDefault(false)

    fun automixEnabled(): Boolean? = runCatching { reschedule.getOrNull()?.automixEnabled() }.getOrNull()

    fun currentPositionMs(): Pair<String, Long>? =
        runCatching { reschedule.getOrNull()?.currentPositionMs() }.getOrNull()

    companion object {
        // Leave enough margin for Pisces to decode and attach the incoming FileTempoStream before cueA.
        const val MIN_LEAD_MS = 650L
    }

    @JvmOverloads
    fun apply(call: MethodHookParam, saved: Map<String, Plan>, automatic: PreparedAutoMix? = null): String? =
        mix.getOrThrow().applyPlan(call, saved, automatic)

    private fun HostMixTargets.applyPlan(call: MethodHookParam, saved: Map<String, Plan>, automatic: PreparedAutoMix?): String? {
        val resultObj = call.result ?: return null
        val base = arrangedPlanField.get(resultObj)
        val a = profile.get(call.args[0])
        val b = profile.get(call.args[1])
        val idA = trackId.get(a) as String
        val idB = trackId.get(b) as String
        val key = pairKey(idA, idB)
        val liveFx = liveFxController
        val tempoAvailable = liveFx?.permitsTempo(key) == true
        val savedPlan = saved[key]
        if (savedPlan?.useHost == true) return "沿用 SPW\u2002当前曲对"
        val modeName = (mode.get(base) as Enum<*>).name
        val nativeActive = active.invoke(base) == true
        val nativeChangesSpeed = nativeActive &&
            (modeName == "BEAT_MATCHED" || speedA.getDouble(base) != 1.0 || speedB.getDouble(base) != 1.0)
        val nativeStart = cueA.getLong(base)
        val nativeEntry = cueB.getLong(base)
        val nativeLength = duration.getLong(base)
        val lenA = length.getLong(a)
        val lenB = length.getLong(b)
        val livePos = currentPositionMs()?.takeIf { it.first == idA }?.second
        val posA = max(call.args[3] as Long, livePos ?: 0L)
        val leadMargin = if (savedPlan != null) 450L else MIN_LEAD_MS
        val cloud = automatic?.gemini?.takeIf {
            savedPlan == null && automatic.key == key &&
                it.fits(lenA, lenB) && it.cueA * 1000 > posA + leadMargin
        }
        val recommended = cloud ?: automatic?.plan?.takeIf {
            savedPlan == null && automatic.key == key &&
                it.window(lenA, lenB)?.let { window -> window.startMs > posA + leadMargin } == true
        }
        val timingA = tempo.get(a)
        val timingB = tempo.get(b)
        val bpmA = timingA?.let { bpm.getDouble(it) }?.takeIf { it in 30.0..300.0 }
        val bpmB = timingB?.let { bpm.getDouble(it) }?.takeIf { it in 30.0..300.0 }
        val shortLimit = bpmA?.let { (480000.0 / it).roundToLong() } ?: 3000L
        val spectralOK = spectral.invoke(call.args[4], "spectral_automation") == true
        val keepGapless = preservesGapless(call.args.getOrNull(5))
        if (savedPlan == null && automatic != null && automatic.algorithm != MixAlgorithm.Original &&
            !nativeActive && keepGapless) return null

        fun install(
            transitionMode: String, start: Long, entry: Long, lengthMs: Long, gains: List<Any>,
            curves: List<Any> = emptyList(), scene: String = "TRANSPARENT_BLEND",
            strategy: String = "transparent_blend"
        ): Any {
            val plan = transition.newInstance(
                modes.getValue(transitionMode), confidence.get(base), start, entry,
                lengthMs, 1.0, 1.0, gainCurve.newInstance(gains), emptyList<Any>()
            )
            // Workshop advice leaves the returned object in place, so update its fields.
            arrangedPlanField.set(resultObj, plan)
            arrangedSceneField.set(resultObj, scenes.getValue(scene))
            arrangedCurvesField.set(resultObj, curves)
            arrangedEventsField.set(resultObj, emptyList<Any>())
            arrangedStrategyField.set(resultObj, strategy)
            call.setResult(resultObj)
            return plan
        }

        fun installGapless() = install("GAPLESS", lenA, 0L, 0L, listOf(
            gainPoint.newInstance(0.0, 1.0, 0.0), gainPoint.newInstance(1.0, 0.0, 1.0)
        ))

        val fallbackEndA = if (nativeActive) minOf(lenA, nativeStart + nativeLength) else lenA
        val shortStart = maxOf(0L, fallbackEndA - if (nativeActive) min(nativeLength, shortLimit) else shortLimit)
        fun fallback(message: String? = null): String? {
            if (!nativeChangesSpeed) return message
            val start = max(shortStart, posA + 450L)
            val entry = max(0L, nativeEntry)
            val lengthMs = minOf(shortLimit, nativeLength, lenA - start, lenB - entry)
            if (lengthMs < 200L) {
                installGapless()
            } else {
                val points = (0..48).map {
                    val t = it / 48.0
                    gainPoint.newInstance(t, cos(t * PI / 2.0), sin(t * PI / 2.0))
                }
                install("ENERGY_CROSSFADE", start, entry, lengthMs, points)
            }
            return message ?: "已替换过渡计划\u2002原速交接"
        }

        val selected = savedPlan ?: recommended ?: run {
            if (!nativeActive && keepGapless) return null
            val ba = bpmA ?: return fallback()
            val bb = bpmB ?: return fallback()
            val canAlignShortMix = Plan.canAlign(ba, bb, 2)

            fun alignedPlan(targetA: Long, targetB: Long, lengths: List<Int>, endAtTrackEnd: Boolean = false): Plan? {
                if (!canAlignShortMix) return null
                for (strong in listOf(true, false)) {
                    val beatsA = (if (strong) downbeats.invoke(timingA) else beatTimes.get(timingA)) as List<*>
                    val beatsB = (if (strong) downbeats.invoke(timingB) else beatTimes.get(timingB)) as List<*>
                    for (bars in lengths) {
                        if (!Plan.canAlign(ba, bb, bars)) continue
                        val overlap = (bars * 240000.0 / ba).roundToLong()
                        val startA = if (endAtTrackEnd) lenA - overlap else targetA
                        val earliestA = max(posA + leadMargin + 1L, if (endAtTrackEnd) startA else 0L)
                        val cues = alignedCues(beatsA, beatsB, startA, targetB, earliestA,
                            lenA, lenB, overlap, ba, bb) ?: continue
                        return Plan(cues.first / 1000.0, cues.second / 1000.0,
                            ba, bb, bars, "smooth", spectralOK, .5, snap = true)
                    }
                }
                return null
            }

            if (!nativeActive) {
                // Host returned GAPLESS on an ordinary pair before background analysis finished: build a safe original-speed transition.
                val anchorEntryB = entranceStartMs(b)?.takeIf { it in 0 until lenB } ?: 0L
                alignedPlan(shortStart, anchorEntryB, listOf(4, 2), endAtTrackEnd = true)?.let { return@run it }
                val available = minOf(shortLimit, lenB - anchorEntryB)
                val endFadeStart = lenA - available
                if (available >= Plan.MIN_OVERLAP_MS && endFadeStart > posA + leadMargin) {
                    return@run Plan(endFadeStart / 1000.0, anchorEntryB / 1000.0, ba, bb, 2, "smooth", false, .5)
                }
                return null
            }
            val beatTransition = modeName == "BEAT_MATCHED" || modeName == "BEAT_ALIGNED"
            val longEnergyFade = modeName == "ENERGY_CROSSFADE" && !Plan.canAlign(ba, bb, 4) && nativeLength > shortLimit
            if (!beatTransition && !longEnergyFade) return fallback()

            if (beatTransition) {
                alignedPlan(nativeStart, nativeEntry, listOf(8, 4, 2))?.let { return@run it }
            }
            // Keep an existing short host fade when both tracks are already at original speed.
            if (nativeLength <= shortLimit) return fallback()
            Plan(shortStart / 1000.0, max(0L, nativeEntry) / 1000.0, ba, bb, 2, "smooth", false, .5)
        }
        if (!selected.valid()) {
            return fallback("曲对参数无效，使用原速回退")
        }
        val p = if (selected.beatTempo != null && !selected.noMix) {
            val dry = selected.originalSpeed()
            // Leave time to invalidate the prepared session and seek both
            // source cues again if the real channels reject tempo control.
            val earliest = minOf(selected.window(lenA, lenB)?.startMs ?: 0L, dry.window(lenA, lenB)?.startMs ?: 0L)
            if (spectralOK && tempoAvailable && supportsTempo(call.args[2]) &&
                reschedule.getOrNull()?.canRefresh() == true && earliest > posA + 2 * MIN_LEAD_MS) selected else dry
        } else selected
        if (p.noMix) {
            if (lenA <= 0L || lenB <= 0L) return "曲目时长不可用，沿用 SPW"
            installGapless()
            return "已替换过渡计划\u2002无过渡效果"
        }
        fun supports(code: String) = spectral.invoke(call.args[4], code) == true
        val applyLiveThreeBand = p.previewOnlyEq && liveThreeBand.value && liveFx != null && spectralOK
        val applyLiveReverb = p.effect.reverb && liveReverb.value && liveFx != null && spectralOK
        val supportsEq = p.eq != "none" && (!p.previewOnlyEq || applyLiveThreeBand) && spectralOK
        val applyFilter = p.filter != "none" && supports("filter_automation")
        val applyEcho = p.echo && supports("beat_synchronized_delay")
        val window = p.window(lenA, lenB)
            ?: return fallback(if (savedPlan != null) "过渡时长超出曲尾，使用原速回退" else null)
        val effStart = window.startMs
        val effEntry = window.entryMs
        val effDur = window.durationMs
        if (effStart <= posA + leadMargin) {
            return fallback(if (savedPlan != null) "已过切点 (${fmtCue(effStart)})，回拖进度条即可生效" else null)
        }
        val curveSamples = window.gains(p)
        val points = curveSamples.map { (u, ga, gb) ->
            gainPoint.newInstance(u, ga, gb)
        }

        val curves = mutableListOf<Any>()
        fun add(i: Int, code: String, knots: List<Pair<Double, Double>>) {
            curves += envelope.newInstance(targets[i], code, knots.map { paramPoint.newInstance(it.first, it.second) })
        }
        var applyEq = false
        if (supportsEq) {
            for (i in targets.indices) {
                val knots = window.eqKnots(p, i)
                if (knots.isEmpty()) continue
                add(i, "low_shelf_gain_db", knots)
                applyEq = true
            }
        }
        if (applyFilter) {
            val allowHighPass = liveHighPass.value
            for (i in targets.indices) {
                val sweep = p.filterSweep(i) ?: continue
                if (!sweep.lowPass && !allowHighPass) continue
                val knots = window.filterKnots(p, i)
                if (knots.isEmpty()) continue
                // Unrecognized hosts clamp high values to the nearly open low-pass setting.
                val nativeKnots = if (sweep.lowPass) knots else knots.map { (phase, cutoff) -> phase to HostHighPass.encode(cutoff) }
                add(i, "low_pass_cutoff_hz", nativeKnots)
            }
        }
        if (applyEcho) {
            val delay = p.effect.echoDelayMs(p.bpmA)
            val feedback = p.effect.echoFeedback
            add(0, "echo_delay_ms", listOf(0.0 to delay, 1.0 to delay))
            add(0, "echo_feedback", listOf(0.0 to feedback, 1.0 to feedback))
            add(0, "echo_wet", window.echoWetKnots())
        }
        val tempo = p.tempoFor(window)
        if ((applyLiveReverb || tempo != null) && curves.isEmpty()) {
            // A neutral carrier enables the mixer clock even without an audible effect.
            val carrierKnots = window.effectKnots(p.effect).map { (u, _) -> u to 0.0 }
            add(0, "low_shelf_gain_db", carrierKnots)
        }
        val name = if (tempo != null || p.snap && Plan.canAlignBeatMatch(p.bpmA, p.bpmB, p.bars))
            "BEAT_ALIGNED" else "ENERGY_CROSSFADE"
        val scene = when {
            (applyEcho || applyLiveReverb) && !applyEq -> "ECHO_RELEASE"
            applyEq -> "SPECTRAL_HANDOFF"
            else -> "TRANSPARENT_BLEND"
        }
        val strategyName = when {
            applyEq -> "spectral_handoff"
            applyEcho || applyLiveReverb -> "echo_release"
            else -> "transparent_blend"
        }
        val installedPlan = install(name, effStart, effEntry, effDur, points, curves, scene, strategyName)
        if (applyLiveThreeBand || applyLiveReverb || tempo != null) {
            liveFx?.register(
                installedPlan,
                LiveTransitionSpec(
                    window = window,
                    threeBand = applyLiveThreeBand,
                    reverb = p.effect.takeIf { applyLiveReverb },
                    tempo = tempo,
                    tempoKey = key.takeIf { tempo != null }
                )
            )
        }

        val clock = when {
            tempo != null -> "逐拍保调变速\u2002"
            selected.beatTempo != null -> "原速对拍\u2002"
            else -> ""
        }
        return if (recommended != null) {
            val source = if (cloud != null) "Gemini 自动过渡" else "自动"
            "已替换过渡计划\u2002$source\u2002$clock${p.bars}小节 (${fmtCue(effStart)}→${fmtCue(effEntry)})"
        } else if (savedPlan == null) {
            "已替换过渡计划\u2002原速自动过渡\u2002${p.bars}小节"
        } else {
            val presetLabel = Plan.presets.firstOrNull { it.matches(p) }?.label
                ?: Plan.volumes[p.volume]
                ?: "自定义"
            "已替换过渡计划\u2002$presetLabel\u2002$clock${p.bars}小节 (${fmtCue(effStart)}→${fmtCue(effEntry)})"
        }
    }

    private fun alignedCues(
        beatsA: List<*>, beatsB: List<*>, targetA: Long, targetB: Long, earliestA: Long,
        lengthA: Long, lengthB: Long, overlap: Long, bpmA: Double, bpmB: Double
    ): Pair<Long, Long>? {
        val gap = abs(bpmB - bpmA)
        val driftLimit = if (gap == 0.0) overlap else (15000.0 / gap).roundToLong()
        val minOffset = max(0L, overlap - driftLimit)
        val maxOffset = min(overlap, driftLimit)
        if (minOffset > maxOffset) return null
        val half = ((overlap + 1) / 2).coerceIn(minOffset, maxOffset)
        val offsets = mutableSetOf(half, minOffset, maxOffset)
        val toleranceA = (120000.0 / bpmA).roundToLong()
        val toleranceB = (120000.0 / bpmB).roundToLong()
        val limitsA = max(earliestA, targetA - toleranceA)..min(lengthA - overlap, targetA + toleranceA)
        val limitsB = max(-250L, targetB - toleranceB)..min(lengthB - overlap, targetB + toleranceB)
        if (limitsA.isEmpty() || limitsB.isEmpty()) return null

        fun collectAnchors(beats: List<*>, target: Long, limits: LongRange): List<Long> {
            return beats.filterIsInstance<Long>().filter { beat ->
                if (beat !in limits.first + minOffset..limits.last + maxOffset) return@filter false
                for (cue in listOf(target, limits.first, limits.last)) {
                    if (beat - cue in minOffset..maxOffset) offsets += beat - cue
                }
                true
            }
        }
        val nearA = collectAnchors(beatsA, targetA, limitsA)
        val nearB = collectAnchors(beatsB, targetB, limitsB)

        fun nearestCue(beats: List<Long>, offset: Long, target: Long, limits: LongRange): Long? =
            beats.asSequence().map { it - offset }.filter { it in limits }
                .minByOrNull { abs(it - target) }

        var best: Pair<Long, Long>? = null
        var bestDistance = Long.MAX_VALUE
        for (offset in offsets.sortedBy { abs(it - half) }) {
            val a = nearestCue(nearA, offset, targetA, limitsA) ?: continue
            val b = nearestCue(nearB, offset, targetB, limitsB) ?: continue
            val distance = abs(a - targetA) + abs(b - targetB)
            if (distance < bestDistance) {
                best = a to b
                bestDistance = distance
            }
        }
        return best
    }
}

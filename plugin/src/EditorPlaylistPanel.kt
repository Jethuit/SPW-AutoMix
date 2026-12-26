@file:OptIn(
    androidx.compose.runtime.InternalComposeApi::class,
    androidx.compose.ui.ExperimentalComposeUiApi::class,
    com.moriafly.salt.ui.UnstableSaltUiApi::class,
    com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class
)
package automix

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.material.Icon
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.MyLocation
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.moriafly.salt.ui.BasicButton
import com.moriafly.salt.ui.ButtonColors
import com.moriafly.salt.ui.ControlSize
import com.moriafly.salt.ui.SaltTheme
import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint.MediaItem
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlin.math.*

private val playlistHeaderActionWidth = 74.dp

private fun resolveSavedPairs(library: List<MediaItem>, keys: Set<String>): List<Pair<MediaItem, MediaItem>> {
    if (keys.isEmpty()) return emptyList()

    val tracksById = library.associateBy { it.id }
    val incomingByOutgoingId = HashMap<String, MutableList<MediaItem>>()
    for (key in keys) {
        val (outgoingId, incomingId) = splitPairKey(key) ?: continue
        val incoming = tracksById[incomingId] ?: continue
        incomingByOutgoingId.getOrPut(outgoingId) { mutableListOf() }.add(incoming)
    }

    // Emit in library order, including repeated outgoing IDs, with each group in saved-key order.
    return buildList {
        for (outgoing in library) {
            val incomingTracks = incomingByOutgoingId[outgoing.id] ?: continue
            for (incoming in incomingTracks) add(outgoing to incoming)
        }
    }
}

@Composable
internal fun EditorLibraryState.PlaylistPanel(
    modifier: Modifier, removeCurrentPair: (() -> Unit)?, host: HostPlayback?,
    savedPlans: Map<String, Plan>, allKeys: Set<String>, playlistScroll: LazyListState, locateButton: HostLocateButton?
) {
    val skin = LocalSkin.current
    val pair = displayedPair
    val songSettings by plugin.songSelection.collectAsState()
    val songStatus by plugin.songStatus.collectAsState()
    var showSongSettings by remember { mutableStateOf(false) }
    if (showSongSettings && !LocalAutoMixPageClosing.current) {
        SongSelectionDialog(plugin, songSettings) { showSongSettings = false }
    }
    val (a, b, selectedPairKeys) = pair
    val queueEntries = queue.entries
    val queueTracks = remember(queueEntries) { queueEntries.map { it.item } }
    val activePlaylist = activePlaylist
    val activePlaylistItems = remember(activePlaylist) { activePlaylist?.tracks?.map { it.item }.orEmpty() }
    val libraryTracks = library
    val savedPairs by remember(savedPlans, libraryTracks) {
        lazy(LazyThreadSafetyMode.NONE) { resolveSavedPairs(libraryTracks, savedPlans.keys) }
    }
    val canShowLostPairs = savedPairLibraryReady
    val lostPairs by remember(savedPlans, allKeys, libraryTracks, canShowLostPairs) {
        lazy(LazyThreadSafetyMode.NONE) {
            if (!canShowLostPairs) return@lazy emptyList()
            val visible = savedPairs.mapTo(HashSet()) { (a, b) -> pairKey(a.id, b.id) }
            allKeys.filter { it !in visible }
        }
    }

    val candidateIndex by remember(libraryTracks) {
        lazy(LazyThreadSafetyMode.NONE) { SavedPairLibrary(libraryTracks) }
    }

    fun resolveHighlightedPair(
        tracks: List<MediaItem>,
        rowKeys: List<String>,
        currentTrackIndex: Int,
        isAdjacent: (Int) -> Boolean,
        wrapAround: Boolean
    ): Pair<Int, Int> {
        val itemA = a
        val itemB = b
        if (itemA == null && itemB == null) return -1 to -1
        if (itemA != null && itemB != null) {
            selectedPairKeys?.let { (keyA, keyB) ->
                val idxA = rowKeys.indexOf(keyA)
                val idxB = rowKeys.indexOf(keyB)
                if (idxA in tracks.indices && idxB in tracks.indices &&
                    tracks[idxA].id == itemA.id && tracks[idxB].id == itemB.id) {
                    return idxA to idxB
                }
            }
            if (currentTrackIndex in tracks.indices && tracks[currentTrackIndex].id == itemA.id) {
                val nextIdx = currentTrackIndex + 1
                if (nextIdx < tracks.size && isAdjacent(currentTrackIndex) && tracks[nextIdx].id == itemB.id) {
                    return currentTrackIndex to nextIdx
                }
                if (wrapAround && currentTrackIndex == tracks.lastIndex && tracks.size > 1 && tracks.first().id == itemB.id) {
                    return currentTrackIndex to 0
                }
            }
            for (i in 0 until tracks.lastIndex) {
                if (isAdjacent(i) && tracks[i].id == itemA.id && tracks[i + 1].id == itemB.id) {
                    return i to (i + 1)
                }
            }
            if (wrapAround && tracks.size > 1 && tracks.last().id == itemA.id && tracks.first().id == itemB.id) {
                return tracks.lastIndex to 0
            }
        }
        val idxA = itemA?.let { target -> tracks.indexOfFirst { it.id == target.id } } ?: -1
        val idxB = itemB?.let { target -> tracks.indexOfFirst { it.id == target.id && it.id != itemA?.id } } ?: -1
        return idxA to idxB
    }

    @OptIn(ExperimentalFoundationApi::class)
    fun LazyListScope.mixTrackItems(
        tracks: List<MediaItem>,
        rowKeys: List<String>,
        drag: PlaylistRowDrag,
        rowNumbers: List<Int> = emptyList(),
        currentTrackIndex: Int = -1,
        canReorder: Boolean,
        moveEnabled: Boolean = true,
        isAdjacent: (Int) -> Boolean = { true },
        wrapAround: Boolean = false,
        onPlay: ((Int) -> Unit)? = null,
        canQueueNext: (Int) -> Boolean = { false },
        queueNextLabel: String = "添加到下一首",
        onQueueNext: ((Int) -> Unit)? = null
    ) {
        val (highlightIdxA, highlightIdxB) = resolveHighlightedPair(
            tracks, rowKeys, currentTrackIndex, isAdjacent, wrapAround
        )
        items(tracks.size, key = { playlistRowKey(rowKeys[it]) }) { idx ->
            val track = tracks[idx]
            val rowKey = rowKeys[idx]
            val palette = remember(skin) { stagePalette(skin) }
            val stridePx = with(LocalDensity.current) {
                (playlistTrackHeight.roundToPx() + playlistTransitionHeight.roundToPx()).toFloat()
            }
            val dragPosition = drag.displayPosition(rowKeys)
            val dragOrigin = dragPosition?.origin?.index ?: -1
            val dragTargetIdx = dragPosition?.target(stridePx, tracks.size) ?: -1
            val isA = idx == highlightIdxA
            val isB = idx == highlightIdxB
            val isDragging = dragPosition?.origin?.key == rowKey
            val animY = remember { Animatable(0f) }
            var prevIdx by remember { mutableStateOf(idx) }
            val curIsDragging by rememberUpdatedState(isDragging)
            val completedDrop = drag.drop?.takeIf { it.position.origin.key == rowKey && it.expectedKeys == rowKeys }

            val dragShiftTarget = when {
                isDragging || dragOrigin < 0 || dragTargetIdx < 0 -> 0f
                dragOrigin < dragTargetIdx && idx in (dragOrigin + 1)..dragTargetIdx -> -stridePx
                dragOrigin > dragTargetIdx && idx in dragTargetIdx until dragOrigin -> stridePx
                else -> 0f
            }

            LaunchedEffect(idx, dragShiftTarget) {
                if (prevIdx != idx) {
                    val oldIdx = prevIdx
                    prevIdx = idx
                    if (completedDrop != null) {
                        animY.snapTo(completedDrop.settleOffset)
                        animY.animateTo(0f, spring(dampingRatio = 0.80f, stiffness = 520f))
                    } else if (!curIsDragging) {
                        val continuousStart = animY.value + (oldIdx - idx) * stridePx
                        animY.snapTo(continuousStart)
                        if (abs(continuousStart - dragShiftTarget) > 0.5f) {
                            animY.animateTo(dragShiftTarget, spring(dampingRatio = 0.82f, stiffness = 500f))
                        } else {
                            animY.snapTo(dragShiftTarget)
                        }
                    }
                } else if (!curIsDragging) {
                    if (abs(animY.value - dragShiftTarget) > 0.5f) {
                        animY.animateTo(dragShiftTarget, spring(dampingRatio = 0.82f, stiffness = 500f))
                    } else {
                        animY.snapTo(dragShiftTarget)
                    }
                }
            }

            val rowShape = RoundedCornerShape(10.dp)
            var rowHovered by remember(rowKey) { mutableStateOf(false) }
            val rowBg = when {
                isA -> palette.curveVol.copy(alpha = if (skin.isDark) 0.16f else 0.08f).compositeOver(skin.surface)
                isB -> palette.curveFilter.copy(alpha = if (skin.isDark) 0.16f else 0.08f).compositeOver(skin.surface)
                rowHovered -> if (skin.pageBackground.alpha < 1f) skin.hover
                    else skin.hover.copy(alpha = 0.45f).compositeOver(skin.surface)
                else -> skin.surface
            }
            val rowBorder = when {
                isA -> palette.curveVol.copy(alpha = 0.48f)
                isB -> palette.curveFilter.copy(alpha = 0.48f)
                else -> skin.line
            }
            val hasNext = idx + 1 < tracks.size && isAdjacent(idx) && track.id != tracks[idx + 1].id
            val hasWrap = wrapAround && idx == tracks.lastIndex && tracks.size > 1 && track.id != tracks.first().id
            val hasPrevious = idx > 0 && isAdjacent(idx - 1) && track.id != tracks[idx - 1].id
            Column {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .height(playlistTrackHeight)
                        .graphicsLayer {
                            translationY = animY.value
                            alpha = if (isDragging) 0f else 1f
                        }
                        .clip(rowShape)
                        .onPointerEvent(PointerEventType.Enter) { rowHovered = true }
                        .onPointerEvent(PointerEventType.Exit) { rowHovered = false }
                        .background(rowBg)
                        .border(1.dp, rowBorder, rowShape)
                        .combinedClickable(
                            enabled = (hasNext || hasWrap || hasPrevious || onPlay != null) && dragPosition == null,
                            onDoubleClick = onPlay?.let { play -> { play(idx) } },
                            onClick = {
                                if (hasNext) selectPair(track to tracks[idx + 1], rowKey to rowKeys[idx + 1])
                                else if (hasWrap) selectPair(track to tracks.first(), rowKey to rowKeys.first())
                                else if (hasPrevious) selectPair(tracks[idx - 1] to track, rowKeys[idx - 1] to rowKey)
                            }
                        )
                        .padding(horizontal = playlistRowPadding, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    PlaylistTrackRowContent(
                        track = track,
                        rowNumber = rowNumbers.getOrNull(idx) ?: (idx + 1),
                        isCurrent = idx == currentTrackIndex,
                        isA = isA,
                        isB = isB,
                        emphasizeIndex = isA || isB || isDragging,
                        covers = covers,
                        metadata = trackMetadata[track.path],
                        palette = palette,
                        canReorder = canReorder,
                        handleEnabled = moveEnabled,
                        handleEmphasized = rowHovered || isA || isB,
                        showQueueNext = rowHovered && dragPosition == null && onQueueNext != null && canQueueNext(idx),
                        queueNextLabel = queueNextLabel,
                        onQueueNext = onQueueNext?.let { action -> { action(idx) } }
                    )
                }

                if (hasNext || hasWrap) {
                    val nextIdx = if (hasNext) idx + 1 else 0
                    val t1 = track
                    val t2 = tracks[nextIdx]
                    val transitionKey = pairKey(t1.id, t2.id)
                    val savedPlan = savedPlans[transitionKey]?.takeIf {
                        savedTracks(transitionKey)?.matchesPaths(t1.path, t2.path) == true
                    }
                    val unsaved = hasUnsavedDraft(transitionKey, savedPlan)
                    val isEditing = idx == highlightIdxA && nextIdx == highlightIdxB
                    val emphasized = isEditing || savedPlan != null || unsaved
                    val pillShape = RoundedCornerShape(7.dp)
                    var connHovered by remember(transitionKey, idx) { mutableStateOf(false) }
                    val pillBg = when {
                        isEditing -> skin.accent.copy(alpha = if (skin.isDark) 0.26f else 0.14f)
                        savedPlan != null || unsaved -> skin.accent.copy(alpha = if (skin.isDark) 0.16f else 0.09f)
                        connHovered -> skin.surface
                        else -> Color.Transparent
                    }
                    val pillBorder = when {
                        isEditing -> skin.accent.copy(alpha = 0.55f)
                        savedPlan != null || unsaved -> skin.accent.copy(alpha = 0.35f)
                        connHovered -> skin.line
                        else -> Color.Transparent
                    }
                    val pillTextCol = when {
                        isEditing || savedPlan != null || unsaved -> skin.accent
                        connHovered -> skin.text
                        else -> skin.muted
                    }
                    val pillText = when {
                        unsaved -> if (isEditing) null else "未保存修改"
                        savedPlan != null -> planSummary(savedPlan)
                        hasWrap -> "循环过渡 · 自动"
                        else -> "自动"
                    }
                    val connAlpha by animateFloatAsState(
                        targetValue = if (dragPosition != null) 0.18f else 1f
                    )
                    val stemCol = when {
                        emphasized -> skin.accent.copy(alpha = 0.72f)
                        connHovered -> skin.muted.copy(alpha = 0.65f)
                        else -> skin.muted.copy(alpha = 0.28f)
                    }
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .height(playlistTransitionHeight)
                            .graphicsLayer { alpha = connAlpha }
                            .padding(horizontal = playlistRowPadding),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Spacer(Modifier.width(26.dp))
                        Box(Modifier.width(playlistCoverSize).fillMaxHeight(), contentAlignment = Alignment.Center) {
                            Box(Modifier.width(1.5.dp).fillMaxHeight().background(stemCol))
                        }
                        Row(
                            Modifier
                                .sizeIn(minWidth = 28.dp, minHeight = 22.dp)
                                .clip(pillShape)
                                .onPointerEvent(PointerEventType.Enter) { connHovered = true }
                                .onPointerEvent(PointerEventType.Exit) { connHovered = false }
                                .background(pillBg)
                                .then(if (pillBorder != Color.Transparent) Modifier.border(0.8.dp, pillBorder, pillShape) else Modifier)
                                .semantics { if (pillText == null) contentDescription = "编辑 ${t1.title} 到 ${t2.title} 的转场" }
                                .clickable(role = Role.Button) { selectPair(t1 to t2, rowKey to rowKeys[nextIdx]) }
                                .padding(horizontal = 8.dp, vertical = 2.dp),
                            horizontalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterHorizontally),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (pillText != null) {
                                BasicText(
                                    pillText,
                                    modifier = Modifier.weight(1f, fill = false),
                                    style = skin.sub.copy(
                                        color = pillTextCol,
                                        fontSize = 11.sp,
                                        fontWeight = if (emphasized) FontWeight.Medium else FontWeight.Normal
                                    ),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            Canvas(Modifier.size(5.dp, 7.dp)) {
                                val middle = Offset(size.width * 0.80f, size.height * 0.50f)
                                val stroke = 1.dp.toPx()
                                drawLine(pillTextCol, Offset(size.width * 0.25f, size.height * 0.10f), middle, stroke, StrokeCap.Round)
                                drawLine(pillTextCol, middle, Offset(size.width * 0.25f, size.height * 0.90f), stroke, StrokeCap.Round)
                            }
                        }
                    }
                } else if (idx + 1 < tracks.size) {
                    Spacer(Modifier.height(playlistTransitionHeight))
                }
            }
        }
    }


    val curQueueIdx = queueEntries.indexOfFirst { it.displayIndex == queue.currentIndex }
    val locateIndex = queueEntries.getOrNull(curQueueIdx)?.item?.id?.let { currentId ->
        when (playlistTab) {
            "queue" -> curQueueIdx + 1 // Item 0 is the queue header.
            "playlists" -> activePlaylistItems.indexOfFirst { it.id == currentId }
            "saved" -> savedPairs.indexOfFirst { (outgoing, incoming) -> outgoing.id == currentId || incoming.id == currentId }
            else -> -1
        }
    } ?: -1
    val hasQueueWrap = queueEntries.size > 1 &&
        queueEntries.first().displayIndex == 0 &&
        queueEntries.last().displayIndex == queue.order.lastIndex &&
        queueEntries.last().item.id != queueEntries.first().item.id &&
        queue.currentIndex == queue.order.lastIndex &&
        queue.nextPair?.let { it.first.id == queueEntries.last().item.id && it.second.id == queueEntries.first().item.id } == true
    val cardSummary = when (playlistTab) {
        "queue" -> {
            val posText = if (queue.currentIndex in queue.order.indices) {
                "当前 ${queue.currentIndex + 1}/${queue.order.size}"
            } else "${queue.order.size} 首队列"
            val adjacentSaved = queueTracks.zipWithNext().withIndex().count { (idx, pair) ->
                queueEntries[idx].displayIndex + 1 == queueEntries[idx + 1].displayIndex &&
                    pairKey(pair.first.id, pair.second.id) in savedPlans
            }
            val wrapSaved = if (hasQueueWrap && pairKey(queueTracks.last().id, queueTracks.first().id) in savedPlans) 1 else 0
            val savedCount = adjacentSaved + wrapSaved
            if (savedCount == 0) posText else "$posText · 已自定义 $savedCount 处"
        }
        "saved" -> if (lostPairs.isEmpty()) "${savedPairs.size} 组已保存过渡"
            else "${savedPairs.size} 组已保存 · ${lostPairs.size} 组待关联"
        else -> null
    }

    Row(modifier) {
        Column(Modifier.weight(1f).fillMaxHeight()) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(start = 12.dp, end = 12.dp, top = 10.dp, bottom = 8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    BasicText(
                        if (playlistTab == "custom") "选择转场歌曲" else "播放列表",
                        modifier = Modifier.weight(1f),
                        style = skin.main.copy(color = skin.text, fontWeight = FontWeight.SemiBold),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (playlistTab == "queue") {
                        Chip("自动选歌", selected = songSettings != null, compact = true,
                            enabled = host?.canReorderQueue == true || songSettings != null) {
                            showSongSettings = true
                        }
                    }
                    MaterialSymbolButton(
                        symbol = if (following) MaterialSymbol.Keep else MaterialSymbol.KeepOff,
                        enabled = true,
                        tint = if (following) skin.text else skin.muted,
                        contentDesc = if (following) "跟随播放（已开启）" else "跟随播放（已关闭）"
                    ) {
                        showPair(if (following) pair else null)
                    }
                    MaterialSymbolButton(MaterialSymbol.Refresh, enabled = !refreshing && !movingQueue && !movingPlaylist && scanJob == null) {
                        refreshFromPanel()
                    }
                }
                SegmentedTabs(
                    options = listOf("queue" to "队列", "playlists" to "歌单", "saved" to "已保存", "custom" to "选歌"),
                    selected = playlistTab,
                    onSelect = ::selectTab
                )
                if (playlistTab == "queue") {
                    if (songSettings != null) {
                        BasicText(songStatus, style = skin.sub.copy(color = skin.muted), maxLines = 1,
                            overflow = TextOverflow.Ellipsis)
                    }
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(Modifier.weight(1f)) {
                            cardSummary?.let {
                                BasicText(
                                    it,
                                    style = SaltTheme.textStyles.sub.copy(color = SaltTheme.colors.subText),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                        if (scanningQueue) {
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                val progress = if (applyingQueueOrder) "正在同步队列…" else scanProgress
                                    ?.let { (done, total) -> "扫描 $done/$total" }.orEmpty()
                                Label(progress, small = true)
                                if (!applyingQueueOrder) Chip("取消", compact = true) { scanJob?.cancel() }
                            }
                        } else {
                            val fixed = (queue.currentIndex + 1).coerceIn(0, queue.order.size)
                            Chip(
                                "智能重排", primary = true, compact = true,
                                enabled = host?.canReorderQueue == true && !queue.shuffled && !refreshing &&
                                    !movingQueue && scanJob == null && queue.order.size - fixed >= 2,
                                modifier = Modifier.width(playlistHeaderActionWidth),
                                click = ::reorderUpcomingQueue
                            )
                        }
                    }
                } else {
                    cardSummary?.let { Label(it, small = true) }
                }
                if (playlistTab == "playlists") {
                    val pl = activePlaylist
                    if (playlists.isNotEmpty()) {
                        PlaylistToolbar(
                            playlists = playlists,
                            current = pl,
                            canPick = scanJob == null && !movingPlaylist,
                            canScan = !refreshing && !movingPlaylist && scanJob == null && (pl?.tracks?.size ?: 0) >= 2,
                            activity = scanProgress?.takeUnless { scanningQueue }?.let { (done, total) -> "扫描 $done/$total" },
                            onCancel = if (scanJob != null && !scanningQueue) ({ scanJob?.cancel() }) else null,
                            onPick = { choosePlaylist(it.id) },
                            onScan = { pl?.let { scanTracks(it.members.map(PlaylistMember::path)) } }
                        )
                    }
                    val note = when {
                        scanNote.isNotBlank() -> scanNote
                        playlistNote.isNotBlank() -> playlistNote
                        playlists.isEmpty() -> "未读取到 SPW 歌单，可点击刷新"
                        pl != null && pl.tracks.size < 2 -> "编辑转场需要至少两首本地歌曲"
                        pl != null && pl.tracks.size != pl.members.size -> "含未匹配本地曲目，暂不支持调序"
                        else -> null
                    }
                    note?.let { Label(it, small = true) }
                }
            }

            SaltDivider()

        val rowDrag = remember(playlistScroll) { PlaylistRowDrag() }
        val queueKeys = remember(queueEntries) { queueEntries.map { it.queueId.toString() } }
        val playlistKeys = remember(activePlaylist) { activePlaylist?.tracks?.map { it.rowKey }.orEmpty() }
        val canReorderQueue = if (queue.shuffled) host?.canReorderShuffledQueue == true else host?.canReorderQueue == true
        val canMoveQueue = canReorderQueue && !movingQueue && !refreshing && !scanningQueue
        val canReorderPlaylist = activePlaylist?.let {
            host?.canReorderPlaylists == true && it.tracks.size == it.members.size
        } == true
        val canMovePlaylist = !movingPlaylist && !refreshing && scanJob == null
        val reorder = when {
            playlistTab == "queue" && canMoveQueue -> PlaylistReorder(queueTracks, queueKeys, queue.shuffled, ::handleMoveQueue)
            playlistTab == "playlists" && activePlaylist != null && canReorderPlaylist && canMovePlaylist ->
                PlaylistReorder(activePlaylistItems, playlistKeys) { from, to, onRejected ->
                    handleMovePlaylist(activePlaylist.id, from, to, onRejected)
                }
            else -> null
        }
        val visibleKeys = when (playlistTab) {
            "queue" -> queueKeys
            "playlists" -> playlistKeys
            else -> emptyList()
        }
        val playlistItems: LazyListScope.() -> Unit = {
            when (playlistTab) {
                "queue" -> {
                    val notes = listOfNotNull(
                        "随机播放顺序 · 关闭随机播放后可调序".takeIf { queue.shuffled && !canReorderQueue },
                        queueNote.takeIf { it.isNotBlank() }
                    )
                    item("queue-header") {
                        if (notes.isNotEmpty()) {
                            Column(Modifier.padding(bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                for (note in notes) Label(note, small = true)
                            }
                        }
                    }
                    mixTrackItems(
                        tracks = queueTracks,
                        rowKeys = queueKeys,
                        drag = rowDrag,
                        rowNumbers = queueEntries.map { it.displayIndex + 1 },
                        currentTrackIndex = curQueueIdx,
                        canReorder = canReorderQueue,
                        moveEnabled = canMoveQueue,
                        isAdjacent = { i -> queueEntries[i].displayIndex + 1 == queueEntries[i + 1].displayIndex },
                        wrapAround = hasQueueWrap,
                        onPlay = if (host?.canPlayTracks == true) { index ->
                            playFromList { it.playQueueTrack(queueEntries[index]) }
                        } else null,
                        canQueueNext = { idx ->
                            idx != curQueueIdx &&
                                (queue.shuffled || curQueueIdx < 0 || queueEntries[idx].displayIndex != queue.currentIndex + 1)
                        },
                        queueNextLabel = if (queue.shuffled) "添加到下一首" else "置为下一首",
                        onQueueNext = if ((!queue.shuffled && host?.canReorderQueue == true) || host?.canQueueNext == true) { index ->
                            queueNextFromQueue(queueEntries[index])
                        } else null
                    )
                }
                "playlists" -> {
                    val pl = activePlaylist
                    if (pl != null && pl.tracks.isNotEmpty()) {
                        mixTrackItems(
                            tracks = activePlaylistItems,
                            rowKeys = playlistKeys,
                            drag = rowDrag,
                            rowNumbers = pl.tracks.map { it.memberIndex + 1 },
                            canReorder = canReorderPlaylist,
                            moveEnabled = canMovePlaylist,
                            isAdjacent = { i -> pl.tracks[i].memberIndex + 1 == pl.tracks[i + 1].memberIndex },
                            onPlay = if (host?.canPlayTracks == true) { index ->
                                playFromList { it.playPlaylistTrack(activePlaylistItems, index) }
                            } else null,
                            canQueueNext = { true },
                            queueNextLabel = "添加到下一首",
                            onQueueNext = if (host?.canQueueNext == true) { index ->
                                val item = activePlaylistItems[index]
                                queueNextTracks(listOf(item))
                            } else null
                        )
                    }
                }
                "saved" -> {
                    if (savedPairs.isEmpty() && lostPairs.isEmpty()) {
                        item("saved-empty") { Label("暂无已保存的曲对过渡", small = true) }
                    } else {
                        items(savedPairs.size, key = { index ->
                            val (sA, sB) = savedPairs[index]
                            "saved:" + pairKey(sA.id, sB.id)
                        }) { idx ->
                            val (sA, sB) = savedPairs[idx]
                            val key = pairKey(sA.id, sB.id)
                            val isSel = a?.id == sA.id && b?.id == sB.id
                            val currentPlayingId = queueEntries.getOrNull(curQueueIdx)?.item?.id
                            val canQueueNext = host?.canQueueNext == true
                            val canRemove = key !in writingPlans
                            val canOpenMenu = !LocalAutoMixPageClosing.current && (canQueueNext || canRemove)
                            val anchor = AutoMixMenuAnchor.rememberAnchor()
                            var menuOpen by remember { mutableStateOf(false) }
                            LaunchedEffect(canOpenMenu) {
                                if (!canOpenMenu) menuOpen = false
                            }
                            val menuTrigger = if (canOpenMenu) {
                                anchor.attach(Modifier)
                                    .onPointerEvent(PointerEventType.Press) { event ->
                                        if (event.buttons.isSecondaryPressed) {
                                            anchor.open { menuOpen = true }
                                            event.changes.forEach { it.consume() }
                                        }
                                    }
                                    .onPreviewKeyEvent { event ->
                                        val menuKey = event.key == Key.Menu || (event.key == Key.F10 && event.isShiftPressed)
                                        if (!menuKey || event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                                        anchor.open { menuOpen = true }
                                        true
                                    }
                            } else Modifier
                            Box(Modifier.padding(bottom = 6.dp)) {
                                Box(menuTrigger) {
                                    SavedTransitionRow(sA, sB, savedPlans[key], isSel, covers) {
                                        selectPair(sA to sB)
                                    }
                                }
                                AutoMixActionMenu(
                                    expanded = menuOpen && canOpenMenu,
                                    onDismissRequest = { menuOpen = false },
                                    anchor = anchor,
                                    commands = buildList {
                                        if (canQueueNext) add(MenuCommand("添加到下一首") {
                                            val next = if (currentPlayingId == sA.id) listOf(sB) else listOf(sA, sB)
                                            queueNextTracks(next)
                                        })
                                        if (canRemove) add(MenuCommand("删除") {
                                            if (isSel && removeCurrentPair != null) removeCurrentPair()
                                            else removeSavedPair(key)
                                        })
                                    }
                                )
                            }
                        }
                    }
                    items(lostPairs.size, key = { index -> "lost:" + lostPairs[index] }) { index ->
                        val key = lostPairs[index]
                        val ids = splitPairKey(key)
                        val refs = savedTracks(key)
                        val outgoing = remember(key, refs, libraryTracks) {
                            ids?.let { candidateIndex.candidates(it.first, refs?.outgoing) }.orEmpty()
                        }
                        val incoming = remember(key, refs, libraryTracks) {
                            ids?.let { candidateIndex.candidates(it.second, refs?.incoming) }.orEmpty()
                        }
                        var first by remember(outgoing) { mutableStateOf(0) }
                        var second by remember(incoming) { mutableStateOf(0) }
                        val from = outgoing.getOrNull(first)
                        val to = incoming.getOrNull(second)
                        var confirming by remember(key, from, to) { mutableStateOf(false) }
                        Column(Modifier.fillMaxWidth().padding(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Label(savedPairLabel(key), small = true)
                            if (from == null || to == null) {
                                Label("曲目未找到，原方案已保留", small = true)
                            } else {
                                Label("候选 A · ${from.path}", small = true)
                                Label("候选 B · ${to.path}", small = true)
                                if (outgoing.size > 1 || incoming.size > 1) {
                                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        if (outgoing.size > 1) Chip("切换 A ${first + 1}/${outgoing.size}", compact = true) {
                                            first = (first + 1) % outgoing.size
                                        }
                                        if (incoming.size > 1) Chip("切换 B ${second + 1}/${incoming.size}", compact = true) {
                                            second = (second + 1) % incoming.size
                                        }
                                    }
                                }
                                val target = pairKey(from.id, to.id)
                                when {
                                    target != key && target in allKeys -> Label("候选曲对已有方案", small = true)
                                    from.id == to.id && ids?.first != ids?.second -> Label("请为两首歌选择不同音源", small = true)
                                    confirming -> {
                                        Label("确认将原方案关联到以上曲目？", small = true)
                                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                            Chip("取消", compact = true) { confirming = false }
                                            Chip("确认关联", compact = true, enabled = key !in writingPlans && target !in writingPlans) {
                                                confirmPair(key, from, to)
                                            }
                                        }
                                    }
                                    else -> Chip("关联候选曲目", compact = true) { confirming = true }
                                }
                            }
                            if (!confirming) Chip("删除", compact = true, enabled = key !in writingPlans) { removeSavedPair(key) }
                        }
                    }
                }
                "custom" -> item("custom-picker") {
                    if (library.isNotEmpty()) {
                        Column(
                            Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(skin.background)
                                .border(0.5.dp, skin.line, RoundedCornerShape(8.dp)).padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            InlinePicker(library, "从这首开始", a, covers) { song ->
                                showPair(EditorPair(song, b?.takeUnless { it.id == song.id }))
                            }
                            InlinePicker(library.filter { it.id != a?.id }, "下一首", b, covers) {
                                showPair(EditorPair(a, it))
                            }
                            Label("仅选择要编辑的两首歌，不改变播放队列。", small = true)
                            if (a != null) {
                                SaltDivider()
                                LibraryMatchPanel(matchingWorker, a, b, library, covers, onPin = { showPair(pair) }) { from, to ->
                                    showPair(EditorPair(from, to))
                                    playlistScroll.requestScrollToItem(0)
                                }
                            }
                        }
                    } else {
                        Label("请先等待曲库加载完成", small = true)
                    }
                }
            }
        }
        val panelPalette = remember(skin) { stagePalette(skin) }
        val (dragHighlightA, dragHighlightB) = when (playlistTab) {
            "queue" -> resolveHighlightedPair(
                tracks = queueTracks,
                rowKeys = queueKeys,
                currentTrackIndex = curQueueIdx,
                isAdjacent = { i -> queueEntries[i].displayIndex + 1 == queueEntries[i + 1].displayIndex },
                wrapAround = hasQueueWrap
            )
            "playlists" -> activePlaylist?.let { pl ->
                resolveHighlightedPair(
                    tracks = activePlaylistItems,
                    rowKeys = playlistKeys,
                    currentTrackIndex = -1,
                    isAdjacent = { i -> pl.tracks[i].memberIndex + 1 == pl.tracks[i + 1].memberIndex },
                    wrapAround = false
                )
            } ?: (-1 to -1)
            else -> -1 to -1
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            val hasLocateTarget = locateIndex >= 0
            val canLocate = hasLocateTarget && rowDrag.position == null
            val nativeLocate = locateButton?.takeIf { hasLocateTarget }
            val locateSource = nativeLocate?.source()
            val listModifier = remember(nativeLocate, locateSource) {
                val modifier = Modifier.fillMaxSize()
                if (nativeLocate != null && locateSource != null) nativeLocate.capture(modifier, locateSource)
                else modifier
            }
            PlaylistScrollArea(
                state = playlistScroll,
                modifier = listModifier,
                drag = rowDrag,
                reorder = reorder,
                rowKeys = visibleKeys,
                dragRowBackground = { position ->
                    val idx = position.origin.index
                    when {
                        idx == dragHighlightA -> panelPalette.curveVol.copy(alpha = if (skin.isDark) 0.16f else 0.08f).compositeOver(skin.surface)
                        idx == dragHighlightB -> panelPalette.curveFilter.copy(alpha = if (skin.isDark) 0.16f else 0.08f).compositeOver(skin.surface)
                        else -> skin.surface
                    }
                },
                dragRowContent = { position ->
                    val idx = position.origin.index
                    val track = position.origin.track
                    val rowNumber = when (playlistTab) {
                        "queue" -> queueEntries.getOrNull(idx)?.let { it.displayIndex + 1 } ?: (idx + 1)
                        "playlists" -> activePlaylist?.tracks?.getOrNull(idx)?.let { it.memberIndex + 1 } ?: (idx + 1)
                        else -> idx + 1
                    }
                    PlaylistTrackRowContent(
                        track = track,
                        rowNumber = rowNumber,
                        isCurrent = playlistTab == "queue" && idx == curQueueIdx,
                        isA = idx == dragHighlightA,
                        isB = idx == dragHighlightB,
                        emphasizeIndex = true,
                        covers = covers,
                        metadata = trackMetadata[track.path],
                        palette = panelPalette,
                        canReorder = true,
                        handleEnabled = true,
                        handleEmphasized = true
                    )
                },
                content = playlistItems
            )
            val placement = Modifier.align(Alignment.BottomEnd)
                .padding(end = playlistEndPadding, bottom = playerBarInset + playlistLocateBottomInset)
            val scrollToCurrent = { playlistScroll.requestScrollToItem(locateIndex) }
            if (canLocate && nativeLocate != null && locateSource != null) {
                nativeLocate.Draw(placement, locateSource, scrollToCurrent)
            } else if (locateButton == null) {
                BasicButton(
                    onClick = scrollToCurrent,
                    enabled = canLocate,
                    modifier = placement.size(playlistLocateButtonSize),
                    size = ControlSize.Small,
                    shape = CircleShape,
                    colors = ButtonColors(
                        containerColor = skin.popupBackground(),
                        contentColor = skin.text,
                        disabledContainerColor = skin.surface,
                        disabledContentColor = skin.muted
                    ),
                    border = BorderStroke(0.5.dp, SolidColor(skin.line)),
                    contentPadding = PaddingValues(0.dp)
                ) {
                    Icon(
                        imageVector = Icons.Outlined.MyLocation,
                        contentDescription = "定位当前播放的歌曲",
                        modifier = Modifier.size(20.dp),
                        tint = if (canLocate) skin.text else skin.muted.copy(alpha = 0.55f)
                    )
                }
            }
        }
        }
    }
}

@file:OptIn(
    androidx.compose.ui.ExperimentalComposeUiApi::class,
    com.moriafly.salt.ui.UnstableSaltUiApi::class,
    com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class
)
package automix

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.Icon
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint.MediaItem

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun EditorLibraryState.SongSearch(modifier: Modifier) {
    val skin = LocalSkin.current
    val expanded = searchQuery != null
    val reveal by animateFloatAsState(if (expanded) 1f else 0f, tween(200))
    val hint = "搜索歌曲、歌手或专辑"
    val action = if (expanded) "关闭搜索" else hint
    Row(modifier, horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
        if (expanded || reveal > 0f) {
            val focus = remember { FocusRequester() }
            Box(Modifier.weight(1f).padding(end = 6.dp), contentAlignment = Alignment.CenterEnd) {
                Box(Modifier.widthIn(max = 152.dp).clipToBounds()) {
                    BasicTextField(
                        value = searchQuery.orEmpty(),
                        onValueChange = { if (searchQuery != null) searchQuery = it },
                        enabled = expanded,
                        singleLine = true,
                        textStyle = skin.type.control.copy(color = skin.text),
                        cursorBrush = SolidColor(skin.accent),
                        modifier = Modifier.fillMaxWidth().height(30.dp)
                            .graphicsLayer {
                                translationX = size.width * (1f - reveal)
                                alpha = reveal
                            }
                            .clip(CircleShape).background(skin.surface)
                            .border(1.dp, skin.line, CircleShape)
                            .focusRequester(focus)
                            .semantics { contentDescription = hint }
                            .onPreviewKeyEvent {
                                if (it.key == Key.Escape && it.type == KeyEventType.KeyDown) {
                                    searchQuery = null
                                    true
                                } else false
                            },
                        decorationBox = { field ->
                            Box(Modifier.fillMaxSize().padding(horizontal = 10.dp), contentAlignment = Alignment.CenterStart) {
                                if (searchQuery.isNullOrEmpty()) {
                                    BasicText("搜索", style = skin.type.control.copy(color = skin.muted), maxLines = 1)
                                }
                                field()
                            }
                        }
                    )
                }
            }
            LaunchedEffect(expanded) {
                if (expanded) focus.requestFocus()
            }
        }
        TooltipArea(tooltip = {
            BasicText(action, Modifier.background(skin.popupBackground(), skin.smallShape)
                .border(1.dp, skin.line, skin.smallShape).padding(8.dp),
                style = skin.type.secondary.copy(color = skin.text))
        }) {
            var hovered by remember { mutableStateOf(false) }
            val shape = if (expanded) CircleShape else skin.smallShape
            Box(
                Modifier.size(30.dp).clip(shape)
                    .onPointerEvent(PointerEventType.Enter) { hovered = true }
                    .onPointerEvent(PointerEventType.Exit) { hovered = false }
                    .then(if (hovered) Modifier.background(skin.hover) else Modifier)
                    .clickable(role = Role.Button) { searchQuery = if (expanded) null else "" },
                contentAlignment = Alignment.Center
            ) {
                Icon(if (expanded) Icons.Default.Close else Icons.Default.Search, action,
                    Modifier.size(if (expanded) 18.dp else 20.dp), tint = skin.text)
            }
        }
    }
}

@Composable
internal fun EditorLibraryState.songListContent(
    recommendations: RecommendationState, scroll: LazyListState, canQueueNext: Boolean
): LazyListScope.() -> Unit {
    val view = panelView
    val a = displayedPair.outgoing
    val start = pickingStart
    val queryText = searchQuery.orEmpty().trim()
    val page = recommendations.page
    val matches = recommendations.matches
    val ranked = remember(matches, page) {
        matches.asSequence().drop(page * RECOMMENDATION_PAGE_SIZE).take(RECOMMENDATION_PAGE_SIZE).map { it.b }.toList()
    }
    val tracks = remember(view, queryText, library, queue.entries, queue.currentIndex, ranked, a?.id, start) {
        when (view) {
            "search" -> library.filter {
                (start || it.id != a?.id) && (it.title.contains(queryText, true) ||
                    it.artist.contains(queryText, true) || it.album.orEmpty().contains(queryText, true))
            }
            "library" -> library
            else -> ranked.ifEmpty {
                val entries = queue.entries
                val split = entries.indexOfFirst { it.displayIndex > queue.currentIndex }.coerceAtLeast(0)
                (entries.drop(split) + entries.take(split)).map { it.item }
                    .filterNot { it.id == a?.id }.distinctBy { it.id }
            }
        }
    }
    if (view == "search") LaunchedEffect(queryText) { scroll.requestScrollToItem(0) }
    return {
        item("songs-title") {
            Column(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                when (view) {
                    "search" -> Label("搜索结果\u2002${tracks.size}首", small = true)
                    "library" -> Label("本地曲库\u2002${tracks.size}首", small = true)
                    else -> if (a != null) {
                        RecommendationHeader(a, recommendations, scroll)
                        if (ranked.isEmpty() && tracks.isNotEmpty()) Label("从播放队列选择", small = true)
                    }
                }
            }
        }
        if (tracks.isEmpty() && view != "recommend") {
            item("songs-empty") {
                Label(when {
                    refreshing -> "正在读取曲库…"
                    library.isEmpty() -> message.ifBlank { "暂无本地歌曲" }
                    else -> "没有匹配的歌曲，试试其他关键词。"
                }, small = true)
            }
        }
        items(tracks.size, key = { playlistRowKey(tracks[it].id) }) { position ->
            SongChoice(tracks[position], canQueueNext)
        }
    }
}

@Composable
private fun RecommendationHeader(anchor: MediaItem, state: RecommendationState, scroll: LazyListState) {
    val current = state.index
    val skin = LocalSkin.current
    if (state.message.isNotBlank()) Label(state.message, small = true)
    if (current == null) {
        if (state.message.isBlank()) Label("正在准备匹配…", small = true)
        return
    }
    if (state.matches.isNotEmpty()) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            BasicText("为《${anchor.title}》匹配下一首", Modifier.weight(1f), style = skin.type.secondary.copy(color = skin.muted),
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (state.matches.size > RECOMMENDATION_PAGE_SIZE) {
                Chip("换一批", compact = true, quiet = true) {
                    scroll.requestScrollToItem(0)
                    val next = state.page + 1
                    state.page = if (next * RECOMMENDATION_PAGE_SIZE < state.matches.size) next else 0
                }
            }
        }
    } else if (state.matching && state.running == null) {
        Label("正在匹配歌曲…", small = true)
    } else if (state.running == null) {
        val missingAnchor = state.ready > 0 && !current.songs.first().ready
        val count = minOf(10, current.songs.size - state.ready)
        Column(Modifier.fillMaxWidth().clip(skin.cardShape).background(skin.surface).padding(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            BasicText(if (missingAnchor) "分析这首歌后即可匹配下一首" else "匹配下一首",
                style = skin.type.sectionTitle.copy(color = skin.text))
            when {
                current.songs.size < 2 -> Label("需要至少两首可读取的歌曲。", small = true)
                count == 0 -> Label("暂时没有其他可匹配的歌曲。", small = true)
                missingAnchor -> {
                    BasicText(anchor.title, style = skin.type.secondary.copy(color = skin.muted), maxLines = 1,
                        overflow = TextOverflow.Ellipsis)
                    Chip("分析当前歌曲", primary = true, compact = true) { state.request(1, edgesMissingOnly = true) }
                }
                else -> {
                    Label("分析开头、主体和结尾，找到适合接入的下一首。", small = true)
                    Chip("开始分析${count}首", primary = true, compact = true) { state.request(count, edgesMissingOnly = true) }
                }
            }
        }
    }
}

@Composable
private fun EditorLibraryState.SongChoice(track: MediaItem, canQueueNext: Boolean) {
    val skin = LocalSkin.current
    val current = if (pickingStart) displayedPair.outgoing else displayedPair.incoming
    val chosen = track.id == current?.id
    var hovered by remember { mutableStateOf(false) }
    var menu by remember { mutableStateOf(false) }
    val anchor = AutoMixMenuAnchor.rememberAnchor()
    val closing = LocalAutoMixPageClosing.current
    val background = when {
        chosen -> skin.accent.copy(alpha = if (skin.isDark) 0.20f else 0.11f)
        hovered || menu -> skin.hover
        else -> androidx.compose.ui.graphics.Color.Transparent
    }
    Box {
        PickerSong(
            track, covers,
            anchor.attach(
                Modifier.fillMaxWidth().height(playlistMetrics().trackHeight)
                    .clip(skin.smallShape)
                    .background(background)
                    .then(if (chosen) Modifier else Modifier.border(1.dp, skin.line, skin.smallShape))
            )
                .onPointerEvent(PointerEventType.Enter) { hovered = true }
                .onPointerEvent(PointerEventType.Exit) { hovered = false }
                .onPointerEvent(PointerEventType.Press) { event ->
                    if (event.buttons.isSecondaryPressed) {
                        anchor.open { menu = true }
                        event.changes.forEach { it.consume() }
                    }
                }.onPreviewKeyEvent {
                    val show = it.key == Key.Menu || (it.key == Key.F10 && it.isShiftPressed)
                    if (show && it.type == KeyEventType.KeyDown) {
                        anchor.open { menu = true }
                        true
                    } else false
                }.semantics { selected = chosen }
                .clickable(role = Role.RadioButton) { chooseTrack(track) }
                .padding(horizontal = 8.dp)
        ) {
            if (chosen) PopupSelectionMark(true)
            trackMetadata[track.path]?.bpmLabel?.let { bpm ->
                TrackBpmLabel(bpm)
            }
        }
        AutoMixActionMenu(menu && !closing, { menu = false }, anchor, buildList {
            add(MenuCommand("设为起始歌曲") { chooseTrack(track, asStart = true) })
            if (canQueueNext) add(MenuCommand("添加到下一首") { queueNextTracks(listOf(track)) })
        })
    }
}

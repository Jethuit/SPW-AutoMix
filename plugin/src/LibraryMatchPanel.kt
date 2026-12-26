@file:OptIn(
    androidx.compose.ui.ExperimentalComposeUiApi::class,
    com.moriafly.salt.ui.UnstableSaltUiApi::class,
    com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class
)
package automix

import androidx.compose.foundation.*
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
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint.MediaItem

@Composable
internal fun EditorLibraryState.SongSearch() {
    val skin = LocalSkin.current
    val hint = "搜索歌曲、歌手或专辑"
    Row(
        Modifier.fillMaxWidth().height(36.dp).clip(skin.smallShape).background(skin.surface)
            .border(1.dp, skin.line, skin.smallShape).padding(horizontal = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(7.dp)
    ) {
        Icon(Icons.Default.Search, null, Modifier.size(17.dp), tint = skin.muted)
        BasicTextField(
            value = query, onValueChange = { query = it }, singleLine = true,
            textStyle = skin.sub.copy(color = skin.text), cursorBrush = SolidColor(skin.accent),
            modifier = Modifier.weight(1f).semantics { contentDescription = hint }
                .onPreviewKeyEvent {
                    if (it.key == Key.Escape && it.type == KeyEventType.KeyDown && query.isNotEmpty()) {
                        query = ""
                        true
                    } else false
                },
            decorationBox = { field ->
                Box(contentAlignment = Alignment.CenterStart) {
                    if (query.isEmpty()) BasicText(hint, style = skin.sub.copy(color = skin.muted))
                    field()
                }
            }
        )
        if (query.isNotEmpty()) {
            Icon(Icons.Default.Close, "清空搜索", Modifier.size(24.dp).clickable { query = "" }.padding(3.dp),
                tint = skin.muted)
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
    val queryText = query.trim()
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
                    "search" -> Label("搜索结果 · ${tracks.size} 首", small = true)
                    "library" -> Label("本地曲库 · ${tracks.size} 首", small = true)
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
        if (state.message.isBlank()) Label("正在准备推荐…", small = true)
        return
    }
    if (state.running != null) AnalysisProgress(state)
    if (state.matches.isNotEmpty()) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            BasicText("为《${anchor.title}》推荐", Modifier.weight(1f), style = skin.sub.copy(color = skin.muted),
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
            BasicText(if (missingAnchor) "分析这首歌后即可获取推荐" else "开始获取歌曲推荐",
                style = skin.main.copy(color = skin.text, fontWeight = FontWeight.SemiBold))
            when {
                current.songs.size < 2 -> Label("需要至少两首可读取的歌曲。", small = true)
                count == 0 -> Label("暂时没有其他可推荐的歌曲。", small = true)
                missingAnchor -> {
                    BasicText(anchor.title, style = skin.sub.copy(color = skin.muted), maxLines = 1,
                        overflow = TextOverflow.Ellipsis)
                    Chip("分析当前歌曲", primary = true, compact = true) { state.request(1) }
                }
                else -> {
                    Label("分析歌曲的开头和结尾，找到适合接入的下一首。", small = true)
                    Chip("开始分析 $count 首", primary = true, compact = true) { state.request(count) }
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
            anchor.attach(Modifier.fillMaxWidth().height(playlistTrackHeight).clip(skin.smallShape).background(background))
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
                BasicText(bpm, style = skin.sub.copy(color = skin.muted), maxLines = 1)
            }
        }
        AutoMixActionMenu(menu && !closing, { menu = false }, anchor, buildList {
            add(MenuCommand("设为起始歌曲") { chooseTrack(track, asStart = true) })
            if (canQueueNext) add(MenuCommand("添加到下一首") { queueNextTracks(listOf(track)) })
        })
    }
}

@file:OptIn(
    androidx.compose.runtime.InternalComposeApi::class,
    androidx.compose.ui.ExperimentalComposeUiApi::class,
    com.moriafly.salt.ui.UnstableSaltUiApi::class,
    com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class
)
package automix

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.moriafly.salt.ui.BasicButton
import com.moriafly.salt.ui.ButtonColors
import com.moriafly.salt.ui.Card as SaltUiCard
import com.moriafly.salt.ui.ControlSize
import com.moriafly.salt.ui.ItemDivider
import com.moriafly.salt.ui.ItemEdit
import com.moriafly.salt.ui.SaltTheme
import com.moriafly.salt.ui.Switcher
import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint.MediaItem
import kotlinx.coroutines.*
import kotlin.math.*

// Keep the final rows reachable without clipping the content sampled by SPW's playback bar.
internal val playerBarInset = 84.dp

@Composable
internal fun SaltCard(content: @Composable ColumnScope.() -> Unit) {
    SaltUiCard(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = SaltTheme.colors.subBackground,
        border = BorderStroke(1.dp, SolidColor(SaltTheme.colors.stroke))
    ) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            content = content
        )
    }
}

@Composable
internal fun SaltDivider() {
    ItemDivider(color = SaltTheme.colors.stroke)
}

@Composable
internal fun Label(text: String, small: Boolean = false, color: Color? = null) {
    val base = if (small) SaltTheme.textStyles.sub else SaltTheme.textStyles.main
    val resolvedColor = color ?: if (small) SaltTheme.colors.subText else SaltTheme.colors.text
    BasicText(text, style = base.copy(color = resolvedColor))
}

@Composable
internal fun Chip(
    text: String,
    selected: Boolean = false,
    enabled: Boolean = true,
    primary: Boolean = false,
    compact: Boolean = false,
    quiet: Boolean = false,
    modifier: Modifier = Modifier,
    click: () -> Unit
) {
    val skin = LocalSkin.current
    val colors = SaltTheme.colors
    val isDark = SaltTheme.configs.isDarkTheme
    var hovered by remember { mutableStateOf(false) }
    val bg = when {
        primary -> colors.highlight
        selected -> colors.highlight.copy(alpha = if (isDark) 0.24f else 0.12f)
        hovered && enabled -> skin.hover
        quiet -> Color.Transparent
        else -> colors.background
    }
    val border = when {
        !enabled || quiet -> null
        primary -> BorderStroke(1.dp, SolidColor(colors.highlight))
        selected -> BorderStroke(1.dp, SolidColor(colors.highlight.copy(alpha = 0.45f)))
        else -> null
    }
    val textCol = when {
        primary -> colors.onHighlight
        selected -> colors.highlight
        else -> colors.text
    }
    BasicButton(
        onClick = click,
        modifier = modifier
            .onPointerEvent(PointerEventType.Enter) { hovered = true }
            .onPointerEvent(PointerEventType.Exit) { hovered = false },
        enabled = enabled,
        size = if (compact) ControlSize.Small else ControlSize.Regular,
        shape = SaltTheme.shapes.small,
        colors = ButtonColors(
            containerColor = bg,
            contentColor = textCol,
            disabledContainerColor = if (quiet) Color.Transparent else colors.background,
            disabledContentColor = colors.subText
        ),
        border = border,
        contentPadding = PaddingValues(horizontal = if (compact) 10.dp else 13.dp, vertical = if (compact) 5.dp else 7.dp)
    ) {
        BasicText(
            text,
            style = SaltTheme.textStyles.sub.copy(
                color = if (enabled) textCol else colors.subText,
                fontWeight = if (primary || selected) FontWeight.Medium else FontWeight.Normal
            ),
            maxLines = 1
        )
    }
}

@Composable
internal fun SegmentedTabs(
    options: List<Pair<String, String>>,
    selected: String,
    modifier: Modifier = Modifier,
    onSelect: (String) -> Unit
) {
    val skin = LocalSkin.current
    val colors = SaltTheme.colors
    val outerShape = RoundedCornerShape(8.dp)
    val itemShape = RoundedCornerShape(5.dp)
    Row(
        modifier
            .fillMaxWidth()
            .height(34.dp)
            .clip(outerShape)
            .background(colors.background)
            .padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        for ((key, label) in options) {
            val active = key == selected
            var hovered by remember(key) { mutableStateOf(false) }
            Box(
                Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .clip(itemShape)
                    .onPointerEvent(PointerEventType.Enter) { hovered = true }
                    .onPointerEvent(PointerEventType.Exit) { hovered = false }
                    .background(when {
                        active -> skin.selectedControl
                        hovered -> skin.hover
                        else -> Color.Transparent
                    })
                    .then(if (active) Modifier.border(1.dp, colors.stroke, itemShape) else Modifier)
                    .semantics {
                        this.selected = active
                    }
                    .clickable(role = Role.Tab) { onSelect(key) },
                contentAlignment = Alignment.Center
            ) {
                BasicText(
                    label,
                    style = SaltTheme.textStyles.sub.copy(
                        color = if (active) colors.text else colors.subText,
                        fontWeight = if (active) FontWeight.Medium else FontWeight.Normal
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}


internal data class PresetAction(val label: String, val selected: Boolean, val onClick: () -> Unit)

@Composable
internal fun EqualPresetTile(
    text: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    click: () -> Unit
) {
    val skin = LocalSkin.current
    val colors = SaltTheme.colors
    val isDark = SaltTheme.configs.isDarkTheme
    var hovered by remember { mutableStateOf(false) }
    val bg = when {
        selected -> colors.highlight.copy(alpha = if (isDark) 0.24f else 0.13f)
        hovered -> skin.hover
        else -> colors.background
    }
    val border = if (selected) BorderStroke(1.dp, SolidColor(colors.highlight.copy(alpha = 0.50f))) else null
    val textCol = if (selected) colors.highlight else colors.text
    BasicButton(
        onClick = click,
        modifier = modifier
            .height(34.dp)
            .onPointerEvent(PointerEventType.Enter) { hovered = true }
            .onPointerEvent(PointerEventType.Exit) { hovered = false },
        size = ControlSize.Regular,
        shape = SaltTheme.shapes.small,
        colors = ButtonColors(
            containerColor = bg,
            contentColor = textCol,
            disabledContainerColor = colors.background,
            disabledContentColor = colors.subText
        ),
        border = border,
        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)
    ) {
        BasicText(
            text,
            style = SaltTheme.textStyles.sub.copy(
                color = textCol,
                fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal
            ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
internal fun SwitchTile(
    barColor: Color,
    title: String,
    checked: Boolean,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
    onToggle: () -> Unit
) {
    val skin = LocalSkin.current
    val colors = SaltTheme.colors
    val shape = SaltTheme.shapes.small
    var hovered by remember { mutableStateOf(false) }
    Row(
        modifier
            .height(36.dp)
            .clip(shape)
            .onPointerEvent(PointerEventType.Enter) { hovered = true }
            .onPointerEvent(PointerEventType.Exit) { hovered = false }
            .background(if (hovered && enabled) skin.hover else colors.background)
            .clickable(enabled = enabled, role = Role.Switch, onClick = onToggle)
            .padding(horizontal = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(7.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(
            Modifier.weight(1f),
            horizontalArrangement = Arrangement.spacedBy(7.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(Modifier.size(6.dp).clip(CircleShape).background(barColor))
            BasicText(
                title,
                style = SaltTheme.textStyles.sub.copy(
                    color = if (enabled) colors.text else colors.subText,
                    fontWeight = FontWeight.Medium
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        Switcher(state = checked)
    }
}

@Composable
internal fun PickerSong(
    track: MediaItem, covers: PlaylistCoverStore, modifier: Modifier = Modifier, detail: String = track.artist
) {
    val skin = LocalSkin.current
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        PlaylistCover(track.id, covers, playlistCoverSize)
        Column(Modifier.weight(1f)) {
            BasicText(track.title, style = skin.main.copy(color = skin.text),
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (detail.isNotBlank()) BasicText(detail, style = skin.sub.copy(color = skin.muted),
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
internal fun InlinePicker(
    tracks: List<MediaItem>,
    label: String,
    current: MediaItem?,
    covers: PlaylistCoverStore,
    choose: (MediaItem) -> Unit
) {
    var query by remember { mutableStateOf("") }
    var browsing by remember { mutableStateOf(false) }
    var page by remember(query, tracks, browsing) { mutableStateOf(0) }
    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Label(label, small = true)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            if (current != null) PickerSong(current, covers, Modifier.weight(1f))
            else Box(Modifier.weight(1f)) { Label("请选择歌曲") }
            Chip(if (browsing) "收起" else "浏览", compact = true) { browsing = !browsing }
        }
        ItemEdit(
            text = query,
            onChange = { query = it.filterNot { char -> char == '\n' || char == '\r' } },
            hint = "输入歌名或歌手筛选…",
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = "搜索$label" }
        )
        if (query.isBlank() && !browsing) return@Column
        val matches = remember(query, tracks) {
            tracks.asSequence()
                .filter { query.isBlank() || it.title.contains(query, true) || it.artist.contains(query, true) }
                .toList()
        }
        if (matches.isEmpty()) Label("没有匹配的歌，换个歌名或歌手试试。", small = true)
        for (track in matches.drop(page * 6).take(6)) {
            val isCurrent = track.id == current?.id
            val background = if (isCurrent) LocalSkin.current.accent.copy(alpha = 0.12f) else Color.Transparent
            val row = Modifier.fillMaxWidth().clip(RoundedCornerShape(6.dp)).background(background)
                .semantics { selected = isCurrent }
                .clickable(role = Role.RadioButton) {
                    query = ""
                    browsing = false
                    page = 0
                    choose(track)
                }.padding(4.dp)
            PickerSong(track, covers, row)
        }
        if (matches.size > 6) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Chip("上一页", compact = true, enabled = page > 0) { page-- }
                Label("${page + 1} / ${(matches.size + 5) / 6}", small = true)
                Chip("下一页", compact = true, enabled = (page + 1) * 6 < matches.size) { page++ }
            }
        }
    }
}

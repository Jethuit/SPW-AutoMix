@file:OptIn(
    androidx.compose.runtime.InternalComposeApi::class,
    androidx.compose.ui.ExperimentalComposeUiApi::class,
    com.moriafly.salt.ui.UnstableSaltUiApi::class,
    com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class
)
package automix

import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.FocusInteraction
import androidx.compose.foundation.interaction.InteractionSource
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
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.node.DelegatableNode
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import com.moriafly.salt.ui.BasicButton
import com.moriafly.salt.ui.ButtonColors
import com.moriafly.salt.ui.Card as SaltUiCard
import com.moriafly.salt.ui.ControlSize
import com.moriafly.salt.ui.ItemDivider
import com.moriafly.salt.ui.SaltTheme
import com.moriafly.salt.ui.Switcher
import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint.MediaItem
import kotlinx.coroutines.*
import kotlin.math.*

// Keep the final rows reachable without clipping the content sampled by SPW's playback bar.
internal val playerBarInset = 84.dp

// Preserve a visible keyboard focus cue without the default hover and press fills.
internal data class FocusOnlyIndication(val color: Color) : IndicationNodeFactory {
    override fun create(interactionSource: InteractionSource): DelegatableNode = object : Modifier.Node(), DrawModifierNode {
        private var focused by mutableStateOf(false)

        override fun onAttach() {
            focused = false
            coroutineScope.launch {
                interactionSource.interactions.collect { interaction ->
                    when (interaction) {
                        is FocusInteraction.Focus -> focused = true
                        is FocusInteraction.Unfocus -> focused = false
                    }
                }
            }
        }

        override fun ContentDrawScope.draw() {
            drawContent()
            if (focused) drawRect(color, style = Stroke(width = 2.dp.toPx()))
        }
    }
}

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
    val base = if (small) LocalSkin.current.type.secondary else LocalSkin.current.type.body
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
        hovered && enabled && LocalIndication.current !is FocusOnlyIndication -> skin.hover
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
internal fun <T> SegmentedTabs(
    options: List<Pair<T, String>>,
    selected: T,
    modifier: Modifier = Modifier,
    onSelect: (T) -> Unit
) {
    val skin = LocalSkin.current
    val colors = SaltTheme.colors
    val outerShape = RoundedCornerShape(8.dp)
    val itemShape = RoundedCornerShape(5.dp)
    Row(
        modifier
            .fillMaxWidth()
            .height(with(LocalDensity.current) { maxOf(34.dp, skin.type.control.lineHeight.toDp() + 14.dp) })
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

/** Fit the widest tile, then balance the rows without stretching the last few tiles. */
@Composable
internal fun presetColumns(
    width: Dp,
    gap: Dp,
    labels: List<String>,
    subtitles: List<String> = emptyList()
): Int {
    val measurer = rememberTextMeasurer()
    val type = LocalSkin.current.type
    val density = LocalDensity.current
    val minimum = remember(labels, subtitles, type, measurer, density) {
        with(density) {
            fun textWidth(text: String, style: TextStyle): Dp =
                measurer.measure(text, style, softWrap = false, maxLines = 1).size.width.toDp()

            val widest = labels.indices.maxOf { index ->
                if (subtitles.isEmpty()) {
                    textWidth(labels[index], type.trackTitle)
                } else {
                    // Leave equal space on both sides so the badge never shifts the title.
                    val side = if (index == 0) textWidth("推荐", type.badge) + 13.dp else 0.dp
                    maxOf(textWidth(labels[index], type.sectionTitle) + side * 2, textWidth(subtitles[index], type.secondary))
                }
            }
            widest + 16.dp
        }
    }
    val capacity = ((width + gap) / (minimum + gap)).toInt().coerceIn(1, labels.size)
    val rows = (labels.size + capacity - 1) / capacity
    return (labels.size + rows - 1) / rows
}

@Composable
internal fun EqualPresetTile(
    text: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    recommended: Boolean = false,
    enabled: Boolean = true,
    click: () -> Unit
) {
    val skin = LocalSkin.current
    val colors = SaltTheme.colors
    val isDark = SaltTheme.configs.isDarkTheme
    var hovered by remember { mutableStateOf(false) }
    val bg = when {
        selected -> colors.highlight.copy(alpha = if (isDark) 0.24f else 0.13f)
        hovered && enabled && LocalIndication.current !is FocusOnlyIndication -> skin.hover
        else -> colors.background
    }
    val border = if (selected) BorderStroke(1.dp, SolidColor(colors.highlight.copy(alpha = 0.50f))) else null
    val textCol = when {
        !enabled -> colors.subText
        selected -> colors.highlight
        else -> colors.text
    }
    val type = skin.type
    val titleStyle = when {
        subtitle != null -> type.sectionTitle
        selected -> type.trackTitle
        else -> type.control
    }.copy(color = textCol)
    val tileHeight = with(LocalDensity.current) {
        if (subtitle == null) maxOf(34.dp, titleStyle.lineHeight.toDp() + 12.dp)
        else maxOf(54.dp, titleStyle.lineHeight.toDp() + type.secondary.lineHeight.toDp() + 14.dp)
    }
    BasicButton(
        onClick = click,
        enabled = enabled,
        modifier = modifier
            .height(tileHeight)
            .semantics { this.selected = selected }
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
        if (subtitle == null) {
            BasicText(text, style = titleStyle, maxLines = 1, overflow = TextOverflow.Ellipsis)
        } else {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(2.dp)) {
                if (recommended) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.weight(1f).padding(end = 5.dp), contentAlignment = Alignment.CenterEnd) {
                            BasicText("推荐", maxLines = 1,
                                modifier = Modifier.background(colors.subBackground, RoundedCornerShape(4.dp))
                                    .padding(horizontal = 4.dp, vertical = 1.dp),
                                style = type.badge.copy(color = colors.highlight))
                        }
                        BasicText(text, style = titleStyle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Spacer(Modifier.weight(1f))
                    }
                } else {
                    BasicText(text, style = titleStyle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                BasicText(subtitle, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = type.secondary.copy(color = if (selected) textCol else colors.subText))
            }
        }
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
            .heightIn(min = 36.dp)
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
    track: MediaItem,
    covers: PlaylistCoverStore,
    modifier: Modifier = Modifier,
    detail: String = track.artist,
    trailingDetail: (@Composable () -> Unit)? = null
) {
    val skin = LocalSkin.current
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        PlaylistCover(track.id, covers, playlistCoverSize)
        Column(Modifier.weight(1f)) {
            BasicText(track.title, style = skin.type.trackTitle.copy(color = skin.text),
                maxLines = if (trailingDetail == null) 2 else 1, overflow = TextOverflow.Ellipsis)
            if (detail.isNotBlank() || trailingDetail != null) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    BasicText(detail, Modifier.weight(1f), style = skin.type.secondary.copy(color = skin.muted),
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    trailingDetail?.invoke()
                }
            }
        }
    }
}

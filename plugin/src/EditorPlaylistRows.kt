@file:OptIn(
    androidx.compose.runtime.InternalComposeApi::class,
    androidx.compose.ui.ExperimentalComposeUiApi::class,
    com.moriafly.salt.ui.UnstableSaltUiApi::class,
    com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class
)
package automix

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint.MediaItem
import kotlinx.coroutines.*
import kotlin.math.*

@Composable
internal fun RowScope.PlaylistTrackRowContent(
    track: MediaItem,
    rowNumber: Int,
    isCurrent: Boolean,
    isA: Boolean,
    isB: Boolean,
    emphasizeIndex: Boolean,
    covers: PlaylistCoverStore,
    metadata: TrackAnalysisMetadata?,
    palette: StagePalette,
    canReorder: Boolean,
    handleEnabled: Boolean,
    handleEmphasized: Boolean,
    showQueueNext: Boolean = false,
    queueNextLabel: String = "添加到下一首",
    onQueueNext: (() -> Unit)? = null
) {
    val skin = LocalSkin.current
    Row(
        Modifier.weight(1f),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(Modifier.width(26.dp), contentAlignment = Alignment.Center) {
            if (isCurrent) {
                Box(
                    Modifier
                        .clip(RoundedCornerShape(4.dp))
                        .background(skin.accent.copy(alpha = if (skin.isDark) 0.24f else 0.14f))
                        .padding(horizontal = 3.dp, vertical = 1.dp)
                ) {
                    BasicText(
                        "当前",
                        style = skin.sub.copy(color = skin.accent, fontSize = 9.sp, fontWeight = FontWeight.SemiBold)
                    )
                }
            } else if (showQueueNext && onQueueNext != null) {
                MaterialSymbolButton(
                    symbol = MaterialSymbol.PlaylistAdd,
                    enabled = true,
                    buttonSize = 24.dp,
                    iconSize = 18.dp,
                    tint = if (isA || isB) skin.accent else skin.text,
                    contentDesc = queueNextLabel,
                    onClick = onQueueNext
                )
            } else {
                BasicText(
                    "$rowNumber",
                    style = skin.sub.copy(
                        color = if (isA || isB) skin.text else skin.muted,
                        fontSize = 11.sp,
                        fontWeight = if (emphasizeIndex) FontWeight.SemiBold else FontWeight.Normal
                    )
                )
            }
        }
        PlaylistCover(track.id, covers, playlistCoverSize)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            BasicText(
                track.title,
                style = skin.sub.copy(
                    color = if (isCurrent) skin.accent else skin.text,
                    fontWeight = FontWeight.Medium
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
                if (isA) {
                    val badgeVol = if (skin.isDark) palette.curveVol else Color(0xFF0284C7)
                    Box(
                        Modifier
                            .clip(RoundedCornerShape(3.dp))
                            .background(badgeVol.copy(alpha = if (skin.isDark) 0.24f else 0.14f))
                            .padding(horizontal = 4.dp, vertical = 1.dp)
                    ) {
                        BasicText("A", style = skin.sub.copy(color = badgeVol, fontSize = 9.sp, fontWeight = FontWeight.SemiBold))
                    }
                }
                if (isB) {
                    val badgeFilter = if (skin.isDark) palette.curveFilter else Color(0xFF9333EA)
                    Box(
                        Modifier
                            .clip(RoundedCornerShape(3.dp))
                            .background(badgeFilter.copy(alpha = if (skin.isDark) 0.24f else 0.14f))
                            .padding(horizontal = 4.dp, vertical = 1.dp)
                    ) {
                        BasicText("B", style = skin.sub.copy(color = badgeFilter, fontSize = 9.sp, fontWeight = FontWeight.SemiBold))
                    }
                }
                BasicText(
                    track.artist,
                    modifier = Modifier.weight(1f, fill = false),
                    style = skin.sub.copy(color = skin.muted, fontSize = 11.sp),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        PlaylistTrackDetails(track.duration, metadata)
    }
    if (canReorder) {
        Box(
            Modifier.size(playlistHandleWidth, playlistHandleHeight)
                .semantics { contentDescription = "拖动调整歌曲位置" },
            contentAlignment = Alignment.CenterEnd
        ) {
            Canvas(Modifier.padding(end = 2.dp).size(12.dp, 10.dp)) {
                val color = skin.muted.copy(alpha = when {
                    !handleEnabled -> 0.34f
                    handleEmphasized -> 0.88f
                    else -> 0.58f
                })
                val stroke = 1.3.dp.toPx()
                for (index in 1..3) {
                    val y = size.height * index / 4f
                    drawLine(color, Offset(stroke / 2, y), Offset(size.width - stroke / 2, y), stroke, StrokeCap.Round)
                }
            }
        }
    }
}

@Composable
private fun PlaylistTrackDetails(duration: Long, metadata: TrackAnalysisMetadata?) {
    val skin = LocalSkin.current
    Column(
        Modifier.width(78.dp),
        horizontalAlignment = Alignment.End,
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        Box(Modifier.height(16.dp), contentAlignment = Alignment.CenterEnd) {
            metadata?.bpmLabel?.let { bpm ->
                BasicText(bpm, style = skin.sub.copy(color = skin.text, fontSize = 11.sp, fontWeight = FontWeight.Medium))
            }
        }
        Row(
            Modifier.height(18.dp),
            horizontalArrangement = Arrangement.spacedBy(5.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            metadata?.camelot?.let { code ->
                val shape = RoundedCornerShape(4.dp)
                BasicText(
                    code,
                    modifier = Modifier.clip(shape).background(skin.accent.copy(alpha = 0.15f))
                        .border(0.5.dp, skin.accent.copy(alpha = 0.25f), shape).padding(horizontal = 4.dp, vertical = 1.dp),
                    style = skin.sub.copy(color = skin.accent, fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
                )
            }
            BasicText(fmtClock(duration / 1000.0), style = skin.sub.copy(color = skin.muted, fontSize = 11.sp))
        }
    }
}

@Composable
internal fun SavedTransitionRow(
    itemA: MediaItem,
    itemB: MediaItem,
    plan: Plan?,
    selected: Boolean,
    covers: PlaylistCoverStore,
    onSelect: () -> Unit
) {
    val skin = LocalSkin.current
    val shape = RoundedCornerShape(10.dp)
    var hovered by remember(itemA.id, itemB.id) { mutableStateOf(false) }
    val background = when {
        selected -> skin.accent.copy(alpha = if (skin.isDark) 0.22f else 0.10f).compositeOver(skin.surface)
        hovered -> if (skin.pageBackground.alpha < 1f) skin.hover else skin.hover.copy(alpha = 0.45f).compositeOver(skin.surface)
        else -> skin.surface
    }
    val border = if (selected) skin.accent.copy(alpha = 0.55f) else skin.line
    Row(
        Modifier.fillMaxWidth().clip(shape)
            .onPointerEvent(PointerEventType.Enter) { hovered = true }
            .onPointerEvent(PointerEventType.Exit) { hovered = false }
            .background(background)
            .border(1.dp, border, shape)
            .clickable(role = Role.RadioButton, onClick = onSelect)
            .semantics { this[SemanticsProperties.Selected] = selected }
            .padding(horizontal = 10.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(9.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            for (track in listOf(itemA, itemB)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                    PlaylistCover(track.id, covers, 24.dp)
                    BasicText(
                        track.title,
                        style = skin.sub.copy(color = skin.text, fontWeight = FontWeight.Medium),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
        if (plan != null) {
            Column(
                Modifier.widthIn(max = 88.dp),
                horizontalAlignment = Alignment.End,
                verticalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                BasicText(
                    planName(plan),
                    style = skin.sub.copy(color = if (selected) skin.accent else skin.text, fontSize = 11.sp),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (plan.hasOverlap) {
                    BasicText("${plan.bars} 小节", style = skin.sub.copy(color = skin.muted, fontSize = 11.sp), maxLines = 1)
                }
            }
        }
    }
}

private fun fmtClock(sec: Double): String {
    val total = max(0, sec.roundToInt())
    return "%d:%02d".format(java.util.Locale.ROOT, total / 60, total % 60)
}

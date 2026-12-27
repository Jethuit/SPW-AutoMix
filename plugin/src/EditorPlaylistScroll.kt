@file:OptIn(
    androidx.compose.runtime.InternalComposeApi::class,
    androidx.compose.ui.ExperimentalComposeUiApi::class,
    com.moriafly.salt.ui.UnstableSaltUiApi::class,
    com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class
)
package automix

import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint.MediaItem
import kotlinx.coroutines.*
import kotlin.math.*

internal val playlistCoverSize = 38.dp

internal data class PlaylistMetrics(val trackHeight: Dp, val transitionHeight: Dp, val indexWidth: Dp)

// Layout and drag hit testing must use exactly the same row sizes.
@Composable
internal fun playlistMetrics(): PlaylistMetrics {
    val type = LocalSkin.current.type
    val density = LocalDensity.current
    return remember(type, density) {
        with(density) {
            PlaylistMetrics(
                trackHeight = maxOf(56.dp, type.trackTitle.lineHeight.toDp() + type.secondary.lineHeight.toDp() + 18.dp),
                transitionHeight = maxOf(28.dp, type.secondary.lineHeight.toDp() + 8.dp),
                indexWidth = maxOf(30.dp, type.badge.fontSize.toDp() * 2 + 8.dp)
            )
        }
    }
}

private val playlistStartPadding = 10.dp
private val playlistScrollbarInset = 8.dp
private val playlistScrollbarWidth = 7.dp
internal val playlistEndPadding = playlistScrollbarInset + playlistScrollbarWidth + 6.dp
internal val playlistRowPadding = 8.dp
internal val playlistHandleWidth = 32.dp
internal val playlistHandleHeight = 44.dp
internal val playlistLocateButtonSize = 34.dp
internal val playlistLocateBottomInset = 12.dp

internal class PlaylistReorder(
    val tracks: List<MediaItem>,
    val keys: List<String>,
    val shuffled: Boolean = false,
    val move: (Int, Int, onRejected: () -> Unit) -> Unit
)

internal class PlaylistDragOrigin(val key: String, val index: Int, val track: MediaItem, val y: Float, val grab: Float)

internal data class PlaylistDragPosition(val origin: PlaylistDragOrigin, val y: Float, val scrolled: Float = 0f) {
    fun offset(stride: Float, count: Int): Float =
        (y - origin.y + scrolled).coerceIn(-origin.index * stride, (count - 1 - origin.index) * stride)

    fun target(stride: Float, count: Int): Int = origin.index + (offset(stride, count) / stride).roundToInt()
}

internal class PlaylistDrop(
    val position: PlaylistDragPosition,
    val previousKeys: List<String>,
    val expectedKeys: List<String>,
    val settleOffset: Float
)

internal class PlaylistRowDrag {
    var position by mutableStateOf<PlaylistDragPosition?>(null)
    var drop by mutableStateOf<PlaylistDrop?>(null)

    fun displayPosition(keys: List<String>): PlaylistDragPosition? =
        position ?: drop?.takeIf { it.previousKeys == keys }?.position
}

internal fun playlistRowKey(id: String) = "track:$id"

internal fun playlistDragViewportHeight(viewportHeight: Int, playerBarHeight: Int): Int =
    (viewportHeight - playerBarHeight).coerceAtLeast(0)

internal fun playlistDragScrollVelocity(y: Float, height: Float, edge: Float, maxSpeed: Float): Float {
    val zone = minOf(edge, height / 3f)
    if (zone <= 0f) return 0f
    val up = ((zone - y) / zone).coerceIn(0f, 1f)
    val down = ((y - (height - zone)) / zone).coerceIn(0f, 1f)
    return maxSpeed * (down * down - up * up)
}

@Composable
internal fun PlaylistScrollArea(
    state: LazyListState,
    modifier: Modifier,
    drag: PlaylistRowDrag,
    reorder: PlaylistReorder?,
    rowKeys: List<String>,
    dragRowBackground: (PlaylistDragPosition) -> Color,
    dragRowContent: @Composable RowScope.(PlaylistDragPosition) -> Unit,
    content: LazyListScope.() -> Unit
) {
    val skin = LocalSkin.current
    val density = LocalDensity.current
    val metrics = playlistMetrics()
    val playerBarHeight = with(density) { playerBarInset.roundToPx() }
    val layoutDirection = LocalLayoutDirection.current
    val currentReorder by rememberUpdatedState(reorder)
    val origin = drag.position?.origin
    val pendingDrop = drag.drop
    LaunchedEffect(pendingDrop, rowKeys) {
        if (pendingDrop != null && rowKeys != pendingDrop.previousKeys) {
            // Let the newly positioned row consume its settle offset even when other rows are lazy.
            withFrameNanos { }
            if (drag.drop === pendingDrop) drag.drop = null
        }
    }
    LaunchedEffect(state, origin, density) {
        if (origin == null) return@LaunchedEffect
        val edge = with(density) { 56.dp.toPx() }
        val maxSpeed = with(density) { 720.dp.toPx() }
        var previous = withFrameNanos { it }
        while (drag.position?.origin === origin) {
            val now = withFrameNanos { it }
            val seconds = ((now - previous) / 1_000_000_000f).coerceIn(0f, 0.04f)
            previous = now
            val position = drag.position?.takeIf { it.origin === origin } ?: break
            val height = playlistDragViewportHeight(state.layoutInfo.viewportSize.height, playerBarHeight)
            val speed = playlistDragScrollVelocity(position.y, height.toFloat(), edge, maxSpeed)
            if ((speed < 0f && state.canScrollBackward) || (speed > 0f && state.canScrollForward)) {
                var consumed = 0f
                state.scroll { consumed = scrollBy(speed * seconds) }
                drag.position?.takeIf { it.origin === origin }?.let {
                    drag.position = it.copy(scrolled = it.scrolled + consumed)
                }
            }
        }
    }
    Box(modifier.clipToBounds().pointerInput(state, reorder?.keys, reorder?.shuffled, layoutDirection, playerBarHeight, metrics) {
        val stride = (metrics.trackHeight.roundToPx() + metrics.transitionHeight.roundToPx()).toFloat()
        val rowHeight = metrics.trackHeight.roundToPx().toFloat()
        val rowEndInset = playlistEndPadding.roundToPx().toFloat()
        val handleRange = rowEndInset..(rowEndInset + playlistRowPadding.roundToPx() + playlistHandleWidth.roundToPx())
        val handleHalfHeight = playlistHandleHeight.roundToPx() / 2f
        awaitPointerEventScope {
            while (true) {
                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                val source = currentReorder?.takeIf { it.keys.size > 1 } ?: continue
                val distanceFromEnd = if (layoutDirection == LayoutDirection.Ltr) size.width - down.position.x else down.position.x
                val height = playlistDragViewportHeight(size.height, playerBarHeight)
                if (drag.drop != null || down.isConsumed || distanceFromEnd !in handleRange ||
                    down.position.y !in 0f..height.toFloat() ||
                    (down.type == PointerType.Mouse && !currentEvent.buttons.isPrimaryPressed)) continue
                val layout = state.layoutInfo
                val item = layout.visibleItemsInfo.firstOrNull {
                    val center = it.offset - layout.viewportStartOffset + rowHeight / 2f
                    (it.key as? String)?.startsWith("track:") == true && abs(down.position.y - center) <= handleHalfHeight
                } ?: continue
                val rowKey = (item.key as String).removePrefix("track:")
                val index = source.keys.indexOf(rowKey)
                val track = source.tracks.getOrNull(index) ?: continue
                val grab = down.position.y - (item.offset - layout.viewportStartOffset)
                val picked = PlaylistDragOrigin(rowKey, index, track, down.position.y, grab)
                down.consume()

                // The viewport owns the gesture because the original lazy row can leave composition.
                try {
                    while (true) {
                        val change = awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull { it.id == down.id } ?: break
                        if (change.isConsumed) break
                        change.consume()
                        val height = playlistDragViewportHeight(size.height, playerBarHeight)
                        val y = change.position.y.coerceIn(0f, height.toFloat())
                        if (!change.pressed || (down.type == PointerType.Mouse && !currentEvent.buttons.isPrimaryPressed)) {
                            val released = drag.position?.takeIf { it.origin === picked }?.copy(y = y) ?: break
                            val target = released.target(stride, source.keys.size)
                            drag.position = null
                            val latest = currentReorder?.takeIf { it.keys == source.keys && it.shuffled == source.shuffled }
                            if (latest != null && target != index) {
                                val expected = source.keys.toMutableList().apply { add(target, removeAt(index)) }
                                val drop = PlaylistDrop(released, source.keys, expected,
                                    released.offset(stride, source.keys.size) - (target - index) * stride)
                                drag.drop = drop
                                latest.move(index, target) { if (drag.drop === drop) drag.drop = null }
                            }
                            break
                        }
                        val active = drag.position
                        if (active?.origin === picked) {
                            drag.position = active.copy(y = y)
                        } else if (abs(y - down.position.y) >= viewConfiguration.touchSlop) {
                            drag.position = PlaylistDragPosition(picked, y)
                        }
                    }
                } finally {
                    if (drag.position?.origin === picked) drag.position = null
                }
            }
        }
    }) {
        LazyColumn(
            Modifier.fillMaxSize(),
            state = state,
            contentPadding = PaddingValues(
                start = playlistStartPadding,
                end = playlistEndPadding,
                top = 8.dp,
                bottom = playerBarInset + playlistLocateButtonSize + playlistLocateBottomInset + 8.dp
            ),
            content = content
        )
        if (state.canScrollForward || state.canScrollBackward) {
            VerticalScrollbar(
                adapter = rememberScrollbarAdapter(state),
                modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight()
                    .padding(top = 4.dp, end = playlistScrollbarInset, bottom = playerBarInset + 4.dp)
                    .semantics { contentDescription = "播放列表滚动条" },
                style = ScrollbarStyle(
                    minimalHeight = 24.dp,
                    thickness = playlistScrollbarWidth,
                    shape = RoundedCornerShape(4.dp),
                    hoverDurationMillis = 150,
                    unhoverColor = skin.muted.copy(alpha = 0.52f),
                    hoverColor = skin.text.copy(alpha = 0.72f)
                )
            )
        }
        drag.displayPosition(rowKeys)?.let { position ->
            val shape = RoundedCornerShape(10.dp)
            val fill = dragRowBackground(position).compositeOver(skin.popupBackground())
            Row(
                Modifier.fillMaxWidth().offset {
                    val height = playlistDragViewportHeight(state.layoutInfo.viewportSize.height, playerBarHeight)
                    val bottom = (height - metrics.trackHeight.roundToPx()).coerceAtLeast(0)
                    IntOffset(0, (position.y - position.origin.grab).roundToInt().coerceIn(0, bottom))
                }.padding(start = playlistStartPadding, end = playlistEndPadding).height(metrics.trackHeight)
                    .graphicsLayer {
                        shadowElevation = 8.dp.toPx()
                        this.shape = shape
                        clip = true
                    }.background(fill).border(1.dp, skin.accent, shape)
                    .padding(horizontal = playlistRowPadding, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                dragRowContent(position)
            }
        }
    }
}

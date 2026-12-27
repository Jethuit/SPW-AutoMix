package automix

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.layout.LayoutModifier
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.unit.Constraints
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

private const val RefreshMillis = 180

// Graphics layers belong to one pair and can only fade between its own plans.
@Composable
internal fun rememberDeckRefresh(): DeckRefresh {
    val overview = rememberWaveLayers()
    val detail = rememberWaveLayers()
    val scope = rememberCoroutineScope()
    return remember(overview, detail, scope) { DeckRefresh(overview, detail, scope) }
}

// Animate the panel height while the current pair's results load.
private class PanelHeight(private val scope: CoroutineScope) : LayoutModifier {
    private var height: Animatable<Float, AnimationVector1D>? = null
    private var target = -1
    private var resize: Job? = null

    override fun MeasureScope.measure(measurable: Measurable, constraints: Constraints) =
        measurable.measure(constraints).let { child ->
            val current = height ?: Animatable(child.height.toFloat()).also {
                height = it
                target = child.height
            }
            if (target != child.height) {
                target = child.height
                resize?.cancel()
                val destination = child.height.toFloat()
                resize = scope.launch { current.animateTo(destination, tween(RefreshMillis)) }
            }
            val visible = current.value.roundToInt().coerceIn(constraints.minHeight, constraints.maxHeight)
            layout(child.width, visible) { child.placeRelative(0, 0) }
        }
}

@Composable
private fun rememberWaveLayers(): WaveLayers {
    val first = rememberGraphicsLayer()
    val second = rememberGraphicsLayer()
    return remember(first, second) { WaveLayers(first, second) }
}

internal class DeckRefresh(
    val overview: WaveLayers,
    val detail: WaveLayers,
    scope: CoroutineScope
) {
    private val panelHeight = PanelHeight(scope)

    @Composable
    fun Panel(content: @Composable () -> Unit) {
        SaltCard {
            Box(Modifier.fillMaxWidth().clipToBounds().then(panelHeight)) { content() }
        }
    }

    fun clear() {
        overview.clear()
        detail.clear()
    }

    @Composable
    fun frame(baseline: Plan?, plan: Plan, automatic: Boolean): WaveFrame {
        val entering = LocalAutoMixPageEntering.current
        val closing = LocalAutoMixPageClosing.current
        // A drag, a hover preview and the playback clock must never restart the fade.
        val frame = remember(baseline) {
            val previous = detail.frame
            val changed = previous != null && automatic && previous.plan != plan
            WaveFrame(plan, changed && !entering && !closing)
        }
        LaunchedEffect(frame, plan != frame.plan) {
            if (plan != frame.plan) frame.progress.snapTo(1f)
            else if (frame.progress.value < 1f) frame.progress.animateTo(1f, tween(RefreshMillis))
        }
        return frame
    }
}

internal class WaveFrame(val plan: Plan, animate: Boolean) {
    val progress = Animatable(if (animate) 0f else 1f)
}

internal class WaveLayers(private var active: GraphicsLayer, private var previous: GraphicsLayer) {
    private var startingAlpha = 1f
    var frame: WaveFrame? = null
        private set

    fun clear() {
        frame = null
    }

    fun display(next: WaveFrame): Modifier = Modifier.drawWithContent {
        if (frame !== next) {
            // A cached AI result can arrive a frame after the local plan. Keep the
            // dominant outgoing layer instead of flashing that intermediate plan.
            val replacingEarly = (frame?.progress?.value ?: 1f) < 0.5f && next.progress.value < 1f
            if (!replacingEarly) {
                val swap = previous
                previous = active
                startingAlpha = previous.alpha
                active = swap
            }
            active.alpha = 1f
            frame = next
        }
        active.record { this@drawWithContent.drawContent() }
        drawLayer(active)
        val remaining = 1f - next.progress.value
        if (remaining > 0f && previous.size == active.size) {
            previous.alpha = startingAlpha * remaining
            drawLayer(previous)
        }
    }
}

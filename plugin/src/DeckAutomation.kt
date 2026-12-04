package automix

import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import kotlin.math.pow

internal fun DrawScope.drawDeckAutomation(
    idx: Int,
    plan: Plan,
    curveWindow: TransitionWindow?,
    gainKnots: List<Triple<Double, Double, Double>>,
    emphasizedParameter: TransitionParameter?,
    palette: StagePalette
) {
    val w = size.width
    val h = size.height
    val mixL = 0.12f * w
    val mixW = 0.76f * w

    fun opacity(parameter: TransitionParameter): Float =
        if (emphasizedParameter == null || emphasizedParameter == parameter) 1f else 0.22f

    fun plotCurve(parameter: TransitionParameter, color: Color, points: List<Pair<Double, Double>>) {
        if (points.isEmpty()) return
        val alpha = opacity(parameter)
        val width = (if (emphasizedParameter == parameter) 2.5.dp else 1.8.dp).toPx() + 2f
        val curveStroke = Stroke(width, cap = StrokeCap.Round, join = StrokeJoin.Round)
        val path = Path()
        points.forEachIndexed { index, (progress, v) ->
            val pt = Offset(mixL + mixW * progress.toFloat(), h * (0.91f - 0.82f * v.toFloat()))
            if (index == 0) path.moveTo(pt.x, pt.y) else path.lineTo(pt.x, pt.y)
        }
        drawPath(path, color.copy(alpha = color.alpha * alpha), style = curveStroke)
    }

    val flat = listOf(0.0 to 0.50, 1.0 to 0.50)
    if (curveWindow != null) {
        val gains = gainKnots.map { (progress, a, b) -> progress to if (idx == 0) a else b }
        plotCurve(TransitionParameter.VOLUME, palette.curveVol, gains)
        if (plan.eq != "none") {
            val bands = if (plan.previewOnlyEq) EqBand.entries.asReversed() else listOf(EqBand.Low)
            for (band in bands) {
                val color = when (band) {
                    EqBand.Low -> palette.curveEq
                    EqBand.Mid -> palette.curveEq.copy(alpha = 0.72f)
                    EqBand.High -> palette.curveEq.copy(alpha = 0.48f)
                }
                val knots = curveWindow.eqKnots(plan, idx, band)
                plotCurve(TransitionParameter.EQ, color, knots.map { (progress, db) ->
                    progress to (0.08 + 0.42 * 10.0.pow(db / 20.0))
                })
            }
        } else if (emphasizedParameter == TransitionParameter.EQ) {
            plotCurve(TransitionParameter.EQ, palette.curveEq, flat)
        }
        val sweep = plan.filterSweep(idx)
        if (sweep != null) {
            val direction = if (sweep.lowPass) -0.40 else 0.40
            plotCurve(TransitionParameter.FILTER, palette.curveFilter, curveWindow.filterKnots(plan, idx).map { (progress, hz) ->
                progress to (0.50 + direction * sweep.strengthAt(hz))
            })
        } else if (emphasizedParameter == TransitionParameter.FILTER) {
            plotCurve(TransitionParameter.FILTER, palette.curveFilter, flat)
        }
        if (idx == 0 && (plan.effect != TransitionEffect.None || emphasizedParameter == TransitionParameter.EFFECT)) {
            val wet = curveWindow.effectKnots(plan.effect)
            val scale = if (plan.effect.reverb) 0.4 else 1.0
            plotCurve(TransitionParameter.EFFECT, palette.curveEffect, wet.map { (progress, level) ->
                progress to (0.10 + scale * level)
            })
        }
    }

    if (usesMovableSwap(plan)) {
        val displaySwap = plan.swap.coerceIn(swapRange())
        val sx = mixL + mixW * displaySwap.toFloat()
        val handleAlpha = opacity(
            if (plan.eq != "none") TransitionParameter.EQ
            else if (plan.filter != "none") TransitionParameter.FILTER
            else TransitionParameter.VOLUME
        )
        drawLine(palette.curveEq.copy(alpha = 0.65f * handleAlpha), Offset(sx, 0f), Offset(sx, h), 1.2.dp.toPx())
        val hw = 12.dp.toPx()
        val hh = 5.dp.toPx()
        drawRoundRect(
            palette.curveEq.copy(alpha = handleAlpha),
            topLeft = Offset(sx - hw / 2f, if (idx == 0) 2.dp.toPx() else h - hh - 2.dp.toPx()),
            size = Size(hw, hh),
            cornerRadius = CornerRadius(4.dp.toPx(), 4.dp.toPx())
        )
    }
}

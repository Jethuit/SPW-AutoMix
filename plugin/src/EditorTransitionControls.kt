@file:OptIn(
    androidx.compose.runtime.InternalComposeApi::class,
    androidx.compose.ui.ExperimentalComposeUiApi::class,
    com.moriafly.salt.ui.UnstableSaltUiApi::class,
    com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class
)
package automix

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.moriafly.salt.ui.SaltTheme
import kotlinx.coroutines.*
import kotlin.math.*

private val transitionLengths = linkedMapOf(
    1 to "1 小节",
    2 to "2 小节",
    4 to "4 小节",
    8 to "8 小节",
    12 to "12 小节",
    16 to "16 小节"
)

@Composable
internal fun TransitionControls(
    p: Plan,
    autoPlan: Plan?,
    isCustom: Boolean,
    isAutoSelected: Boolean,
    activePresetId: String?,
    reasons: List<String>,
    showReasons: Boolean,
    lengthA: Long,
    lengthB: Long,
    liveHighPass: Boolean,
    liveThreeBand: Boolean,
    liveReverb: Boolean,
    palette: StagePalette,
    currentOpenParameter: () -> TransitionParameter?,
    onOpenParameter: (TransitionParameter?) -> Unit,
    onHoverPlan: (Plan?) -> Unit,
    onToggleReasons: () -> Unit,
    onAdjust: (Plan, TransitionSelection?) -> Unit
) {
    val skin = LocalSkin.current
    fun adjust(plan: Plan, selection: TransitionSelection? = null) = onAdjust(plan, selection)

    @Composable
    fun <T : Any> PlanParameterMenu(
        parameter: TransitionParameter,
        color: Color,
        selected: T,
        options: Map<T, String>,
        modifier: Modifier,
        selectedLabel: String = options[selected].orEmpty(),
        withValue: (T) -> Plan
    ) {
        ParameterMenu(
            parameter = parameter,
            color = color,
            selected = selected,
            options = options,
            openParameter = if (LocalAutoMixPageClosing.current) null else currentOpenParameter(),
            onOpenChange = onOpenParameter,
            modifier = modifier,
            selectedLabel = selectedLabel,
            onHover = { option ->
                if (currentOpenParameter() == parameter) onHoverPlan(option?.let(withValue))
            },
            onSelect = { adjust(withValue(it)) }
        )
    }

    SaltCard {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            BasicText(
                "过渡预设",
                style = SaltTheme.textStyles.main.copy(color = skin.text, fontWeight = FontWeight.Medium)
            )
            if (reasons.isNotEmpty()) {
                Chip(if (showReasons) "收起依据" else "分析依据", selected = showReasons, compact = true, quiet = !showReasons) {
                    onToggleReasons()
                }
            }
        }

        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val entries = buildList {
                add(PresetAction("自定义", isCustom) {
                    onOpenParameter(null)
                    val next = when {
                        p.noMix -> p.copy(volume = "smooth", useHost = false)
                        p.useHost -> p.copy(useHost = false)
                        else -> p
                    }
                    adjust(next, selection = TransitionSelection(custom = true))
                })
                if (autoPlan != null) {
                    add(PresetAction("自动", isAutoSelected) {
                        onOpenParameter(null)
                        autoPlan?.let { adjust(it, TransitionSelection()) }
                    })
                }
                for (preset in Plan.presets) {
                    add(PresetAction(preset.label, activePresetId == preset.id) {
                        onOpenParameter(null)
                        adjust(preset.apply(p), TransitionSelection(presetId = preset.id))
                    })
                }
            }
            val spacing = 6.dp
            val density = LocalDensity.current
            val singleRowMinWidth = with(density) {
                val maxChars = entries.maxOfOrNull { it.label.length } ?: 2
                val tileMin = (maxChars * 12).sp.toDp() + 16.dp
                tileMin * entries.size + spacing * (entries.size - 1)
            }
            @Composable
            fun AlignedPresetRow(rowItems: List<PresetAction>, slots: Int) {
                if (slots % 3 == 0 && rowItems.size == slots) {
                    val perColumn = slots / 3
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(spacing)
                    ) {
                        for (col in 0 until 3) {
                            Row(
                                Modifier.weight(1f),
                                horizontalArrangement = Arrangement.spacedBy(spacing)
                            ) {
                                for (entry in rowItems.subList(col * perColumn, (col + 1) * perColumn)) {
                                    EqualPresetTile(
                                        entry.label,
                                        selected = entry.selected,
                                        modifier = Modifier.weight(1f),
                                        click = entry.onClick
                                    )
                                }
                            }
                        }
                    }
                } else {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(spacing)
                    ) {
                        for (entry in rowItems) {
                            EqualPresetTile(
                                entry.label,
                                selected = entry.selected,
                                modifier = Modifier.weight(1f),
                                click = entry.onClick
                            )
                        }
                        if (rowItems.size < slots) {
                            Spacer(Modifier.weight((slots - rowItems.size).toFloat()))
                        }
                    }
                }
            }

            if (maxWidth >= singleRowMinWidth) {
                AlignedPresetRow(entries, entries.size)
            } else {
                val firstRowCount = (entries.size + 1) / 2
                val rows = listOf(entries.take(firstRowCount), entries.drop(firstRowCount))
                Column(
                    Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(spacing)
                ) {
                    for (rowItems in rows) {
                        AlignedPresetRow(rowItems, firstRowCount)
                    }
                }
            }
        }

        if (!p.useHost && !p.noMix) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                PlanParameterMenu(
                    parameter = TransitionParameter.EFFECT,
                    color = skin.muted,
                    selected = p.effect,
                    options = TransitionEffect.options(liveReverb),
                    modifier = Modifier.weight(1f),
                    selectedLabel = p.effect.displayLabel(liveReverb)
                ) { p.copy(effect = it) }

                PlanParameterMenu(
                    parameter = TransitionParameter.LENGTH,
                    color = skin.accent,
                    selected = p.bars,
                    options = transitionLengths,
                    modifier = Modifier.weight(1f)
                ) { p.withBars(it, lengthA, lengthB) }

                SwitchTile(
                    barColor = palette.playhead,
                    title = "拍点磁吸",
                    checked = p.snap,
                    modifier = Modifier.weight(1f)
                ) {
                    adjust(p.copy(snap = !p.snap))
                }
            }

            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                PlanParameterMenu(
                    parameter = TransitionParameter.VOLUME,
                    color = palette.curveVol,
                    selected = p.volume,
                    options = Plan.volumes,
                    modifier = Modifier.weight(1f)
                ) { p.copy(volume = it) }

                PlanParameterMenu(
                    parameter = TransitionParameter.EQ,
                    color = palette.curveEq,
                    selected = p.eq,
                    options = Plan.eqOptions(liveThreeBand),
                    modifier = Modifier.weight(1f)
                ) { p.copy(eq = it, bass = it != "none") }

                PlanParameterMenu(
                    parameter = TransitionParameter.FILTER,
                    color = palette.curveFilter,
                    selected = p.filter,
                    options = Plan.filterOptions(liveHighPass),
                    modifier = Modifier.weight(1f)
                ) { p.copy(filter = it) }
            }
            if (p.hasPreviewOnlyEffects(liveHighPass, liveThreeBand, liveReverb)) {
                val info = if (!liveReverb && p.effect.reverb) "混响仅在编辑器试听时生效。"
                    else "标有「仅试听」的效果在编辑器试听时播放。"
                Label(info, small = true)
            }
        }

        if (showReasons && reasons.isNotEmpty()) {
            SaltDivider()
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                for (r in reasons) Label("· $r", small = true)
            }
        }
    }
}

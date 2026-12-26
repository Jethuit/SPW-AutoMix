@file:OptIn(
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class,
    com.moriafly.salt.ui.UnstableSaltUiApi::class
)
package automix

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.moriafly.salt.ui.SaltTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

private const val SECTION_NOTICE = "按需向 Google 发送最多 4 段音频，每段最多 28 秒，可能消耗额度。"
private const val JOINT_NOTICE = "AI 按需上传音频至 Google，最多 4 次请求（每次 ≤2 段，每段 ≤28 秒），可能消耗额度。"

@Composable
internal fun FusionPanel(
    worker: Worker, pair: PairSnapshotKey, lengthA: Long, lengthB: Long,
    candidates: List<FusionCandidate>, current: Plan, enabled: Boolean,
    result: GeminiResult?, onResult: (GeminiResult) -> Unit,
    generated: GeneratedTransitions?, onGenerated: (GeneratedTransitions) -> Unit, gains: PreviewGains,
    onPinPair: () -> Unit, onSelect: (Plan) -> Unit, onListen: (Plan) -> Unit
) {
    val scope = rememberCoroutineScope()
    var task by remember { mutableStateOf<Job?>(null) }
    val busy = task != null
    var progress by remember { mutableStateOf("") }
    var advanced by remember { mutableStateOf(false) }
    var enteringKey by remember { mutableStateOf(false) }
    var generating by remember { mutableStateOf(false) }
    var joint by remember { mutableStateOf(false) }
    var password by remember { mutableStateOf("") }
    var message by remember { mutableStateOf<String?>(null) }
    var showLogs by remember { mutableStateOf(false) }
    val latestPlan by rememberUpdatedState(current)
    val canApply by rememberUpdatedState(enabled)
    val select by rememberUpdatedState(onSelect)
    val latestGains by rememberUpdatedState(gains)

    fun find(structure: Boolean, key: String? = null, together: Boolean = false) {
        if (task != null || !enabled) return
        onPinPair()
        generating = structure
        joint = together
        progress = if (structure) "正在准备乐段…" else "正在判断切点…"
        password = ""
        enteringKey = false
        message = null
        showLogs = false
        task = scope.launch {
            try {
                if (structure) {
                    val options = worker.generateTransitions(pair.pathA, pair.pathB, lengthA, lengthB, key, gains, together) { progress = it }
                    when {
                        options == null -> enteringKey = true
                        latestGains != gains -> message = "音量平衡已变化，请重新生成方案。"
                        else -> {
                            onGenerated(options)
                            advanced = false
                        }
                    }
                    return@launch
                }
                val answer = worker.findCues(
                    pair.pathA, pair.pathB, lengthA, lengthB, key, refresh = result != null
                )
                if (answer == null) {
                    enteringKey = true
                    return@launch
                }
                onResult(answer)
                if (answer.clear) {
                    if (canApply && latestPlan == current) select(answer.plan)
                    else message = "已保留你的编辑，可点「Gemini」切换。"
                }
            } catch (e: CancellationException) {
                message = "已取消。已发出的请求仍可能消耗额度。"
                throw e
            } catch (e: GeminiFailure) {
                message = e.message
                showLogs = true
            } catch (e: Exception) {
                AutoMixLog.failure("AI 编辑器生成转场", e)
                message = "无法生成转场，请查看诊断日志。"
                showLogs = true
            } finally {
                task = null
            }
        }
    }

    SaltCard {
        if (busy) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Label(progress)
                Chip("取消分析", compact = true) { task?.cancel() }
            }
            Label("已发出的请求可能消耗额度。", small = true)
            return@SaltCard
        }
        if (!enteringKey) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val hasOptions = !generated?.candidates.isNullOrEmpty()
                Chip(if (hasOptions) "重新生成" else "AI 生成转场",
                    primary = !hasOptions, compact = true, enabled = enabled) {
                    find(structure = true, together = true)
                }
                Chip("更多方式", compact = true, selected = advanced) { advanced = !advanced }
                Box(Modifier.weight(1f)) { Label(JOINT_NOTICE, small = true) }
            }
            if (advanced) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (candidate in candidates) {
                        Chip(candidate.buttonLabel, selected = candidate.plan == current, compact = true, enabled = enabled) {
                            select(candidate.plan)
                        }
                    }
                    Chip(if (result != null) "重新找切点" else "AI 找切点", compact = true, enabled = enabled) {
                        find(structure = false)
                    }
                    Chip("AI 生成方案", compact = true, enabled = enabled) { find(structure = true) }
                    if (result != null) {
                        Chip("Gemini · ${result.plan.bars} 小节", selected = current == result.plan, compact = true, enabled = enabled) {
                            select(result.plan)
                        }
                    }
                }
            }
        }
        if (enteringKey) {
            Label(if (joint) JOINT_NOTICE else if (generating) SECTION_NOTICE
                else "将向 Google Gemini 发送 A 尾段和 B 开头，各最多 28 秒，共不到 1 MB。可能消耗额度。", small = true)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val colors = SaltTheme.colors
                Label("API Key", small = true)
                BasicTextField(
                    value = password,
                    onValueChange = { password = it.trim() },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    textStyle = SaltTheme.textStyles.sub.copy(color = colors.text),
                    cursorBrush = SolidColor(colors.highlight),
                    modifier = Modifier.weight(1f).border(1.dp, colors.stroke, SaltTheme.shapes.small)
                        .padding(8.dp).semantics { contentDescription = "Gemini API Key，仅本次使用" }
                )
                Chip("上传分析", primary = true, compact = true, enabled = enabled && password.isNotBlank()) {
                    find(generating, password, joint)
                }
                Chip("取消", compact = true) {
                    password = ""
                    enteringKey = false
                }
            }
            Label("此处输入仅本次使用。可在插件配置的「Gemini API Key」中加密保存。", small = true)
        }
        if (generated != null && !enteringKey) {
            if (generated.incomplete) Label("部分乐段未完成分析，已保留可用方案。", small = true)
            val first = generated.candidates.firstOrNull()
            if (first == null) {
                Label("没有找到合适的转场，已保留当前方案。")
            } else {
                val selected = generated.candidates.firstOrNull { it.plan == current }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (option in generated.candidates) {
                        val label = if (option === first) "推荐 · ${option.label}" else option.label
                        val speed = if (option.plan.beatTempo != null) " · 变速" else ""
                        Chip("▶ $label · ${option.plan.bars} 小节$speed", selected = current == option.plan, compact = true,
                            enabled = enabled && option.plan.window(lengthA, lengthB) != null) { onListen(option.plan) }
                    }
                }
                val shown = selected ?: first
                val source = when {
                    shown.advice != null -> "AI 双曲判断 · ${shown.advice.summary()}"
                    generated.joint -> "该组合没有双曲判断，由本地评分推荐"
                    else -> "AI 分析乐段，本地比较转场效果"
                }
                // Once selected, the waveform already shows both cue times.
                val hint = if (selected == null) {
                    "推荐未应用 · ${fmtEdgeTime(first.plan.cueA)} → ${fmtEdgeTime(first.plan.cueB)} · $source"
                } else source
                Label(hint, small = true)
            }
        }
        if (current.hasOverlap && current.beatTempo != null && generated?.candidates.orEmpty().none { it.plan == current }) {
            Label(current.fusionSpeedLabel, small = true)
        }
        if (result != null && advanced) {
            Label(result.explanation, small = true)
            if (!result.clear && !busy && !enteringKey && !showLogs) {
                val uncertain = when {
                    !result.cuesClear && !result.mixClear -> "切点和混法"
                    !result.cuesClear -> "切点"
                    else -> "混法"
                }
                val hint = if (current == result.plan) "" else "已保留当前方案，可切换到「Gemini」方案。"
                Label("Gemini 对${uncertain}把握较低。$hint", small = true)
            }
        }
        message?.let { Label(it, small = true) }
        if (showLogs) {
            Chip("打开诊断日志目录", compact = true) { MainPlugin.openLogs() }
        }
    }
}

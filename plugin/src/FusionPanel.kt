@file:OptIn(
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class,
    androidx.compose.foundation.ExperimentalFoundationApi::class,
    com.moriafly.salt.ui.UnstableSaltUiApi::class,
    com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class
)
package automix

import androidx.compose.foundation.TooltipArea
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.moriafly.salt.ui.SaltTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

private const val JOINT_NOTICE = "AI 按需上传音频至 Google，最多4次请求（每次≤2段，每段≤28秒），可能消耗额度。"

@Composable
internal fun TransitionKeyNotice(configEmbedded: Boolean, usingFallback: Boolean = false) {
    val skin = LocalSkin.current
    val title = if (usingFallback) "未配置 Gemini 密钥，当前使用 G 算法" else "在线生成 AI 过渡需要 Gemini 密钥"
    Column(
        Modifier.fillMaxWidth()
            .background(skin.warning.copy(alpha = 0.12f), skin.smallShape)
            .border(1.dp, skin.warning.copy(alpha = 0.55f), skin.smallShape)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        BasicText(title, style = skin.type.sectionTitle.copy(color = skin.text, fontWeight = FontWeight.SemiBold))
        if (configEmbedded) {
            Label("打开「设置→创意工坊→模组管理」，点击AutoMix进入「配置」，然后添加密钥即可。")
        } else {
            Label("点击 AutoMix 编辑器右上角的信息图标，打开「关于 AutoMix」。")
            Label("在「Gemini 密钥管理」中展开「Gemini API Key」，点击「＋ 添加密钥」。")
        }
    }
}

@Composable
internal fun EditorLibraryState.ReplaceSongAction(pair: EditorPair, enabled: Boolean) {
    val index = remember(pair, queue) { pair.replaceableIndex(queue) } ?: return
    val host = plugin.bridge ?: return
    if (canCancelSongMatch) {
        Chip("取消换歌", compact = true, click = ::cancelSongMatch)
        return
    }
    val undo = host.replacements.latest(queue.order, queue.shuffled, index)
    val available = !refreshing && !movingQueue && writingPlans.isEmpty()
    val canMove = if (queue.shuffled) host.canReorderShuffledQueue else host.canReorderQueue
    val hint = if (index == queue.currentIndex) {
        "保留 A 曲，从已建库的未播歌曲中换一首，原 B 曲顺延"
    } else {
        "保留 A 曲，从队列后面换一首已建库的歌，原 B 曲顺延"
    }
    val skin = LocalSkin.current
    TooltipArea(tooltip = {
        BasicText(hint, Modifier.background(skin.popupBackground(), skin.smallShape)
            .border(1.dp, skin.line, skin.smallShape).padding(8.dp),
            style = skin.type.secondary.copy(color = skin.text))
    }) {
        Chip("换一首", compact = true, enabled = enabled && canMove && available,
            modifier = Modifier.semantics { contentDescription = "换一首。$hint" }) { changeNextSong() }
    }
    if (undo != null) {
        val title = queue.entries.firstOrNull { it.queueId == undo.previous.queueId }?.item?.title
        val description = if (title.isNullOrBlank()) "撤回上一次换歌" else "撤回换歌，恢复《$title》"
        TooltipArea(tooltip = {
            BasicText(description, Modifier.widthIn(max = 320.dp).background(skin.popupBackground(), skin.smallShape)
                .border(1.dp, skin.line, skin.smallShape).padding(8.dp),
                style = skin.type.secondary.copy(color = skin.text))
        }) {
            Chip("撤回", compact = true, enabled = available,
                modifier = Modifier.semantics { contentDescription = description }) { changeNextSong(undo) }
        }
    }
}

@Composable
internal fun FusionPanel(
    plugin: MainPlugin, pair: PairSnapshotKey, lengthA: Long, lengthB: Long,
    current: Plan, enabled: Boolean,
    ai: EditorAutomaticTransition, onGenerated: (GeneratedTransitions) -> Unit, gains: PreviewGains,
    wantsAutomatic: Boolean, cacheOnly: Boolean, usingSavedPlan: Boolean, waitingForSong: Boolean,
    selectionNeedsKey: Boolean, keyRevision: Int,
    replaceSongAction: @Composable (Boolean) -> Unit,
    onPinPair: () -> Unit, onRestoreSaved: (() -> Unit)?, onSelect: (Plan) -> Unit
) {
    // Read the result here so the panel observes the same state as the deck.
    // A completed set always wins over progress, including a late playback update.
    val generated = ai.result
    val automaticProgress = when {
        generated != null || !wantsAutomatic || ai.needsKey -> null
        waitingForSong -> "正在匹配下一首…"
        ai.busy -> ai.status
        ai.status == null -> "正在准备 AI 过渡…"
        else -> null
    }
    val scope = rememberCoroutineScope()
    var task by remember { mutableStateOf<Job?>(null) }
    val busy = task != null
    var progress by remember { mutableStateOf("") }
    var manualNeedsKey by remember(keyRevision) { mutableStateOf(false) }
    val automaticNeedsKey = wantsAutomatic && generated == null && ai.needsKey
    val needsKey = selectionNeedsKey || automaticNeedsKey || manualNeedsKey
    var message by remember { mutableStateOf<String?>(null) }
    var showLogs by remember { mutableStateOf(false) }
    val latestGains by rememberUpdatedState(gains)

    fun generate() {
        if (task != null || !enabled) return
        onPinPair()
        progress = "正在准备乐段…"
        message = null
        showLogs = false
        // Re-enabling Morvanium during manual generation must not start a second request.
        if (generated == null) ai.skipped = true
        task = scope.launch {
            try {
                val options = plugin.worker.generateTransitions(
                    pair.pathA, pair.pathB, lengthA, lengthB, null, gains
                ) { progress = it }
                when {
                    options == null -> manualNeedsKey = true
                    options.candidates.isEmpty() -> message = "没有找到合适的过渡，已保留原有方案。"
                    else -> {
                        onGenerated(options)
                        if (latestGains != gains) message = "音量平衡已变化，可重新生成过渡。"
                    }
                }
            } catch (e: CancellationException) {
                message = if (ai.result != null) {
                    "已取消重新生成，保留上次的候选。已发出的请求可能消耗额度。"
                } else {
                    "已取消生成，当前过渡未变。已发出的请求可能消耗额度。"
                }
                throw e
            } catch (e: GeminiFailure) {
                message = if (ai.result == null) e.message else "${e.message}已保留上次的候选。"
                showLogs = true
            } catch (e: Exception) {
                AutoMixLog.failure("AI 编辑器生成过渡", e)
                message = if (ai.result == null) "生成失败，请查看诊断日志。" else "生成失败，已保留上次的候选。"
                showLogs = true
            } finally {
                task = null
            }
        }
    }

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (needsKey && (generated != null || automaticProgress != null || busy)) {
            TransitionKeyNotice(plugin.configEmbedded)
        }
        if (automaticProgress != null) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(Modifier.weight(1f)) { Label(automaticProgress) }
                replaceSongAction(enabled && !waitingForSong)
                Chip("取消自动分析", compact = true) {
                    ai.skipped = true
                    message = if (cacheOnly) "已取消自动分析，继续使用 G 算法。"
                        else "已取消自动分析，继续使用 G 算法。已发出的请求可能消耗额度。"
                }
            }
            if (!cacheOnly) Label("已发出的请求仍可能消耗额度。", small = true)
            return@Column
        }
        if (busy) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Label(progress)
                Chip("取消分析", compact = true) { task?.cancel() }
            }
            Label("已发出的请求可能消耗额度。", small = true)
            return@Column
        }
        if (generated == null) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (needsKey) {
                    Box(Modifier.weight(1f)) {
                        TransitionKeyNotice(plugin.configEmbedded, usingFallback = wantsAutomatic && automaticNeedsKey)
                    }
                } else {
                    val action = when {
                        cacheOnly -> "手动生成"
                        showLogs || ai.skipped || (wantsAutomatic && ai.status != null) -> "重试生成"
                        else -> "AI 生成过渡"
                    }
                    GenerateButton(action, enabled, primary = true) { generate() }
                    Box(Modifier.weight(1f)) {
                        val hint = when {
                            usingSavedPlan -> "正在使用已保存的方案，生成候选不会覆盖它。"
                            cacheOnly -> "手动生成可能上传音频至 Google 并消耗额度。"
                            else -> JOINT_NOTICE
                        }
                        Label(hint, small = true)
                    }
                }
                replaceSongAction(enabled && !waitingForSong)
                if (onRestoreSaved != null) {
                    Chip("恢复已保存", compact = true, enabled = enabled, click = onRestoreSaved)
                }
            }
        } else {
            var details by remember { mutableStateOf(false) }
            val first = generated.candidates.first()
            val selected = generated.candidates.firstOrNull { it.plan == current }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                BasicText("AI 过渡", style = LocalSkin.current.type.sectionTitle.copy(color = SaltTheme.colors.text))
                FlowRow(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (onRestoreSaved != null) {
                        Chip("恢复已保存", compact = true, enabled = enabled, click = onRestoreSaved)
                    }
                    Chip(if (details) "收起" else "详情", selected = details, quiet = !details, compact = true) {
                        details = !details
                    }
                    replaceSongAction(enabled && !waitingForSong)
                    if (!needsKey) GenerateButton("重新生成", enabled) { generate() }
                }
            }
            TransitionCards(generated.candidates, selected, enabled, lengthA, lengthB, onSelect)
            if (generated.incomplete && !needsKey) Label("仅部分乐段分析成功，可重新生成以补齐。", small = true)
            if (details) {
                Label(generated.sourceLabel, small = true)
                val shown = selected ?: first
                val source = when {
                    shown.advice != null -> "Gemini 双曲判断\u2002${shown.advice.summary()}"
                    generated.clips == 0 -> "这套方案未记录 Gemini 的具体判断"
                    else -> "该组合没有双曲判断，由本地评分推荐"
                }
                // Once selected, the waveform already shows both cue times.
                val hint = if (selected == null) {
                    "推荐未应用\u2002${fmtEdgeTime(first.plan.cueA)} → ${fmtEdgeTime(first.plan.cueB)}\u2002$source"
                } else source
                Label("$hint\u2002${shown.plan.fusionSpeedLabel}", small = true)
                if (!needsKey) Label("重新生成时，$JOINT_NOTICE", small = true)
            }
        }
        if (current.hasOverlap && current.beatTempo != null && generated?.candidates.orEmpty().none { it.plan == current }) {
            Label(current.fusionSpeedLabel, small = true)
        }
        message?.let { Label(it, small = true) }
        if (showLogs) {
            Chip("打开诊断日志目录", compact = true) { MainPlugin.openLogs() }
        }
    }
}

@Composable
private fun GenerateButton(label: String, enabled: Boolean, primary: Boolean = false, click: () -> Unit) {
    TooltipArea(tooltip = {
        val shape = SaltTheme.shapes.small
        Box(Modifier.widthIn(max = 320.dp).background(SaltTheme.colors.subBackground, shape)
            .border(1.dp, SaltTheme.colors.stroke, shape).padding(10.dp)) {
            Label(JOINT_NOTICE, small = true)
        }
    }) {
        Chip(label, primary = primary, compact = true, enabled = enabled,
            modifier = Modifier.semantics { contentDescription = "$label。$JOINT_NOTICE" }, click = click)
    }
}

@Composable
private fun TransitionCards(
    candidates: List<FusionCandidate>, selected: FusionCandidate?, enabled: Boolean,
    lengthA: Long, lengthB: Long, onSelect: (Plan) -> Unit
) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val gap = 8.dp
        val subtitles = candidates.map { option ->
            val speed = if (option.plan.beatTempo == null) "" else "\u2002变速"
            "${option.plan.bars}小节$speed"
        }
        val columns = presetColumns(maxWidth, gap, candidates.map { it.label }, subtitles)
        Column(verticalArrangement = Arrangement.spacedBy(gap)) {
            for (row in candidates.indices.chunked(columns)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(gap)) {
                    for (index in row) {
                        val option = candidates[index]
                        val plan = option.plan
                        EqualPresetTile(
                            text = option.label,
                            selected = option === selected,
                            modifier = Modifier.weight(1f),
                            subtitle = subtitles[index],
                            recommended = index == 0,
                            enabled = enabled && plan.window(lengthA, lengthB) != null
                        ) { onSelect(plan) }
                    }
                    repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
    }
}

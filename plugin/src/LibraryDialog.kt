@file:OptIn(
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class,
    com.moriafly.salt.ui.UnstableSaltUiApi::class,
    com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class
)
package automix

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.xuncorp.spw.workshop.api.WorkshopApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.runInterruptible
import java.util.Locale

private enum class BatchSize(val title: String, val count: Int? = null) {
    Ten("10首", 10),
    TwentyFive("25首", 25),
    Fifty("50首", 50),
    All("全部"),
    Custom("自定义")
}

private class AnalysisForm(active: Boolean, savedCount: Int, idleLibrary: Boolean) {
    var auto by mutableStateOf(active)
    var queue by mutableStateOf(savedCount > 0)
    var ahead by mutableStateOf(if (savedCount > 0) savedCount.toString() else "10")
    var idle by mutableStateOf(idleLibrary)
}

@Composable
internal fun LibraryDialog(editor: EditorLibraryState, state: RecommendationState, close: () -> Unit) {
    val plugin = editor.plugin
    val skin = LocalSkin.current
    val saved by plugin.matchingPreferences.collectAsState()
    val active = saved.analysis != null
    val savedCount = saved.analysis?.ahead ?: saved.ahead
    val form = remember(active, savedCount, saved.idleLibrary) {
        AnalysisForm(active, savedCount, saved.idleLibrary)
    }
    val hasKey = if (form.auto) rememberGeminiKey(plugin) else null
    val change = saved.analysisChange(form.auto, form.queue, form.ahead, form.idle)
    val canSave = change != null && (!form.auto || hasKey == true)

    val index = state.index
    // Track changes replace RecommendationState. Keep the form mounted, but
    // only allow previews generated from the current track's index.
    var lastProgress by remember { mutableStateOf<LibraryProgress?>(null) }
    val current = state.progress
    if (current != null) SideEffect { lastProgress = current }
    val progress = current ?: lastProgress
    val remaining = progress?.remaining ?: 0
    var batch by remember { mutableStateOf(BatchSize.Ten) }
    var custom by remember { mutableStateOf("") }
    val count = when (batch) {
        BatchSize.Custom -> custom.toIntOrNull()
        BatchSize.All -> remaining
        else -> batch.count
    }?.takeIf { it in 1..remaining }
    var showPairs by remember { mutableStateOf(false) }
    val updated by plugin.worker.automaticSong.collectAsState()
    val preview = remember(state, index, current, updated, count, state.running, editor.queue, editor.activePlaylist) {
        if (current == null || count == null || state.running != null) null else state.batch(count)
    }
    val canPreview = preview != null && state.pending == null
    val canRecommend = index != null && state.ready >= 2

    EditorDialog(
        title = "向量曲库", close = close, maxWidth = 740.dp,
        footerStart = { Label("由 Gemini Embedding 2 驱动", small = true) },
        actions = {
            DialogButton("关闭", style = DialogButtonStyle.Tinted, onClick = close)
            DialogButton("保存设置", style = DialogButtonStyle.Primary, enabled = canSave) {
                if (change != null && plugin.commitMatching(change)) {
                    WorkshopApi.ui.toast("自动分析设置已保存", WorkshopApi.Ui.ToastType.Success)
                }
            }
        }
    ) {
        BasicText("让 AutoMix 找到更适合连播的歌曲。", style = skin.type.body.copy(color = skin.muted))
        if (state.message.isNotBlank()) Label(state.message, small = true)
        if (progress == null) {
            Label("请先选择可读取的起始歌曲并等待曲库载入。", small = true)
        } else {
            LibrarySummary(progress, canRecommend, showPairs) { showPairs = !showPairs }
            if (progress.skipped > 0) Label("已跳过${progress.skipped}首无法读取的歌曲。", small = true)
        }
        if (showPairs && index != null && canRecommend) {
            RecommendedPairs(editor, index, state, close)
        }

        if (state.running != null || remaining > 0) Spacer(Modifier.height(4.dp))
        AnalysisProgress(state)
        if (state.running == null && remaining > 0) {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                DialogSectionTitle("批量分析")
                val batchScroll = rememberScrollState()
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        Modifier.weight(1f).horizontalScroll(batchScroll),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        for (size in BatchSize.entries) {
                            val available = size.count == null || size.count <= remaining
                            DialogButton(size.title, selected = batch == size && available, enabled = available) {
                                batch = size
                            }
                        }
                        if (batch == BatchSize.Custom) {
                            val focus = remember { FocusRequester() }
                            LibraryNumberField(
                                label = "自定义分析数量",
                                value = custom,
                                maximum = remaining,
                                inline = true,
                                fieldModifier = Modifier.focusRequester(focus)
                            ) { custom = it }
                            LaunchedEffect(Unit) {
                                focus.requestFocus()
                                batchScroll.scrollTo(batchScroll.maxValue)
                            }
                        }
                    }
                    DialogButton("预览分析列表", style = DialogButtonStyle.Primary, enabled = canPreview) {
                        if (preview != null) {
                            state.pending = preview
                            close()
                        }
                    }
                }
                if (current == null && count != null && state.message.isBlank()) {
                    Label("正在更新分析列表…", small = true)
                }
            }
        }
        DialogSectionDivider()
        LibraryAnalysisSettings(form, plugin, active)
        if (hasKey == false) ConfigureMatchingKey(plugin)
    }
}

@Composable
private fun LibrarySummary(progress: LibraryProgress, canRecommend: Boolean, expanded: Boolean, toggle: () -> Unit) {
    val skin = LocalSkin.current
    val percent = 100.0 * progress.complete / progress.total.coerceAtLeast(1)
    Column(
        Modifier.fillMaxWidth().background(skin.background.copy(alpha = skin.background.alpha * 0.78f), skin.largeShape)
            .padding(horizontal = 18.dp, vertical = 10.dp)
    ) {
        BasicText("已分析", style = skin.type.trackTitle.copy(color = skin.muted))
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            BasicText(progress.complete.toString(), Modifier.alignByBaseline(), style = skin.type.libraryCount.copy(color = skin.text))
            BasicText("/${progress.total}首", Modifier.alignByBaseline(),
                style = skin.type.body.copy(color = skin.muted))
            Spacer(Modifier.weight(1f))
            BasicText(String.format(Locale.ROOT, "%.1f%%", percent), style = skin.type.libraryPercent.copy(color = skin.accent))
        }
        Spacer(Modifier.height(8.dp))
        AnalysisBar(progress.complete, progress.total, skin.muted.copy(alpha = 0.22f))
        Row(Modifier.fillMaxWidth().padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween) {
            Label("待分析${progress.remaining}首", small = true)
            BasicText(
                if (expanded && canRecommend) "隐藏推荐组合  ⌃" else "查看推荐组合  ›",
                Modifier.clickable(enabled = canRecommend, role = Role.Button, onClick = toggle).padding(vertical = 4.dp),
                style = skin.type.trackTitle.copy(color = if (canRecommend) skin.accent else skin.muted, fontWeight = FontWeight.SemiBold)
            )
        }
    }
}

@Composable
private fun LibraryAnalysisSettings(form: AnalysisForm, plugin: MainPlugin, active: Boolean) {
    val skin = LocalSkin.current
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        DialogSectionTitle("自动分析")
        if (active) {
            val pause by plugin.libraryAnalysisPause.collectAsState()
            val status by plugin.libraryAnalysisStatus.collectAsState()
            val manual by plugin.worker.manualIndexing.collectAsState()
            val enabled = plugin.morvaniumEnabled()
            if (enabled == false) {
                Label("自动分析已暂停。请先在 SPW 播放设置中开启 Morvanium 智能过渡。", small = true)
            } else if (enabled == null) {
                Label("正在等待 SPW 确认 Morvanium 状态，自动分析已暂停。", small = true)
            } else if (pause != null) {
                Label("自动分析已暂停 $pause", small = true)
                DialogButton("继续分析", enabled = !manual, onClick = plugin::resumeLibraryAnalysis)
                if (manual) Label("请先结束手动批量分析。", small = true)
            } else {
                Label(status, small = true)
            }
        }
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val fontScale = with(LocalDensity.current) { skin.type.control.fontSize.toDp() / 13.dp }
            val wide = maxWidth >= 612.dp * maxOf(1f, fontScale)
            if (wide) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                    AnalysisTriggers(form, Modifier.weight(0.40f))
                    Box(Modifier.width(1.dp).height(96.dp * fontScale).background(skin.line))
                    PlaybackScope(form, Modifier.weight(0.60f))
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    AnalysisTriggers(form, Modifier.fillMaxWidth())
                    PlaybackScope(form, Modifier.fillMaxWidth())
                }
            }
        }
        if (form.auto && form.idle) {
            Label("所选歌曲分析完且没有手动任务时继续，暂停播放即停止。", small = true)
        }
        if (form.auto) {
            Label("上传至 Google：每段最长20秒，每首最多4次请求。即使关闭自动匹配，也可能上传。", small = true)
        } else {
            Label("关闭后仍可手动批量分析。", small = true)
        }
    }
}

@Composable
private fun AnalysisTriggers(form: AnalysisForm, modifier: Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Label("触发条件", small = true)
        DialogSettingRow("播放时分析", form.auto) { form.auto = it }
        DialogSettingRow("空闲时分析剩余曲库", form.auto && form.idle, enabled = form.auto) { form.idle = it }
    }
}

@Composable
private fun PlaybackScope(form: AnalysisForm, modifier: Modifier) {
    val skin = LocalSkin.current
    Column(modifier.alpha(if (form.auto) 1f else 0.55f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Label("播放时分析设置", small = true)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            BasicText("播放范围", Modifier.width(72.dp).align(Alignment.CenterVertically),
                style = skin.type.control.copy(color = skin.muted))
            DialogButton("仅当前歌曲", Modifier.widthIn(min = 104.dp), selected = !form.queue, enabled = form.auto) {
                form.queue = false
            }
            DialogButton("当前 + 待播队列", selected = form.queue, enabled = form.auto) { form.queue = true }
        }
        LibraryNumberField("提前分析", form.ahead, 10000, enabled = form.auto && form.queue) { form.ahead = it }
    }
}

@Composable
internal fun LibraryNumberField(
    label: String,
    value: String,
    maximum: Int,
    enabled: Boolean = true,
    inline: Boolean = false,
    fieldModifier: Modifier = Modifier,
    unit: String = "首",
    shape: Shape = CircleShape,
    selectAllOnFocus: Boolean = false,
    onChange: (String) -> Unit
) {
    val skin = LocalSkin.current
    val valid = value.toIntOrNull()?.let { it in 1..maximum } == true
    var field by remember { mutableStateOf(TextFieldValue(value)) }
    var focused by remember { mutableStateOf(false) }
    if (selectAllOnFocus && focused) LaunchedEffect(Unit) {
        field = TextFieldValue(value, TextRange(0, value.length))
    }
    Row(Modifier.heightIn(min = 34.dp), horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically) {
        if (!inline) {
            BasicText(label, Modifier.widthIn(min = 72.dp), style = skin.type.control.copy(color = skin.muted))
        }
        BasicTextField(
            value = field.copy(text = value),
            onValueChange = { updated ->
                val text = updated.text
                if (text.length <= 9 && text.all { it in '0'..'9' }) {
                    field = updated
                    if (value != text) onChange(text)
                }
            },
            singleLine = true,
            enabled = enabled,
            textStyle = skin.type.control.copy(
                color = when {
                    !enabled -> skin.muted
                    !valid -> skin.error
                    else -> skin.text
                },
                textAlign = TextAlign.Center
            ),
            cursorBrush = SolidColor(skin.accent),
            decorationBox = { input ->
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    if (inline && value.isEmpty()) {
                        BasicText("1–$maximum", style = skin.type.control.copy(color = skin.muted), maxLines = 1)
                    }
                    input()
                }
            },
            modifier = fieldModifier.width(104.dp).onFocusChanged { focused = it.isFocused }.semantics {
                contentDescription = "$label，1至${maximum}$unit"
                if (enabled && value.isNotEmpty() && !valid) error("请输入1至${maximum}之间的整数。")
            }
                .background(skin.background, shape)
                .then(if (focused && selectAllOnFocus) Modifier.border(1.dp, skin.accent, shape) else Modifier)
                .padding(horizontal = 10.dp, vertical = 8.dp)
        )
        BasicText(unit, style = skin.type.control.copy(color = skin.muted))
    }
    if (!inline && enabled && !valid) Label("请输入1至${maximum}之间的整数。", small = true, color = skin.error)
}

@Composable
private fun RecommendedPairs(
    editor: EditorLibraryState, index: EmbeddingIndex, state: RecommendationState, close: () -> Unit
) {
    var results by remember(index) { mutableStateOf<List<EmbeddingIndex.Match>?>(null) }
    LaunchedEffect(index) {
        // Body clips can arrive without changing the number of songs with both edges.
        // Finish the current scan before processing the newest available revision.
        snapshotFlow { state.vectorRevision }.conflate().collect {
            results = runInterruptible(Dispatchers.Default) {
                index.rank(all = true, mode = RecommendationMode.Combined)
            }
        }
    }
    Label("整体风格和首尾衔接各占50%。选择组合只更换编辑器中的两首歌，播放队列保持不变。", small = true)
    if (results == null) Label("正在匹配…", small = true)
    else if (results.isNullOrEmpty()) Label("暂无推荐组合。", small = true)
    for (match in results.orEmpty()) {
        Column(Modifier.fillMaxWidth().clip(LocalSkin.current.smallShape).background(LocalSkin.current.surface)
            .clickable {
                editor.searchQuery = null
                editor.showPair(EditorPair(match.a, match.b))
                editor.selectTab("recommend")
                close()
            }.padding(10.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            PickerSong(match.a, editor.covers, detail = "起始\u2002${match.a.artist}")
            PickerSong(match.b, editor.covers, detail = "接入\u2002${match.b.artist}")
        }
    }
}

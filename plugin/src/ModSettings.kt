@file:OptIn(
    androidx.compose.runtime.InternalComposeApi::class,
    androidx.compose.ui.ExperimentalComposeUiApi::class,
    com.moriafly.salt.ui.UnstableSaltUiApi::class,
    com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class
)
package automix

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.moriafly.salt.ui.Item
import com.moriafly.salt.ui.ItemArrowType
import com.moriafly.salt.ui.ItemOuterTitle
import com.moriafly.salt.ui.ItemSwitcher
import com.moriafly.salt.ui.RoundedColumn
import com.moriafly.salt.ui.popup.PopupMenuItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.Desktop
import java.lang.reflect.Method
import java.net.URI
import java.util.Locale

internal val userGuidePage: URI = URI.create("https://spw-automix-docs.pages.dev/")

/** Keep all sections in SPW's existing scroll container. */
@Composable
internal fun ModSettings(plugin: MainPlugin, hostColumn: Method? = null) {
    Column(Modifier.fillMaxWidth()) {
        SettingsGroup(hostColumn, "Gemini 密钥管理") { KeySettings(plugin) }
        SettingsGroup(hostColumn, "向量曲库") {
            EmbeddingUsage(plugin)
            SaltDivider()
            DailyLimit(plugin)
        }
        SettingsGroup(hostColumn, "Gemini 自动过渡") { TransitionPreferences(plugin) }
        SettingsGroup(hostColumn, "其他") {
            PlaybackDetails(plugin)
            SaltDivider()
            Item(text = "打开诊断日志目录", onClick = { MainPlugin.openLogs() })
        }
    }
}

@Composable
private fun SettingsGroup(hostColumn: Method?, title: String, content: @Composable ColumnScope.() -> Unit) {
    ItemOuterTitle(title)
    if (hostColumn == null) {
        RoundedColumn(content = content)
    } else {
        // Let SPW supply the modifier, padding and material background, just like its own settings.
        val defaults = (1 shl 0) or (1 shl 1) or (1 shl 2)
        hostColumn.invoke(null, null, null, 0L, content, currentComposer, 0, defaults)
    }
}

@Composable
private fun SettingsExpansion(expanded: Boolean, content: @Composable ColumnScope.() -> Unit) {
    AnimatedVisibility(
        visible = expanded,
        enter = expandVertically(tween(180), expandFrom = Alignment.Top) + fadeIn(tween(150)),
        exit = shrinkVertically(tween(140), shrinkTowards = Alignment.Top) + fadeOut(tween(110))
    ) {
        Column(Modifier.fillMaxWidth().blockPageInput(!expanded), content = content)
    }
}

@Composable
private fun SettingsDetails(
    indent: Dp = 0.dp, spacing: Dp = 12.dp, bottomPadding: Dp = 16.dp,
    content: @Composable ColumnScope.() -> Unit
) {
    Column(
        Modifier.fillMaxWidth().padding(start = 16.dp + indent, top = 4.dp, end = 16.dp, bottom = bottomPadding),
        verticalArrangement = Arrangement.spacedBy(spacing),
        content = content
    )
}

@Composable
private fun SettingHint(text: String) {
    val skin = LocalSkin.current
    BasicText(text, style = skin.type.settingHint.copy(color = skin.muted))
}

@Composable
private fun SettingTitle(title: String, sub: String, modifier: Modifier) {
    val skin = LocalSkin.current
    Column(modifier, verticalArrangement = Arrangement.spacedBy(3.dp)) {
        BasicText(title, style = skin.main.copy(color = skin.text))
        if (sub.isNotBlank()) SettingHint(sub)
    }
}

@Composable
private fun SettingRow(
    title: String, value: String, expanded: Boolean, sub: String = "", enabled: Boolean = true,
    onClick: () -> Unit
) {
    val skin = LocalSkin.current
    var hovered by remember { mutableStateOf(false) }
    CompositionLocalProvider(LocalIndication provides FocusOnlyIndication(skin.accent)) {
        Row(
            Modifier.fillMaxWidth().alpha(if (enabled) 1f else 0.5f)
                .onPointerEvent(PointerEventType.Enter) { hovered = true }
                .onPointerEvent(PointerEventType.Exit) { hovered = false }
                .background(if (hovered && enabled) skin.hover else Color.Transparent)
                .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
                .heightIn(min = 46.dp).padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            SettingTitle(title, sub, Modifier.weight(1f))
            BasicText(value, style = skin.type.control.copy(color = skin.text.copy(alpha = skin.text.alpha * 0.88f)))
            val angle by animateFloatAsState(if (expanded) 180f else 0f, tween(150))
            Canvas(Modifier.size(14.dp).rotate(angle)) {
                val dy = size.height * 0.16f
                val tip = Offset(center.x, center.y + dy)
                val line = 1.dp.toPx()
                drawLine(skin.text, Offset(size.width * 0.18f, center.y - dy), tip, line, StrokeCap.Round)
                drawLine(skin.text, tip, Offset(size.width * 0.82f, center.y - dy), line, StrokeCap.Round)
            }
        }
    }
}

@Composable
private fun TransitionRange(settings: AutomaticSettings, select: (Boolean) -> Unit) {
    var expanded by remember(settings.cacheOnly) { mutableStateOf(false) }
    val density = LocalDensity.current
    val enabled = !settings.cacheOnly
    val hint = when {
        settings.cacheOnly -> "开启「自动生成 AI 过渡」后可调整范围"
        settings.sections -> "每首最多分析2\u2060段，两首歌共2至4\u2060段，最多比较4\u2060组，每段最多上传28\u2060秒"
        else -> "分析前一首的结尾和下一首的开头，共2\u2060段，每段最多上传28\u2060秒"
    }
    val options = listOf(false to "只分析首尾", true to "允许跨段")
    Box(Modifier.fillMaxWidth()) {
        val current = options.first { it.first == settings.sections }.second
        SettingRow("分析范围", current, expanded, hint, enabled) { expanded = !expanded }
        if (expanded && enabled) {
            val position = remember(density) {
                with(density) {
                    ParameterMenuPosition(4.dp.roundToPx(), 12.dp.roundToPx(), preferBelow = true, alignEnd = true)
                }
            }
            AutoMixPopupMenu(
                onDismissRequest = { expanded = false },
                modifier = Modifier.width(224.dp),
                popupPositionProvider = position
            ) {
                Column(Modifier.fillMaxWidth().background(LocalSkin.current.popupBackground()).padding(6.dp)) {
                    for ((option, label) in options) {
                        PopupMenuItem(
                            text = label,
                            sub = if (option) "每首最多2段，共2至4段" else "每首取1段，共2段",
                            selected = option == settings.sections,
                            onClick = {
                                expanded = false
                                if (option != settings.sections) select(option)
                            }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PlaybackDetails(plugin: MainPlugin) {
    var expanded by remember { mutableStateOf(false) }
    val detail = plugin.playbackStatus
    val enabled = plugin.morvaniumEnabled()
    val summary = when (enabled) {
        false -> "智能过渡已关闭"
        true -> if (plugin.transitionInstalled) "已接入" else "未接入"
        null -> when {
            detail.startsWith("等待宿主") || detail.startsWith("正在识别") -> "等待接入"
            detail.startsWith("无法读取") -> "状态未知"
            else -> "未接入"
        }
    }
    SettingRow("播放接入状态", summary, expanded) { expanded = !expanded }
    SettingsExpansion(expanded) {
        val host = plugin.hosts.collectAsState().value
        val matching by plugin.songSelection.collectAsState()
        val status by plugin.songStatus.collectAsState()
        val preferences by plugin.matchingPreferences.collectAsState()
        val analysis by plugin.libraryAnalysisStatus.collectAsState()
        val pause by plugin.libraryAnalysisPause.collectAsState()
        val automatic by plugin.automatic.collectAsState()
        val transition by plugin.automaticStatus.collectAsState()
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val em = with(LocalDensity.current) { LocalSkin.current.type.settingHint.fontSize.toDp() }
            val stacked = maxWidth < em * 30
            val width = if (stacked) 0.dp else em * 6
            SettingsDetails(indent = if (stacked) 0.dp else 16.dp, spacing = if (stacked) 12.dp else 0.dp) {
                DetailRow("当前状态", width) { SettingHint(detail) }
                if (enabled == true && host != null) {
                    val highPass by host.liveHighPass.collectAsState()
                    val threeBand by host.liveThreeBand.collectAsState()
                    val reverb by host.liveReverb.collectAsState()
                    val effects = buildList {
                        if (highPass) add("高通")
                        if (threeBand) add("三频段EQ")
                        if (reverb) add("混响")
                    }
                    if (effects.isNotEmpty()) DetailRow("支持效果", width) { SettingHint(effects.joinToString(" ")) }
                }
                if (enabled == true && matching && status != "等待播放") {
                    DetailRow("自动匹配", width) { SettingHint(status) }
                }
                if (enabled == true && preferences.analysis != null && (pause != null || analysis != "等待播放")) {
                    DetailRow("自动分析", width) { SettingHint(pause?.let { "已暂停 $it" } ?: analysis) }
                }
                if (enabled == true && automatic != null && transition != "等待播放") {
                    DetailRow("AI 过渡", width) { SettingHint(transition) }
                }
            }
        }
    }
}

@Composable
private fun KeySettings(plugin: MainPlugin) {
    var expanded by remember(plugin) { mutableStateOf(false) }
    var draft by remember(plugin) { mutableStateOf<KeyDraft?>(null) }
    val revision = plugin.keyRevision()
    var count by remember(plugin) { mutableStateOf<Int?>(null) }
    val editing = draft?.action != null || draft?.confirmClear == true
    val saving = draft?.saving == true
    LaunchedEffect(plugin, revision, expanded, editing, saving) {
        if (saving || editing) return@LaunchedEffect
        val current = draft
        if (current != null && current.revision >= revision) {
            count = current.keys.size
            return@LaunchedEffect
        }
        val keys = withContext(Dispatchers.IO) { runCatching { plugin.geminiKeys.readKeys() }.getOrNull() }
        count = keys?.size ?: -1
        draft = if (expanded && keys != null) KeyDraft(keys, revision) else null
    }
    val summary = when (count) {
        null -> "读取中…"
        -1 -> "读取失败"
        0 -> "未配置"
        else -> "已配置${count}把"
    }
    SettingRow(
        "Gemini API Key", if (draft?.pending == true) "未保存" else summary, expanded,
        "建库和过渡可能向 Google 上传音频并消耗额度", enabled = !saving
    ) {
        expanded = !expanded
    }
    SettingsExpansion(expanded) {
        DisposableEffect(plugin) {
            onDispose {
                if (draft?.action == null && draft?.saving != true) draft = null
            }
        }
        val editor = draft
        val showKeyLink = editor != null && !editor.confirmClear
        SettingsDetails(bottomPadding = if (showKeyLink) 4.dp else 16.dp) {
            SettingHint("密钥会加密保存到本地。按顺序轮询密钥。全部受限时改用G算法。")
            when {
                editor != null -> KeyListEditor(plugin, editor)
                count == -1 -> UnreadableKeys({ expanded = false }) { draft = KeyDraft(emptyList(), revision) }
                else -> Label("正在读取密钥…", small = true)
            }
        }
        if (showKeyLink) GetKeyLink()
    }
}

private val rateLimitPage = URI("https://aistudio.google.com/rate-limit?timeRange=last-1-day")

@Composable
internal fun SettingsLink(label: String, uri: URI) {
    val scope = rememberCoroutineScope()
    var failed by remember(uri) { mutableStateOf(false) }
    Item(
        text = label,
        arrowType = ItemArrowType.Link,
        onClick = {
            scope.launch {
                failed = withContext(Dispatchers.IO) {
                    runCatching { Desktop.getDesktop().browse(uri) }.isFailure
                }
            }
        }
    )
    if (failed) SettingsDetails {
        Label("请在浏览器打开 $uri", small = true, color = LocalSkin.current.error)
    }
}

internal fun Worker.embeddingUsageUpdates(): Flow<Int?> =
    combine(analysisDays(30_000L), usageRevision) { _, _ ->
        withContext(Dispatchers.IO) { runCatching { embeddingUsage() }.getOrNull() }
    }.catch { failure ->
        AutoMixLog.failure("刷新自动分析用量", failure)
        emit(null)
    }

@Composable
private fun EmbeddingUsage(plugin: MainPlugin) {
    val saved by plugin.matchingPreferences.collectAsState()
    val status by plugin.libraryAnalysisStatus.collectAsState()
    val pause by plugin.libraryAnalysisPause.collectAsState()
    val worker = plugin.worker
    val limit = saved.dailyLimit
    var expanded by remember { mutableStateOf(false) }
    var usage by remember(worker) { mutableStateOf<Int?>(null) }
    var loading by remember(worker) { mutableStateOf(true) }
    LaunchedEffect(worker) {
        worker.embeddingUsageUpdates().collect { count ->
            usage = count
            loading = false
        }
    }
    val used = usage
    val analysisStatus = when {
        saved.analysis == null -> "自动分析未开启"
        plugin.morvaniumEnabled() != true -> "自动分析已暂停"
        pause != null -> "自动分析已暂停 $pause"
        else -> status.takeUnless { it == "等待播放" }
    }
    val summary = listOfNotNull(
        used?.let { "今日剩余${(limit - it).coerceAtLeast(0)}\u2060次" }, analysisStatus
    ).joinToString(" ")
    val value = when {
        loading -> "读取中…"
        used == null -> "暂不可用"
        else -> "$used/${limit}次"
    }
    SettingRow("自动分析用量", value, expanded, summary) { expanded = !expanded }
    SettingsExpansion(expanded) {
        UsageDetails(used, limit)
        SettingsLink("在 Google AI Studio 查看限额", rateLimitPage)
    }
}

@Composable
private fun UsageDetails(used: Int?, limit: Int) {
    val skin = LocalSkin.current
    val rules = "每段1\u2060次，每首最多4\u2060次，失败也计入。跳过已有片段，手动分析和过渡另计。"
    val reset = "本机按当地时间零点重置，Google 项目按太平洋时间零点重置。"
    val measurer = rememberTextMeasurer()
    val style = skin.type.settingHint
    val requiredWidth = remember(measurer, style, rules, reset) {
        maxOf(
            measurer.measure(rules, style, softWrap = false).size.width,
            measurer.measure(reset, style, softWrap = false).size.width
        )
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val em = with(LocalDensity.current) { style.fontSize.toDp() }
        val labelWidth = em * 5
        // 32dp leading inset, 16dp column gap and 16dp trailing inset.
        val stacked = maxWidth < 64.dp + labelWidth + with(LocalDensity.current) { requiredWidth.toDp() }
        val labelColumn = if (stacked) 0.dp else labelWidth
        SettingsDetails(
            indent = if (stacked) 0.dp else 16.dp,
            spacing = if (stacked) 12.dp else 0.dp,
            bottomPadding = if (stacked) 8.dp else 4.dp
        ) {
            if (used != null) {
                DetailRow("今日用量", labelColumn) {
                    Row(
                        Modifier.widthIn(max = em * 48).fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(Modifier.weight(1f)) { AnalysisBar(used, limit) }
                        SettingHint(String.format(Locale.ROOT, "%.1f%%", used * 100.0 / limit))
                    }
                }
            }
            DetailRow("计数规则", labelColumn) { SettingHint(rules) }
            DetailRow("重置时间", labelColumn) { SettingHint(reset) }
        }
    }
}

@Composable
private fun DetailRow(title: String, labelWidth: Dp, content: @Composable () -> Unit) {
    val skin = LocalSkin.current
    val style = skin.type.settingHint.copy(color = skin.text)
    if (labelWidth == 0.dp) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            BasicText(title, style = style)
            content()
        }
    } else {
        // Match the project link's hit area so all four baselines are evenly spaced.
        Row(
            Modifier.fillMaxWidth().heightIn(min = 34.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            BasicText(title, Modifier.width(labelWidth), style = style)
            content()
        }
    }
}

@Composable
private fun DailyLimit(plugin: MainPlugin) {
    val saved by plugin.matchingPreferences.collectAsState()
    val limit = saved.dailyLimit
    var input by remember(limit) { mutableStateOf(limit.toString()) }
    var error by remember(limit) { mutableStateOf(false) }
    var editing by remember(limit) { mutableStateOf(false) }
    var savedValue by remember(plugin) { mutableStateOf<Int?>(null) }
    val focus = LocalFocusManager.current
    val next = input.toIntOrNull()?.takeIf { it in 1..10000 }
    LaunchedEffect(savedValue) {
        if (savedValue != null) {
            delay(1500)
            savedValue = null
        }
    }
    fun cancel() {
        input = limit.toString()
        error = false
        editing = false
        focus.clearFocus()
    }
    fun submit() {
        if (next == null) return
        if (next == limit) {
            cancel()
            return
        }
        error = runCatching {
            plugin.saveMatching(plugin.matchingPreferences.value.copy(dailyLimit = next))
        }.isFailure
        if (!error) {
            savedValue = next
            focus.clearFocus()
        }
    }
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        val hint = if (savedValue == limit && !editing) "已保存 今日用量不变" else "仅限本机自动分析，修改后保留今日用量"
        SettingTitle("每日请求上限", hint, Modifier.weight(1f))
        LibraryNumberField(
            "每日请求上限", input, 10000, inline = true, unit = "次",
            fieldModifier = Modifier.width(90.dp).onFocusChanged { if (it.isFocused) editing = true }
                .settingsKeys(::submit, ::cancel),
            shape = LocalSkin.current.smallShape, selectAllOnFocus = true
        ) {
            input = it
            error = false
        }
    }
    if (next != limit || (editing && limit != DEFAULT_EMBEDDING_LIMIT)) SettingsDetails {
        if (next == null) Label("请输入1至10,000之间的整数。", small = true, color = LocalSkin.current.error)
        if (error) Label("上限保存失败，请重试。", small = true, color = LocalSkin.current.error)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
            DialogButton("恢复默认", style = DialogButtonStyle.Link, enabled = next != DEFAULT_EMBEDDING_LIMIT) {
                input = DEFAULT_EMBEDDING_LIMIT.toString()
                error = false
            }
            DialogButton("取消", style = DialogButtonStyle.Link, onClick = ::cancel)
            if (next != limit) DialogButton("保存", style = DialogButtonStyle.Primary, enabled = next != null,
                onClick = ::submit)
        }
    }
}

internal fun Modifier.settingsKeys(submit: () -> Unit, cancel: () -> Unit): Modifier =
    onPreviewKeyEvent { event ->
        if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
        when (event.key) {
            Key.Enter, Key.NumPadEnter -> submit()
            Key.Escape -> cancel()
            else -> return@onPreviewKeyEvent false
        }
        true
    }

@Composable
private fun TransitionPreferences(plugin: MainPlugin) {
    val settings by plugin.automaticPreferences.collectAsState()
    val active by plugin.automatic.collectAsState()
    val status by plugin.automaticStatus.collectAsState()
    var failed by remember { mutableStateOf(false) }
    fun apply(next: AutomaticSettings) {
        failed = runCatching { plugin.saveAutomaticPreferences(next) }.isFailure
    }

    val current = when {
        active == null -> " 在 AutoMix 中选择 Gemini 后生效"
        plugin.morvaniumEnabled() != true -> " 自动过渡已暂停"
        status == "等待播放" -> ""
        else -> " $status"
    }
    val hint = if (settings.cacheOnly) "复用已有方案和分析结果，数据不足时使用 G 算法。"
        else "优先复用已有方案和分析结果，数据不足时联网分析。"
    ItemSwitcher(
        state = !settings.cacheOnly,
        onChange = { enabled -> apply(settings.copy(cacheOnly = !enabled)) },
        text = "自动生成 AI 过渡",
        sub = hint + current
    )
    SaltDivider()
    TransitionRange(settings) { sections -> apply(settings.copy(sections = sections)) }
    if (failed) SettingsDetails { Label("过渡设置保存失败，请重试。", small = true, color = LocalSkin.current.error) }
}

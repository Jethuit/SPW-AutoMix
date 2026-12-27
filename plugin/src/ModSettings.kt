@file:OptIn(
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
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.platform.LocalDensity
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
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.Desktop
import java.net.URI
import java.util.Locale

// Set this to the published guide URI to show its row below SPW's "打开 AutoMix".
private val userGuidePage: URI? = null

/** Keep all sections in SPW's existing scroll container. */
@Composable
internal fun ModSettings(plugin: MainPlugin) {
    Column(Modifier.fillMaxWidth()) {
        userGuidePage?.let { page ->
            RoundedColumn {
                SettingsLink("使用文档", page)
            }
        }
        SettingsGroup("Gemini 密钥管理") { KeySettings(plugin) }
        SettingsGroup("向量曲库") {
            EmbeddingUsage(plugin)
            SaltDivider()
            DailyLimit(plugin)
        }
        SettingsGroup("Gemini 自动过渡") { TransitionPreferences(plugin) }
        SettingsGroup("其他") {
            PlaybackDetails(plugin)
            SaltDivider()
            Item(text = "打开诊断日志目录", onClick = { MainPlugin.openLogs() })
        }
    }
}

@Composable
private fun SettingsGroup(title: String, content: @Composable ColumnScope.() -> Unit) {
    ItemOuterTitle(title)
    RoundedColumn(content = content)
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
            Canvas(Modifier.size(14.dp)) {
                val dy = size.height * if (expanded) -0.16f else 0.16f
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
    var expanded by remember { mutableStateOf(false) }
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
                Column(Modifier.fillMaxWidth().padding(6.dp)) {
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
    val summary = when (plugin.morvaniumEnabled()) {
        false -> "智能过渡已关闭"
        true -> "已接入"
        null -> when {
            detail.startsWith("等待宿主") || detail.startsWith("正在识别") -> "等待接入"
            detail.startsWith("无法读取") -> "状态未知"
            else -> "未接入"
        }
    }
    SettingRow("播放接入状态", summary, expanded) { expanded = !expanded }
    if (expanded) SettingsDetails(indent = 16.dp) {
        SettingHint(detail)
        val matching by plugin.songSelection.collectAsState()
        val status by plugin.songStatus.collectAsState()
        if (matching && status != "等待播放") SettingHint("自动匹配 $status")
    }
}

@Composable
private fun KeySettings(plugin: MainPlugin) {
    var expanded by remember(plugin) { mutableStateOf(false) }
    var draft by remember(plugin) { mutableStateOf<KeyDraft?>(null) }
    val revision = plugin.keyRevision()
    var count by remember(plugin, revision) { mutableStateOf<Int?>(null) }
    LaunchedEffect(plugin, revision, expanded) {
        if (count != null && (!expanded || draft != null)) return@LaunchedEffect
        val keys = withContext(Dispatchers.IO) { runCatching { plugin.geminiKeys.readKeys() }.getOrNull() }
        count = keys?.size ?: -1
        if (expanded && draft == null && keys != null) draft = KeyDraft(keys, revision)
    }
    val summary = when (count) {
        null -> "读取中…"
        -1 -> "读取失败"
        0 -> "未配置"
        else -> "已配置${count}把"
    }
    val changed = draft?.hasChanges == true
    SettingRow(
        "Gemini API Key", if (changed) "未保存" else summary, expanded,
        "建库和过渡可能向 Google 上传音频并消耗额度", enabled = draft?.saving != true
    ) {
        if (expanded && !changed) draft = null
        expanded = !expanded
    }
    if (expanded) {
        val editor = draft
        val showKeyLink = editor?.showKeyLink == true
        SettingsDetails(bottomPadding = if (showKeyLink) 4.dp else 16.dp) {
            SettingHint("密钥会加密保存到本地。按顺序轮询密钥。全部受限时改用G算法。")
            when {
                editor != null -> KeyListEditor(plugin, editor) {
                    draft = null
                    expanded = false
                }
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
    if (expanded) {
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
    val next = input.toIntOrNull()?.takeIf { it in 1..10000 }
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        SettingTitle("每日请求上限", "仅限本机自动分析，修改后保留今日用量", Modifier.weight(1f))
        LibraryNumberField(
            "每日请求上限", input, 10000, inline = true, unit = "次",
            fieldModifier = Modifier.width(90.dp).onFocusChanged { if (it.isFocused) editing = true },
            shape = LocalSkin.current.smallShape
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
            DialogButton("取消", style = DialogButtonStyle.Link) {
                input = limit.toString()
                error = false
                editing = false
            }
            if (next != limit) DialogButton("保存", style = DialogButtonStyle.Primary, enabled = next != null) {
                if (next != null) {
                    error = runCatching {
                        plugin.saveMatching(plugin.matchingPreferences.value.copy(dailyLimit = next))
                    }.isFailure
                }
            }
        }
    }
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

    TransitionRange(settings) { sections -> apply(settings.copy(sections = sections)) }
    SaltDivider()
    val current = when {
        active == null -> " 在 AutoMix 中选择 Gemini 后生效"
        status == "等待播放" -> ""
        else -> " $status"
    }
    ItemSwitcher(
        state = !settings.cacheOnly,
        onChange = { enabled -> apply(settings.copy(cacheOnly = !enabled)) },
        text = "自动生成 AI 过渡",
        sub = "已有方案会直接使用。缺少方案时，开启后联网分析，关闭后使用 G 算法。$current"
    )
    if (failed) SettingsDetails { Label("过渡设置保存失败，请重试。", small = true, color = LocalSkin.current.error) }
}

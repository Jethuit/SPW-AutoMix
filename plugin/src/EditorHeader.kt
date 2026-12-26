@file:OptIn(
    androidx.compose.runtime.InternalComposeApi::class,
    androidx.compose.ui.ExperimentalComposeUiApi::class,
    com.moriafly.salt.ui.UnstableSaltUiApi::class,
    com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class
)
package automix

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.moriafly.salt.ui.SaltTheme
import com.moriafly.salt.ui.popup.PopupMenuItem
import com.xuncorp.spw.workshop.api.WorkshopApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible

private data class HeaderOption<T>(val value: T, val title: String, val subtitle: String)

@Composable
private fun <T> HeaderAlgorithmMenuButton(
    symbol: MaterialSymbol,
    menuTitle: String,
    options: List<HeaderOption<T>>,
    selected: T?,
    onSelect: (T) -> Unit
) {
    val colors = SaltTheme.colors
    val closing = LocalAutoMixPageClosing.current
    val density = LocalDensity.current
    var expanded by remember { mutableStateOf(false) }
    LaunchedEffect(closing) {
        if (closing) expanded = false
    }

    Box {
        MaterialSymbolButton(
            symbol = symbol,
            enabled = !closing,
            buttonSize = 40.dp,
            iconSize = 20.dp,
            active = expanded,
            contentDesc = menuTitle
        ) {
            expanded = !expanded
        }
        if (expanded && !closing) {
            val position = remember(density) {
                with(density) { ParameterMenuPosition(6.dp.roundToPx(), 10.dp.roundToPx(), preferBelow = true) }
            }
            AutoMixPopupMenu(
                onDismissRequest = { expanded = false },
                modifier = Modifier.width(264.dp),
                popupPositionProvider = position
            ) {
                Column(
                    Modifier.fillMaxWidth().padding(vertical = 6.dp, horizontal = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    BasicText(
                        menuTitle,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                        style = SaltTheme.textStyles.sub.copy(
                            color = colors.subText,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium
                        ),
                        maxLines = 1
                    )
                    for (option in options) {
                        PopupMenuItem(
                            onClick = {
                                expanded = false
                                onSelect(option.value)
                            },
                            selected = option.value == selected,
                            text = option.title,
                            sub = option.subtitle
                        )
                    }
                }
            }
        }
    }
}

private enum class HeaderDialog { Songs, Transitions, Library }

@Composable
internal fun EditorHeaderActions(editor: EditorLibraryState, recommendations: RecommendationState) {
    val skin = LocalSkin.current
    val plugin = editor.plugin
    val algorithm by plugin.algorithm.collectAsState()
    val analysis by plugin.analysisAlgorithm.collectAsState()
    val songs by plugin.songSelection.collectAsState()
    val automatic by plugin.automatic.collectAsState()
    val closing = LocalAutoMixPageClosing.current
    var dialog by remember { mutableStateOf<HeaderDialog?>(null) }
    LaunchedEffect(closing) { if (closing) dialog = null }

    val mixOptions = remember {
        listOf(
            HeaderOption(MixAlgorithm.Original, MixAlgorithm.Original.label, "原版低频平衡过渡"),
            HeaderOption(MixAlgorithm.Spotify, MixAlgorithm.Spotify.label, "多特征与短时响度规划"),
            HeaderOption(MixAlgorithm.Fusion, "本地 AI", "本机规划转场，不上传音频")
        )
    }
    val analysisOptions = remember {
        AnalysisAlgorithm.entries.map { HeaderOption(it, it.label, it.subtitle) }
    }

    Row(horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.End),
        verticalAlignment = Alignment.CenterVertically) {
        if (plugin.morvaniumDisabled()) {
            Box(Modifier.size(6.dp).background(skin.error, CircleShape))
            BasicText("未开启 Morvanium", style = skin.sub.copy(color = skin.muted), maxLines = 1,
                overflow = TextOverflow.Ellipsis)
        }
        Chip("自动选歌", selected = songs != null, compact = true, enabled = !closing) {
            dialog = HeaderDialog.Songs
        }
        Chip("自动转场", selected = automatic != null, compact = true, enabled = !closing) {
            dialog = HeaderDialog.Transitions
        }
        Chip("曲库", compact = true, quiet = true, enabled = !closing) { dialog = HeaderDialog.Library }
        Chip("密钥", compact = true, quiet = true, enabled = !closing) { MainPlugin.configureGemini() }
        HeaderAlgorithmMenuButton(
            symbol = MaterialSymbol.Route,
            menuTitle = if (automatic == null) "规划算法" else "选择本地算法将关闭 Gemini 自动转场",
            options = mixOptions,
            selected = algorithm.takeIf { automatic == null }
        ) { next ->
            runCatching { plugin.selectAlgorithm(next) }.onFailure {
                WorkshopApi.ui.toast("规划算法保存失败", WorkshopApi.Ui.ToastType.Error)
            }
        }
        HeaderAlgorithmMenuButton(
            symbol = MaterialSymbol.GraphicEq,
            menuTitle = "音频分析算法",
            options = analysisOptions,
            selected = analysis
        ) { next ->
            runCatching { plugin.selectAnalysisAlgorithm(next) }.onFailure {
                WorkshopApi.ui.toast("音频分析算法保存失败", WorkshopApi.Ui.ToastType.Error)
            }
        }
        DataManagementAction(plugin)
        plugin.updates?.let { AutoMixAboutAction(plugin.pluginContext.pluginVersion, it) }
    }

    if (closing) return
    val close: () -> Unit = { dialog = null }
    when (dialog) {
        HeaderDialog.Songs -> SongSelectionDialog(plugin, songs, close)
        HeaderDialog.Transitions -> AutomaticTransitionDialog(plugin, automatic, close)
        HeaderDialog.Library -> LibraryDialog(editor, recommendations, close)
        null -> Unit
    }
}

@Composable
private fun LibraryDialog(editor: EditorLibraryState, state: RecommendationState, close: () -> Unit) {
    val plugin = editor.plugin
    val dimensions by plugin.recommendationDimensions.collectAsState()
    var showPairs by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf(false) }
    val index = state.index
    EditorDialog("管理曲库", close) {
        Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (state.message.isNotBlank()) Label(state.message, small = true)
            if (index == null) {
                Label("请先选择可读取的起始歌曲并等待曲库载入。", small = true)
            } else {
                Label("已分析 ${state.ready} / ${index.songs.size} 首")
                AnalysisBar(state.ready, index.songs.size)
                if (index.skipped > 0) Label("已跳过 ${index.skipped} 首无法读取的歌曲。", small = true)
                val remaining = index.songs.size - state.ready
                if (state.running != null) AnalysisProgress(state)
                else if (remaining > 0) {
                    Label("优先分析起始歌曲、接下来的队列和所选歌单。确认前可查看完整清单。", small = true)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        for (count in listOf(10, 50, remaining).filter { it <= remaining }.distinct()) {
                            Chip(if (count == remaining) "剩余全部" else "$count 首", compact = true) {
                                state.request(count)
                                close()
                            }
                        }
                    }
                }
                Label("Gemini Embedding 2 · MP3 48 kHz 立体声，128 kbps。每首只补齐缺少的首尾片段。", small = true)
            }
            SaltDivider()
            Label("手动推荐的向量维度")
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for (size in EmbeddingIndex.sizes) {
                    EqualPresetTile("$size 维", dimensions == size, Modifier.weight(1f)) {
                        error = runCatching { plugin.selectRecommendationDimensions(size) }.isFailure
                    }
                }
            }
            Label("只在本机重新匹配。自动选歌始终使用完整的 3072 维向量。", small = true)
            if (error) Label("维度保存失败，请重试。", small = true, color = LocalSkin.current.error)
            if (index != null && state.ready >= 2) {
                Chip(if (showPairs) "收起推荐曲对" else "发现其他组合", compact = true, selected = showPairs) {
                    showPairs = !showPairs
                }
                if (showPairs) RecommendedPairs(editor, index, state.ready, dimensions, close)
            }
        }
        AboutActionButton("完成", onClick = close)
    }
}

@Composable
private fun RecommendedPairs(
    editor: EditorLibraryState, index: EmbeddingIndex, ready: Int, dimensions: Int, close: () -> Unit
) {
    var results by remember(index, dimensions) { mutableStateOf<List<EmbeddingIndex.Match>?>(null) }
    LaunchedEffect(index, dimensions, ready) {
        results = runInterruptible(Dispatchers.Default) { index.rank(true, dimensions) }
    }
    Label("选择曲对会同时更换两条轨道，播放队列保持不变。", small = true)
    if (results == null) Label("正在匹配…", small = true)
    else if (results.isNullOrEmpty()) Label("暂无匹配的曲对。", small = true)
    for (match in results.orEmpty()) {
        Column(Modifier.fillMaxWidth().clip(LocalSkin.current.smallShape).background(LocalSkin.current.surface)
            .clickable {
                editor.query = ""
                editor.showPair(EditorPair(match.a, match.b))
                editor.selectTab("recommend")
                close()
            }.padding(10.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            PickerSong(match.a, editor.covers, detail = "起始 · ${match.a.artist}")
            PickerSong(match.b, editor.covers, detail = "接入 · ${match.b.artist}")
        }
    }
}

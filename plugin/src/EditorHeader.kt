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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.moriafly.salt.ui.SaltTheme
import com.moriafly.salt.ui.popup.PopupMenuItem
import com.xuncorp.spw.workshop.api.WorkshopApi

private data class HeaderOption<T>(val value: T, val title: String, val subtitle: String)

@Composable
private fun <T> HeaderAlgorithmMenuButton(
    symbol: MaterialSymbol,
    menuTitle: String,
    options: List<HeaderOption<T>>,
    selected: T,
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
        val current = options.first { it.value == selected }
        MaterialSymbolButton(
            symbol = symbol,
            enabled = !closing,
            buttonSize = 40.dp,
            iconSize = 20.dp,
            active = expanded,
            contentDesc = "$menuTitle，当前为${current.title}"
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
                        style = LocalSkin.current.type.secondary.copy(
                            color = colors.subText,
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

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun EditorHeaderActions(
    editor: EditorLibraryState, recommendations: RecommendationState, onKeyRequired: (Boolean) -> Unit
) {
    val skin = LocalSkin.current
    val plugin = editor.plugin
    val algorithm by plugin.algorithm.collectAsState()
    val analysis by plugin.analysisAlgorithm.collectAsState()
    val automatic by plugin.automatic.collectAsState()
    val closing = LocalAutoMixPageClosing.current
    var showLibrary by remember { mutableStateOf(false) }
    LaunchedEffect(closing) { if (closing) showLibrary = false }

    val cacheOnly = plugin.automaticPreferences.collectAsState().value.cacheOnly
    val mode = when {
        automatic != null -> TransitionMode.Gemini
        algorithm == MixAlgorithm.Spotify -> TransitionMode.G
        else -> TransitionMode.J
    }
    val mixOptions = remember(cacheOnly) {
        val info = if (cacheOnly) "自动生成 AI 过渡已关闭" else "使用 Google AI Studio 密钥"
        listOf(
            HeaderOption(TransitionMode.J, "J 算法", "原版低频平衡过渡"),
            HeaderOption(TransitionMode.G, "G 算法", "多特征与短时响度规划"),
            HeaderOption(TransitionMode.Gemini, "Gemini", info)
        )
    }
    val analysisOptions = remember {
        AnalysisAlgorithm.entries.map { HeaderOption(it, it.label, it.subtitle) }
    }

    Row(horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.End),
        verticalAlignment = Alignment.CenterVertically) {
        if (plugin.morvaniumDisabled()) {
            Box(Modifier.size(6.dp).background(skin.error, CircleShape))
            BasicText("Morvanium 已关闭", style = skin.type.secondary.copy(color = skin.muted), maxLines = 1,
                overflow = TextOverflow.Ellipsis)
        }
        TooltipArea(tooltip = {
            BasicText(
                MaterialSymbol.LibraryMusic.label,
                Modifier.background(skin.popupBackground(), skin.smallShape)
                    .border(1.dp, skin.line, skin.smallShape).padding(8.dp),
                style = skin.type.secondary.copy(color = skin.text)
            )
        }) {
            MaterialSymbolButton(
                symbol = MaterialSymbol.LibraryMusic,
                enabled = !closing,
                buttonSize = 40.dp,
                iconSize = 20.dp
            ) { showLibrary = true }
        }
        HeaderAlgorithmMenuButton(
            symbol = MaterialSymbol.Route,
            menuTitle = "过渡算法",
            options = mixOptions,
            selected = mode
        ) { next ->
            runCatching { plugin.selectAlgorithm(next) }.onSuccess { selected ->
                onKeyRequired(!selected)
            }.onFailure {
                WorkshopApi.ui.toast("过渡算法保存失败", WorkshopApi.Ui.ToastType.Error)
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
        plugin.updates?.let { AutoMixAboutAction(plugin, it) }
    }

    if (showLibrary && !closing) {
        CompositionLocalProvider(LocalIndication provides FocusOnlyIndication(skin.accent)) {
            LibraryDialog(editor, recommendations) { showLibrary = false }
        }
    }
}

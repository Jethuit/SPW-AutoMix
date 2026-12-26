@file:OptIn(
    androidx.compose.runtime.InternalComposeApi::class,
    androidx.compose.ui.ExperimentalComposeUiApi::class,
    com.moriafly.salt.ui.UnstableSaltUiApi::class,
    com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class
)
package automix

import androidx.compose.foundation.background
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
import androidx.compose.ui.unit.sp
import com.moriafly.salt.ui.SaltTheme
import com.moriafly.salt.ui.popup.PopupMenuItem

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

@Composable
internal fun EditorHeaderActions(
    skin: Skin,
    plugin: MainPlugin,
    algorithm: MixAlgorithm,
    analysisAlgorithm: AnalysisAlgorithm
) {
    val automatic by plugin.automatic.collectAsState()
    val status by plugin.automaticStatus.collectAsState()
    var configure by remember { mutableStateOf(false) }
    val closing = LocalAutoMixPageClosing.current
    LaunchedEffect(closing) { if (closing) configure = false }
    if (configure && !closing) AutomaticTransitionDialog(plugin, automatic) { configure = false }
    val mixOptions = remember(automatic, status) {
        listOf<HeaderOption<MixAlgorithm?>>(
            HeaderOption(MixAlgorithm.Original, MixAlgorithm.Original.label, "原版低频平衡过渡"),
            HeaderOption(MixAlgorithm.Spotify, MixAlgorithm.Spotify.label, "多特征与短时响度规划"),
            HeaderOption(MixAlgorithm.Fusion, "本地 AI", "本机规划转场，不上传音频"),
            HeaderOption(null, "Gemini 自动转场", if (automatic == null) "配置上传范围和每日上限" else status)
        )
    }
    val analysisOptions = remember {
        AnalysisAlgorithm.entries.map { HeaderOption(it, it.label, it.subtitle) }
    }
    Row(
        horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.End),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (plugin.morvaniumDisabled()) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(Modifier.size(6.dp).background(skin.error, CircleShape))
                BasicText(
                    "未开启 Morvanium",
                    style = skin.sub.copy(color = skin.muted),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        HeaderAlgorithmMenuButton(
            symbol = MaterialSymbol.Route,
            menuTitle = "规划算法",
            options = mixOptions,
            selected = algorithm.takeIf { automatic == null },
            onSelect = { next ->
                if (next == null) configure = true
                else runCatching { plugin.selectAlgorithm(next) }.onFailure {
                    com.xuncorp.spw.workshop.api.WorkshopApi.ui.toast("规划算法保存失败",
                        com.xuncorp.spw.workshop.api.WorkshopApi.Ui.ToastType.Error)
                }
            }
        )
        HeaderAlgorithmMenuButton(
            symbol = MaterialSymbol.GraphicEq,
            menuTitle = "音频分析算法",
            options = analysisOptions,
            selected = analysisAlgorithm,
            onSelect = { next -> runCatching { plugin.selectAnalysisAlgorithm(next) } }
        )
        DataManagementAction(plugin)
        plugin.updates?.let { AutoMixAboutAction(plugin.pluginContext.pluginVersion, it) }
    }
}

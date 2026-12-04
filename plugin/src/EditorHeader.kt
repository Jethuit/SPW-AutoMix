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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.moriafly.salt.ui.SaltTheme
import com.moriafly.salt.ui.Text as SaltText
import androidx.compose.ui.window.PopupProperties
import com.moriafly.salt.ui.popup.PopupMenu
import com.moriafly.salt.ui.popup.PopupMenuDefaults
import com.moriafly.salt.ui.popup.PopupMenuMaterial
import com.moriafly.salt.ui.popup.PopupMenuItem
import com.moriafly.salt.ui.screen.BasicScreenDefaults
import kotlinx.coroutines.*
import kotlin.math.*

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
            PopupMenu(
                expanded = true,
                onDismissRequest = { expanded = false },
                modifier = Modifier.width(264.dp),
                properties = PopupProperties(focusable = true, dismissOnBackPress = true, dismissOnClickOutside = true),
                style = PopupMenuDefaults.style(material = PopupMenuMaterial.Glass),
                popupPositionProvider = position,
                scrollable = false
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
internal fun EditorHeader(
    skin: Skin,
    plugin: MainPlugin,
    onBack: (() -> Unit)?,
    actions: @Composable RowScope.() -> Unit = {}
) {
    val algorithm by plugin.algorithm.collectAsState()
    val analysisAlgorithm by plugin.analysisAlgorithm.collectAsState()
    val mixOptions = remember {
        listOf(
            HeaderOption(MixAlgorithm.Original, MixAlgorithm.Original.label, "原版低频平衡过渡"),
            HeaderOption(MixAlgorithm.Spotify, MixAlgorithm.Spotify.label, "多特征与短时响度规划")
        )
    }
    val analysisOptions = remember {
        AnalysisAlgorithm.entries.map { HeaderOption(it, it.label, it.subtitle) }
    }
    Row(
        Modifier
            .fillMaxWidth()
            .height(56.dp)
            .padding(start = if (onBack != null) 12.dp else 16.dp, end = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (onBack != null) {
                BasicScreenDefaults.BackButton(
                    onBack = onBack,
                    modifier = Modifier.semantics { contentDescription = "返回" }
                )
            }
            SaltText(
                "AutoMix",
                fontSize = 24.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        Row(
            Modifier.weight(1f),
            horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.End),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (plugin.morvaniumDisabled()) {
                Row(
                    Modifier.weight(1f, fill = false),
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
            actions()
            HeaderAlgorithmMenuButton(
                symbol = MaterialSymbol.Route,
                menuTitle = "规划算法",
                options = mixOptions,
                selected = algorithm,
                onSelect = { next -> runCatching { plugin.selectAlgorithm(next) } }
            )
            HeaderAlgorithmMenuButton(
                symbol = MaterialSymbol.GraphicEq,
                menuTitle = "音频分析算法",
                options = analysisOptions,
                selected = analysisAlgorithm,
                onSelect = { next -> runCatching { plugin.selectAnalysisAlgorithm(next) } }
            )
            plugin.updates?.let { AutoMixAboutAction(plugin.pluginContext.pluginVersion, it) }
        }
    }
}

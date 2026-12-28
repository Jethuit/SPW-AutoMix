@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class, com.moriafly.salt.ui.UnstableSaltUiApi::class)

package automix

import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.awt.Desktop
import java.net.URI
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun AutoMixAboutAction(plugin: MainPlugin, updates: AutoMixUpdates) {
    val skin = LocalSkin.current
    val closing = LocalAutoMixPageClosing.current
    var showAbout by remember { mutableStateOf(false) }
    val notice by updates.notice.collectAsState()
    val hasUpdate = notice.available != null
    LaunchedEffect(closing) {
        if (closing) showAbout = false
    }

    Box(Modifier.size(40.dp)) {
        MaterialSymbolButton(
            symbol = MaterialSymbol.Info,
            enabled = !closing,
            buttonSize = 40.dp,
            iconSize = 20.dp,
            contentDesc = if (hasUpdate) "关于 AutoMix，有可用更新" else "关于 AutoMix"
        ) {
            showAbout = true
        }
        if (hasUpdate) {
            Box(Modifier.align(Alignment.TopEnd).padding(top = 6.dp, end = 6.dp)
                .size(6.dp).background(skin.accent, CircleShape))
        }
    }

    if (showAbout && !closing) {
        AutoMixAboutDialog(plugin, notice, onClose = { showAbout = false },
            onCheck = updates::checkManually, onToggle = updates::setEnabled)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AboutInfoRow(leading: @Composable () -> Unit, trailing: @Composable () -> Unit) {
    FlowRow(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Row(Modifier.padding(end = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            leading()
        }
        trailing()
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AutoMixAboutDialog(
    plugin: MainPlugin,
    notice: AutoMixUpdateNotice,
    onClose: () -> Unit,
    onCheck: () -> Unit,
    onToggle: (Boolean) -> Unit,
) {
    val skin = LocalSkin.current
    val scope = rememberCoroutineScope()
    var openingLink by remember { mutableStateOf(false) }
    var linkError by remember { mutableStateOf(false) }

    fun openLink(uri: URI) {
        if (openingLink) return
        openingLink = true
        linkError = false
        scope.launch {
            try {
                linkError = withContext(Dispatchers.IO) {
                    runCatching { Desktop.getDesktop().browse(uri) }.isFailure
                }
            } finally {
                openingLink = false
            }
        }
    }

    val checkedTime = remember(notice.checkedAt) {
        if (notice.checkedAt > 0) DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
            .withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(notice.checkedAt))
        else "尚无记录"
    }
    val available = notice.available
    val status = when {
        notice.checking -> "正在检查…"
        notice.checkError != null -> "检查失败"
        available != null -> "有可用更新 v${available.version}"
        notice.result is AutoMixReleaseCheck.Current -> "已是最新版本"
        notice.result == AutoMixReleaseCheck.NoRelease -> "暂无正式版本"
        else -> "尚未检查"
    }
    val statusColor = when {
        notice.checking -> skin.muted
        notice.checkError != null -> skin.error
        available != null -> skin.accent
        else -> skin.text
    }
    EditorDialog(
        title = "关于 AutoMix", close = onClose,
        titleAction = { Label("v${plugin.pluginContext.pluginVersion.removePrefix("v")}", small = true) },
        footerStart = {
            DialogButton("检查更新", enabled = !notice.checking, onClick = onCheck)
            DialogButton("前往下载", enabled = !openingLink) {
                openLink(available?.releasePage ?: URI("$AUTO_MIX_RELEASES/latest"))
            }
        },
        actions = { DialogButton("关闭", style = DialogButtonStyle.Primary, onClick = onClose) }
    ) {
        AboutInfoRow(leading = {
            Label("作者", color = skin.muted)
            Label("Jethuit")
        }) {
            Label("QQ交流群：1051086957")
        }
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            FlowRow(
                Modifier.weight(1f),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                DialogButton("项目主页 ↗", enabled = !openingLink, style = DialogButtonStyle.Link) {
                    openLink(URI(AUTO_MIX_PROJECT))
                }
                DialogButton("问题反馈 ↗", enabled = !openingLink, style = DialogButtonStyle.Link) {
                    openLink(URI("$AUTO_MIX_PROJECT/issues"))
                }
                DialogButton("开源许可", enabled = !openingLink, style = DialogButtonStyle.Link) {
                    openLink(URI("$AUTO_MIX_PROJECT/blob/HEAD/LICENSE"))
                }
            }
            DialogButton("使用文档", enabled = !openingLink, style = DialogButtonStyle.Primary) {
                openLink(userGuidePage)
            }
        }
        DialogSectionDivider()
        CompositionLocalProvider(LocalIndication provides FocusOnlyIndication(skin.accent)) {
            DialogSettingRow("自动检查更新", notice.enabled, enabled = notice.ready,
                description = "每天检查一次，检查失败时不打扰", change = onToggle)
        }
        AboutInfoRow(leading = {
            Label("上次成功检查：$checkedTime", color = skin.muted)
        }) {
            Label(status, color = statusColor)
        }
        if (!notice.checking) notice.checkError?.let { Label(it, small = true, color = skin.error) }
        if (notice.preferenceError) Label("更新设置无法保存或读取，请重试。", small = true, color = skin.error)
        if (linkError) Label("无法打开浏览器。", small = true, color = skin.error)
        if (!plugin.configEmbedded) {
            DialogSectionDivider()
            Label("当前 SPW 无法在模组配置页显示以下设置，可在这里修改。", small = true)
            ModSettings(plugin)
        }
    }
}

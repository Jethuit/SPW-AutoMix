@file:OptIn(com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class)
package automix

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun AutomaticTransitionDialog(plugin: MainPlugin, current: AutomaticSettings?, close: () -> Unit) {
    val skin = LocalSkin.current
    val status by plugin.automaticStatus.collectAsState()
    val initial = current ?: AutomaticSettings()
    var sections by remember { mutableStateOf(initial.sections) }
    var limit by remember { mutableStateOf(initial.dailyLimit.toString()) }
    var used by remember { mutableStateOf<Int?>(null) }
    var hasKey by remember { mutableStateOf<Boolean?>(null) }
    var error by remember { mutableStateOf(false) }
    val cap = limit.toIntOrNull()?.takeIf { it in 0..10000 }
    LaunchedEffect(status) {
        withContext(Dispatchers.IO) {
            used = runCatching { plugin.worker.automaticUsage() }.getOrNull()
            hasKey = runCatching { plugin.geminiKeys.exists() }.getOrDefault(false)
        }
    }
    fun save(settings: AutomaticSettings?) {
        try {
            plugin.selectAlgorithm(MixAlgorithm.Fusion, settings)
            close()
        } catch (_: Exception) {
            error = true
        }
    }
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        val shape = skin.largeShape
        Column(Modifier.widthIn(max = 460.dp).fillMaxWidth().heightIn(max = 540.dp).clip(shape)
            .background(skin.popupBackground()).border(1.dp, skin.line, shape)
            .verticalScroll(rememberScrollState()).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            BasicText("Gemini 自动转场", style = skin.main.copy(color = skin.text, fontWeight = FontWeight.SemiBold))
            val sub = skin.sub.copy(color = skin.muted)
            BasicText("播放时为下一首自动选用推荐方案。优先用已保存的转场，来不及或分析失败时沿用本地方案。", style = sub)
            if (current != null) BasicText(status, style = skin.sub.copy(color = skin.accent))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Chip("只分析首尾", selected = !sections) { sections = false }
                Chip("允许跨段", selected = sections) { sections = true }
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                BasicText("每日自动请求上限", style = skin.main.copy(color = skin.text))
                BasicTextField(limit, { value ->
                    if (value.length <= 5 && value.all { it in '0'..'9' }) limit = value
                }, singleLine = true, textStyle = skin.main.copy(color = skin.text), cursorBrush = SolidColor(skin.accent),
                    modifier = Modifier.width(76.dp).border(1.dp, if (cap == null) skin.error else skin.line, shape).padding(8.dp))
                BasicText("今天已用 ${used ?: "—"} 次", style = sub)
            }
            BasicText("按本机日期计数，失败请求也计入。填 0 只用缓存。", style = sub)
            if (cap == null) BasicText("请输入 0 到 10000 的整数。", style = skin.sub.copy(color = skin.error))
            if (cap != null && cap > 0) {
                val scope = if (sections) "首尾和中段，每对最多 4 次" else "首尾，每对最多 1 次"
                BasicText("缓存不足时自动向 Google 上传${scope}请求，每次两首歌各最多 28 秒，可能消耗额度。请仅用于有权上传的音乐。", style = sub)
                if (hasKey == false) {
                    AboutActionButton("未保存密钥 · 去配置", link = true) {
                        close()
                        MainPlugin.configureGemini()
                    }
                }
            }
            if (error) BasicText("设置保存失败，请重试。", style = skin.sub.copy(color = skin.error))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (current != null) AboutActionButton("改用本地 AI") { save(null) }
                Spacer(Modifier.weight(1f))
                AboutActionButton("取消", onClick = close)
                AboutActionButton(if (current == null) "开启" else "保存", primary = true,
                    enabled = cap != null && (cap == 0 || hasKey == true)) {
                    if (cap != null) save(AutomaticSettings(cap, sections))
                }
            }
        }
    }
}

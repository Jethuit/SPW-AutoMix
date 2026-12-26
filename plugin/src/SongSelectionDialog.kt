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
internal fun SongSelectionDialog(plugin: MainPlugin, current: SongSettings?, close: () -> Unit) {
    val skin = LocalSkin.current
    val status by plugin.songStatus.collectAsState()
    var fill by remember { mutableStateOf((current?.uploadLimit ?: 0) > 0) }
    var limit by remember { mutableStateOf((current?.uploadLimit?.takeIf { it > 0 } ?: 20).toString()) }
    var used by remember { mutableStateOf<Int?>(null) }
    var hasKey by remember { mutableStateOf<Boolean?>(null) }
    var error by remember { mutableStateOf(false) }
    val cap = if (fill) limit.toIntOrNull()?.takeIf { it in 1..10000 } else 0
    LaunchedEffect(status, fill) {
        if (fill) withContext(Dispatchers.IO) {
            used = runCatching { plugin.worker.embeddingUsage() }.getOrNull()
            hasKey = runCatching { plugin.geminiKeys.exists() }.getOrDefault(false)
        }
    }
    fun save(next: SongSettings?) {
        try {
            plugin.selectSongs(next)
            close()
        } catch (_: Exception) {
            error = true
        }
    }
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        val shape = skin.largeShape
        val sub = skin.sub.copy(color = skin.muted)
        Column(Modifier.widthIn(max = 460.dp).fillMaxWidth().heightIn(max = 540.dp).clip(shape)
            .background(skin.popupBackground()).border(1.dp, skin.line, shape)
            .verticalScroll(rememberScrollState()).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            BasicText("自动选歌", style = skin.main.copy(color = skin.text, fontWeight = FontWeight.SemiBold))
            BasicText("用当前歌曲的结尾，在已建库歌曲中找开头最相似的一首。待播队列里有就前移，没有就插入下一首。原歌单不变。", style = sub)
            if (current != null) BasicText(status, style = skin.sub.copy(color = skin.accent))
            SwitchTile(skin.accent, "自动补建当前歌曲", checked = fill, modifier = Modifier.fillMaxWidth()) {
                fill = !fill
            }
            if (fill) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    BasicText("每日补建请求上限", style = skin.main.copy(color = skin.text))
                    BasicTextField(limit, { text ->
                        if (text.length <= 5 && text.all { it in '0'..'9' }) limit = text
                    }, singleLine = true, textStyle = skin.main.copy(color = skin.text), cursorBrush = SolidColor(skin.accent),
                        modifier = Modifier.width(76.dp).border(1.dp, if (cap == null) skin.error else skin.line, shape).padding(8.dp))
                    BasicText("今天已用 ${used ?: "—"} 次", style = sub)
                }
                if (cap == null) BasicText("请输入 1 到 10000 的整数。", style = skin.sub.copy(color = skin.error))
                BasicText("向 Google Embedding 2 发送当前歌曲缺少的首尾片段，每段最多 20 秒，每首最多 2 次。只用于有权上传的音乐。", style = sub)
                BasicText("按本机日期单独计数，失败也计入。额度不足时沿用队列。", style = sub)
                if (hasKey == false) AboutActionButton("未保存密钥 · 去配置", link = true) {
                    close()
                    MainPlugin.configureGemini()
                }
            } else {
                BasicText("仅在本机匹配。当前歌曲未建库时沿用队列，可点右上角「曲库」手动分析。", style = sub)
            }
            if (error) BasicText("设置保存失败，请重试。", style = skin.sub.copy(color = skin.error))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (current != null) AboutActionButton("关闭自动选歌") { save(null) }
                Spacer(Modifier.weight(1f))
                AboutActionButton("取消", onClick = close)
                AboutActionButton(if (current == null) "开启" else "保存", primary = true,
                    enabled = cap != null && (!fill || hasKey == true)) {
                    if (cap != null) save(SongSettings(cap))
                }
            }
        }
    }
}

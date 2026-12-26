@file:OptIn(com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class)
package automix

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale

@Composable
internal fun EditorDialog(title: String, close: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    val skin = LocalSkin.current
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(Modifier.widthIn(max = 464.dp).fillMaxWidth().heightIn(max = 580.dp).clip(skin.largeShape)
            .background(skin.popupBackground()).border(1.dp, skin.line, skin.largeShape).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            BasicText(title, style = skin.main.copy(color = skin.text, fontWeight = FontWeight.SemiBold))
            content()
        }
    }
}

@Composable
internal fun AnalysisBar(done: Int, total: Int) {
    val skin = LocalSkin.current
    val fraction = (done.toFloat() / total.coerceAtLeast(1)).coerceIn(0f, 1f)
    Box(Modifier.fillMaxWidth().height(5.dp).clip(skin.smallShape).background(skin.line)) {
        Box(Modifier.fillMaxHeight().fillMaxWidth(fraction).background(skin.accent))
    }
}

@Composable
internal fun AnalysisProgress(state: RecommendationState) {
    val batch = state.running ?: return
    val done = state.completed
    val current = batch.clips.getOrNull(done)
    val song = batch.songs.firstOrNull { it.head === current || it.tail === current }
    val skin = LocalSkin.current
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) { Label("正在准备推荐 · $done / ${batch.clips.size} 段") }
            Chip("停止", compact = true, quiet = true, click = state::stop)
        }
        AnalysisBar(done, batch.clips.size)
        if (song != null) BasicText("正在分析《${song.item.title}》", style = skin.sub.copy(color = skin.muted),
            maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
internal fun ConfirmAnalysis(plugin: MainPlugin, batch: AnalysisBatch, cancel: () -> Unit, confirm: (String?) -> Unit) {
    val skin = LocalSkin.current
    var hasKey by remember { mutableStateOf<Boolean?>(null) }
    var token by remember { mutableStateOf("") }
    var details by remember { mutableStateOf(false) }
    LaunchedEffect(plugin) {
        hasKey = withContext(Dispatchers.IO) { runCatching { plugin.geminiKeys.exists() }.getOrDefault(false) }
    }
    // 128 kbit/s audio plus the base64 expansion of the JSON payload.
    val mb = String.format(Locale.ROOT, "%.1f", batch.audioMs * 16.0 * 4 / 3 / 1_000_000)
    val count = batch.clips.size
    EditorDialog("分析 ${batch.songs.size} 首歌曲", cancel) {
        Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Label("将歌曲开头或结尾的缺失片段发送至 Google，用于生成推荐。每段最多 20 秒，请只分析有权上传的音乐。", small = true)
            Label("$count 段音频  ·  约 $mb MB  ·  最多 $count 次请求")
            Label("手动分析会消耗 API 额度，不受自动补建的每日上限限制。", small = true)
            Chip(if (details) "收起歌曲列表" else "查看歌曲列表", compact = true) { details = !details }
            if (details) {
                LazyColumn(Modifier.fillMaxWidth().heightIn(max = 150.dp)) {
                    items(batch.songs.size) { i ->
                        val song = batch.songs[i]
                        val part = when {
                            song.head.vector != null -> "结尾"
                            song.tail.vector != null -> "开头"
                            else -> "首尾"
                        }
                        Row(Modifier.fillMaxWidth().padding(vertical = 5.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            BasicText("${i + 1}. ${song.item.title} · ${song.item.artist}", Modifier.weight(1f),
                                style = skin.sub.copy(color = skin.text))
                            Label(part, small = true)
                        }
                    }
                }
            }
            if (hasKey == false) {
                Label("Gemini API Key · 仅本次使用", small = true)
                BasicTextField(token, { token = it.trim() }, singleLine = true,
                    visualTransformation = PasswordVisualTransformation(), cursorBrush = SolidColor(skin.accent),
                    textStyle = skin.main.copy(color = skin.text),
                    modifier = Modifier.fillMaxWidth().border(1.dp, skin.line, skin.smallShape)
                        .padding(8.dp).semantics { contentDescription = "临时 Gemini API Key" })
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
            AboutActionButton("取消", onClick = cancel)
            AboutActionButton("确认分析", primary = true, enabled = hasKey == true || token.isNotBlank()) {
                confirm(token.ifBlank { null })
                token = ""
            }
        }
    }
}

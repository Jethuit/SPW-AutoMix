@file:OptIn(com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class)
package automix

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale

@Composable
internal fun AnalysisBar(done: Int, total: Int, track: Color = LocalSkin.current.line) {
    val skin = LocalSkin.current
    val fraction = (done.toFloat() / total.coerceAtLeast(1)).coerceIn(0f, 1f)
    Box(Modifier.fillMaxWidth().height(5.dp).clip(skin.smallShape).background(track)) {
        Box(Modifier.fillMaxHeight().fillMaxWidth(fraction).background(skin.accent))
    }
}

@Composable
internal fun AnalysisProgress(state: RecommendationState) {
    val manual = state.manual ?: return
    val status = manual.status
    val batch = status.batch
    if (batch == null && status.message.isBlank()) return
    val skin = LocalSkin.current
    var showSkipped by remember(status.revision) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (batch != null) {
            val done = status.completed
            val title = if (status.paused) "批量分析已暂停" else "批量分析"
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) { Label("$title $done/${batch.clips.size}段") }
                Chip("停止", compact = true, quiet = true, click = manual::stop)
            }
            AnalysisBar(done, batch.clips.size)
            val clip = batch.clips.getOrNull(done)
            if (!status.paused && clip != null) {
                val song = batch.songs.firstOrNull { clip in it.clips }
                if (song != null) {
                    BasicText("正在分析《${song.item.title}》 ${clip.part.label}",
                        style = skin.type.secondary.copy(color = skin.muted),
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        if (status.message.isNotBlank()) {
            Label(status.message, small = true)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (status.skipped.isNotEmpty()) {
                    Chip("查看跳过的歌曲", compact = true, quiet = true) { showSkipped = true }
                }
                if (status.paused) {
                    Chip("继续分析", compact = true, primary = true, click = manual::resume)
                } else {
                    Chip("知道了", compact = true, quiet = true, click = manual::dismiss)
                }
            }
        }
    }
    if (showSkipped && status.skipped.isNotEmpty()) {
        val close = { showSkipped = false }
        EditorDialog("已跳过${status.skipped.size}首歌曲", close, actions = {
            DialogButton("关闭", style = DialogButtonStyle.Tinted, onClick = close)
        }) {
            Label("文件发生变化或音频无法读取、编码。请检查文件后重新预览分析列表。", small = true)
            val scroll = rememberLazyListState()
            Box(Modifier.fillMaxWidth().heightIn(max = 360.dp)) {
                LazyColumn(Modifier.fillMaxWidth().padding(end = 16.dp), state = scroll) {
                    items(status.skipped.size) { index ->
                        Label("${index + 1}. ${status.skipped[index]}")
                    }
                }
                if (scroll.canScrollForward || scroll.canScrollBackward) {
                    Box(Modifier.matchParentSize()) {
                        VerticalScrollbar(rememberScrollbarAdapter(scroll), Modifier.align(Alignment.CenterEnd).fillMaxHeight(),
                            style = dialogScrollbarStyle())
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun AnalysisSongList(batch: AnalysisBatch) {
    val skin = LocalSkin.current
    val scroll = rememberLazyListState()
    Box(Modifier.fillMaxWidth().heightIn(max = 150.dp)) {
        LazyColumn(Modifier.fillMaxWidth().padding(end = 16.dp), state = scroll) {
            items(batch.songs.size) { index ->
                val song = batch.songs[index]
                val title = "${song.item.title}\u2002${song.item.artist}"
                val parts = (listOf(song.head) + song.body + song.tail)
                    .filter { it.vector == null }
                    .joinToString("、") { it.part.label }
                    .ifEmpty { "已完成，将跳过" }
                Row(
                    Modifier.fillMaxWidth().padding(vertical = 5.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Box(Modifier.weight(1f)) {
                        TooltipArea(tooltip = {
                            BasicText(
                                title,
                                Modifier.widthIn(max = 360.dp).background(skin.popupBackground(), skin.smallShape)
                                    .border(1.dp, skin.line, skin.smallShape).padding(8.dp),
                                style = skin.type.secondary.copy(color = skin.text)
                            )
                        }) {
                            BasicText(
                                "${index + 1}. $title",
                                style = skin.type.secondary.copy(color = skin.text),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                    BasicText(parts, Modifier.weight(1f), style = skin.type.secondary.copy(color = skin.muted))
                }
            }
        }
        if (scroll.canScrollForward || scroll.canScrollBackward) {
            Box(Modifier.matchParentSize()) {
                VerticalScrollbar(
                    adapter = rememberScrollbarAdapter(scroll),
                    modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight()
                        .semantics { contentDescription = "分析歌曲列表滚动条" },
                    style = dialogScrollbarStyle()
                )
            }
        }
    }
}

@Composable
internal fun ConfirmAnalysis(plugin: MainPlugin, batch: AnalysisBatch, cancel: () -> Unit, confirm: (String?) -> Unit) {
    val skin = LocalSkin.current
    var hasKey by remember { mutableStateOf<Boolean?>(null) }
    var token by remember { mutableStateOf("") }
    var details by remember { mutableStateOf(true) }
    LaunchedEffect(plugin) {
        hasKey = withContext(Dispatchers.IO) { runCatching { plugin.geminiKeys.exists() }.getOrDefault(false) }
    }
    // 128 kbit/s audio plus the base64 expansion of the JSON payload.
    val mb = String.format(Locale.ROOT, "%.1f", batch.audioMs * 16.0 * 4 / 3 / 1_000_000)
    val count = batch.clips.size
    EditorDialog("分析${batch.songs.size}首歌曲", cancel, actions = {
        DialogButton("取消", style = DialogButtonStyle.Outline, onClick = cancel)
        DialogButton("上传片段并分析", style = DialogButtonStyle.Primary, enabled = hasKey == true || token.isNotBlank()) {
            confirm(token.ifBlank { null })
            token = ""
        }
    }) {
        BasicText("只将缺少的开头、主体和结尾片段发给 Google。每首最多4段，每段最多20秒。请只分析有权上传的音乐。",
            style = skin.type.paragraphText.copy(color = skin.muted))
        Label("${count}段音频\u2002约${mb}MB\u2002最多${count}次请求")
        Label("手动分析会消耗 API 额度，不计入自动分析的每日上限。分析期间后台任务暂停。", small = true)
        DialogButton(if (details) "收起歌曲列表" else "查看歌曲列表") { details = !details }
        if (details) AnalysisSongList(batch)
        if (hasKey == false) {
            Label("Gemini API Key\u2002仅本次使用", small = true)
            BasicTextField(token, { token = it.trim() }, singleLine = true,
                visualTransformation = PasswordVisualTransformation(), cursorBrush = SolidColor(skin.accent),
                textStyle = skin.type.body.copy(color = skin.text),
                modifier = Modifier.fillMaxWidth().border(1.dp, skin.line, skin.smallShape)
                    .padding(8.dp).semantics { contentDescription = "临时 Gemini API Key" })
        }
    }
}

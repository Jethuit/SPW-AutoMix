@file:OptIn(
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class,
    com.moriafly.salt.ui.UnstableSaltUiApi::class,
    com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class
)
package automix

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.moriafly.salt.ui.SaltTheme
import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint.MediaItem
import kotlinx.coroutines.*
import java.util.Locale

@Composable
internal fun LibraryMatchPanel(
    worker: Worker, anchor: MediaItem, next: MediaItem?, library: List<MediaItem>,
    covers: PlaylistCoverStore, onPin: () -> Unit, select: (MediaItem, MediaItem) -> Unit
) {
    Label("找下一首")
    val revision by worker.analysisRevision.collectAsState()
    val automaticRevision by worker.automaticIndexRevision.collectAsState()
    key(anchor.id, anchor.path, library, revision, automaticRevision) {
        MatchControls(worker, anchor, next, library, covers, onPin, select)
    }
}

@Composable
private fun MatchControls(
    worker: Worker, anchor: MediaItem, next: MediaItem?, library: List<MediaItem>,
    covers: PlaylistCoverStore, onPin: () -> Unit, select: (MediaItem, MediaItem) -> Unit
) {
    val scope = rememberCoroutineScope()
    var index by remember { mutableStateOf<EmbeddingIndex?>(null) }
    var refresh by remember { mutableStateOf(0) }
    var message by remember { mutableStateOf("") }
    var scanning by remember { mutableStateOf<Job?>(null) }
    var done by remember { mutableStateOf(0) }
    var limit by remember { mutableStateOf(10) }
    var single by remember { mutableStateOf(false) }
    var confirming by remember { mutableStateOf(false) }
    var settings by remember { mutableStateOf(false) }
    var password by remember { mutableStateOf("") }
    var all by remember { mutableStateOf(false) }
    var dimensions by remember { mutableStateOf(EmbeddingIndex.DIMENSIONS) }

    LaunchedEffect(refresh) {
        try {
            index = worker.libraryIndex(anchor, library)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            message = (e as? GeminiFailure)?.message ?: "无法读取曲库索引。"
        }
    }
    val current = index
    if (message.isNotBlank()) Label(message, small = true)
    if (current == null) {
        if (message.isBlank()) Label("正在读取本机索引…", small = true)
        return
    }
    // load() always places the anchor first. Never replace an already complete anchor with another song.
    val first = current.songs.first()
    val batch = remember(current, single, limit) {
        if (single) listOf(first.head, first.tail).filter { it.vector == null }
        else current.pending(limit)
    }
    val ready = remember(current) { current.songs.count { it.ready } }
    val skipped = if (current.skipped > 0) " · 跳过 ${current.skipped} 首" else ""
    Label("MP3 索引 $ready / ${current.songs.size} 首$skipped · 只在本机匹配")
    val running = scanning
    if (running != null) {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Label("正在处理 $done/${batch.size} 段", small = true)
            Chip("停止", compact = true) { running.cancel() }
        }
        Label("离开选歌页或更换起始歌曲会停止分析，已完成的片段会保留。", small = true)
        return
    }
    if (confirming) {
        val target = if (single) "只分析《${anchor.title}》" else {
            val count = minOf(limit, current.songs.size - ready)
            "补齐 $count 首歌，优先当前歌曲，其余按曲库顺序"
        }
        Label("$target。向 Google Embedding 2 上传 ${batch.size} 段首尾音频（MP3 48 kHz 立体声 128 kbps），每段最多 20 秒，最多 ${batch.size} 次请求，可能消耗额度。")
        if (ready == 0) Label("旧版 WAV 向量保留，匹配只用新建的 MP3 索引。", small = true)
        Label("已配置密钥可留空，或输入临时 Gemini API Key", small = true)
        BasicTextField(
            value = password, onValueChange = { password = it.trim() }, singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            textStyle = SaltTheme.textStyles.sub.copy(color = SaltTheme.colors.text),
            cursorBrush = SolidColor(SaltTheme.colors.highlight),
            modifier = Modifier.fillMaxWidth().border(1.dp, SaltTheme.colors.stroke, SaltTheme.shapes.small).padding(8.dp)
        )
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Chip("确认上传", primary = true, compact = true) {
                if (scanning != null) return@Chip
                onPin()
                val token = password.ifBlank { null }
                password = ""
                confirming = false
                message = ""
                done = 0
                scanning = scope.launch {
                    try {
                        val failed = worker.indexClips(current, batch, token) { done = it }
                        message = if (failed == 0) "本批已完成。" else "有 $failed 段无法解码，已跳过。"
                    } catch (e: CancellationException) {
                        message = "已停止。已完成的片段可以复用。"
                        throw e
                    } catch (e: GeminiFailure) {
                        message = e.message.orEmpty()
                    } finally {
                        scanning = null
                        index = null
                        single = false
                        refresh++
                    }
                }
            }
            Chip("取消", compact = true) { password = ""; confirming = false; single = false }
        }
        return
    }
    if (!all && !first.ready) {
        Label("《${anchor.title}》还没分析。可以只分析这首，或在上面手选下一首。")
    } else if (!all && ready < 2) {
        Label("还需要分析至少一首其他歌曲，也可以直接手选下一首。")
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (!all && !first.ready) {
            Chip("只分析这首…", compact = true, primary = true) { single = true; confirming = true }
        }
        Chip(if (settings) "收起设置" else "曲库与设置", compact = true) { settings = !settings }
        if (ready >= 2) {
            Chip(if (all) "返回找下一首" else "发现其他组合", compact = true) { all = !all }
        }
    }
    if (settings || ready < 2) {
        if (ready < current.songs.size) {
            Label("批量分析未完成的歌曲", small = true)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                for (n in listOf(10, 50, Int.MAX_VALUE)) {
                    Chip(if (n == Int.MAX_VALUE) "全部" else "$n 首", compact = true, selected = limit == n) { limit = n }
                }
                Chip("查看上传范围", compact = true) { single = false; confirming = true }
            }
        }
        if (settings) {
            Label("匹配维度 · 切换时不上传", small = true)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                for (size in listOf(768, 1536, 3072)) {
                    Chip("$size 维", selected = dimensions == size, compact = true) { dimensions = size }
                }
            }
        }
    }
    if (ready < 2 || (!all && !first.ready)) return
    var results by remember(current, all, dimensions) { mutableStateOf<List<EmbeddingIndex.Match>?>(null) }
    LaunchedEffect(current, all, dimensions) {
        results = null
        val discover = all
        val size = dimensions
        results = runInterruptible(Dispatchers.Default) { current.rank(discover, size) }
    }
    Label(if (all) "已分析歌曲中的组合 · 选择会同时更换两首歌" else "接在《${anchor.title}》之后")
    Label("按尾段与开头的相似度排序，越接近 1 越相似。转场效果请试听。", small = true)
    val ranked = results
    if (ranked == null) Label("正在本地匹配…", small = true)
    else if (ranked.isEmpty()) Label("没有可用组合，请增加已分析的歌曲。", small = true)
    else for (match in ranked) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically) {
            val rank = if (match === ranked.first()) "最相似" else "相似度"
            val score = String.format(Locale.ROOT, "%s %.3f", rank, match.similarity)
            if (all) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    PickerSong(match.a, covers, detail = "起始曲 · ${match.a.artist}")
                    PickerSong(match.b, covers, detail = "下一首 · ${match.b.artist}")
                    Label(score, small = true)
                }
            } else {
                val artist = match.b.artist.takeIf { it.isNotBlank() }
                PickerSong(match.b, covers, Modifier.weight(1f), listOfNotNull(score, artist).joinToString(" · "))
            }
            val chosen = anchor.id == match.a.id && next?.id == match.b.id
            val action = if (chosen) "已选" else if (all) "选这对" else "接这首"
            Chip(action, selected = chosen, compact = true) { select(match.a, match.b) }
        }
    }
}

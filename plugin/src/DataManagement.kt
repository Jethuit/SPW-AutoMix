@file:OptIn(com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class)
package automix

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.*
import java.awt.FileDialog
import java.awt.Frame
import java.nio.file.Path
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

@Composable
internal fun DataManagementAction(plugin: MainPlugin) {
    val closing = LocalAutoMixPageClosing.current
    var show by remember { mutableStateOf(false) }
    LaunchedEffect(closing) { if (closing) show = false }
    MaterialSymbolButton(MaterialSymbol.Storage, enabled = !closing, buttonSize = 40.dp, iconSize = 20.dp) {
        show = true
    }
    if (show && !closing) DataManagementDialog(plugin) { show = false }
}

@Composable
private fun DataManagementDialog(plugin: MainPlugin, close: () -> Unit) {
    val skin = LocalSkin.current
    val scope = rememberCoroutineScope()
    val worker = remember { plugin.worker }
    val cache = remember(worker) { plugin.uiCache }
    val plans by plugin.plans.collectAsState()
    var storage by remember { mutableStateOf<StorageInfo?>(null) }
    var message by remember { mutableStateOf("") }
    var failed by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var confirmClear by remember { mutableStateOf(false) }

    fun perform(task: suspend () -> String) {
        if (busy) return
        busy = true
        failed = false
        message = "处理中…"
        scope.launch {
            try {
                message = task()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                failed = true
                message = failure.message ?: "操作失败"
            } finally {
                busy = false
            }
        }
    }

    suspend fun refresh() {
        storage = withContext(Dispatchers.IO) { worker.storageInfo() }
    }

    LaunchedEffect(worker) {
        perform {
            refresh()
            ""
        }
    }
    Dialog(onDismissRequest = { if (!busy) close() }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        val shape = skin.largeShape
        Column(Modifier.widthIn(max = 480.dp).fillMaxWidth().heightIn(max = 540.dp).clip(shape)
            .background(skin.popupBackground()).border(1.dp, skin.line, shape)
            .verticalScroll(rememberScrollState()).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            BasicText("数据管理", style = skin.main.copy(color = skin.text, fontWeight = FontWeight.SemiBold))
            BasicText("手动方案 · ${plans.size} 组", style = skin.main.copy(color = skin.text))
            BasicText("导入时跳过已有曲对。导出的 JSON 包含歌曲路径，请妥善保管。",
                style = skin.sub.copy(color = skin.muted))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                AboutActionButton("导入方案", enabled = !busy && !confirmClear) {
                    val file = chooseFile(false) ?: return@AboutActionButton
                    perform {
                        withContext(Dispatchers.IO) {
                            val result = plugin.importPlans(file)
                            plugin.recoverSavedPairs(plugin.uiCache.library, worker)
                            result
                        }
                    }
                }
                AboutActionButton("导出方案", enabled = plans.isNotEmpty() && !busy && !confirmClear) {
                    val file = chooseFile(true) ?: return@AboutActionButton
                    perform {
                        withContext(Dispatchers.IO) { plugin.exportPlans(file) }
                        "已导出到 $file"
                    }
                }
            }
            val info = storage
            if (info == null) {
                BasicText(if (failed) "暂时无法统计占用" else "正在统计…", style = skin.sub.copy(color = skin.muted))
            } else {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    BasicText("缓存与运行环境 · ${formatBytes(info.total)}", Modifier.weight(1f), style = skin.main.copy(color = skin.text))
                    AboutActionButton("刷新", enabled = !busy && !confirmClear, link = true) {
                        perform {
                            refresh()
                            ""
                        }
                    }
                }
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    StorageRow("分析数据库 · ${info.tracks} 首", info.database)
                    StorageRow("数据库日志与共享内存", info.journal)
                    StorageRow("历史分析缓存", info.history)
                    StorageRow("宿主索引", info.hostIndex)
                    StorageRow("AI 运行环境", info.runtime)
                }
            }
            BasicText(if (confirmClear) "将清空分析、曲库向量和自动转场缓存。保留手动方案、设置和今日计数。已开启 Gemini 自动转场时，播放可能重新上传音频。"
                else "启动时自动回收已有替代结果的旧缓存和闲置运行环境。保留失联歌曲的分析结果。",
                style = skin.sub.copy(color = if (confirmClear) skin.error else skin.muted))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (confirmClear) {
                    AboutActionButton("取消", enabled = !busy) { confirmClear = false }
                    AboutActionButton("确认清空", enabled = !busy, primary = true) {
                        perform {
                            withContext(NonCancellable) {
                                withContext(Dispatchers.IO) { worker.clearAnalysis() }
                                cache.clearAnalysis()
                            }
                            confirmClear = false
                            refresh()
                            "分析缓存已清空"
                        }
                    }
                } else {
                    AboutActionButton("清理旧数据", enabled = !busy) {
                        perform {
                            val before = withContext(Dispatchers.IO) { worker.storageInfo().total }
                            worker.pruneAnalysisCache(force = true)
                            refresh()
                            val freed = before - checkNotNull(storage).total
                            if (freed > 0L) "已释放 ${formatBytes(freed)}" else "清理完成，暂无可释放空间"
                        }
                    }
                    AboutActionButton("清空分析缓存", enabled = !busy) { confirmClear = true }
                    Spacer(Modifier.weight(1f))
                    AboutActionButton("关闭", enabled = !busy, primary = true, onClick = close)
                }
            }
            if (message.isNotBlank()) BasicText(message, style = skin.sub.copy(color = if (failed) skin.error else skin.muted))
        }
    }
}

private fun formatBytes(bytes: Long) = when {
    bytes >= 1024L * 1024 -> "%.1f MiB".format(bytes / 1048576.0)
    bytes >= 1024L -> "%.1f KiB".format(bytes / 1024.0)
    else -> "$bytes B"
}

@Composable
private fun StorageRow(label: String, bytes: Long) {
    val skin = LocalSkin.current
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        BasicText(label, Modifier.weight(1f), style = skin.sub.copy(color = skin.muted))
        BasicText(formatBytes(bytes), style = skin.sub.copy(color = skin.text))
    }
}

private fun chooseFile(export: Boolean): Path? {
    val dialog = FileDialog(null as Frame?, if (export) "导出 AutoMix 方案" else "导入 AutoMix 方案",
        if (export) FileDialog.SAVE else FileDialog.LOAD)
    return try {
        val stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
        dialog.file = if (export) "AutoMix-$stamp.json" else "*.json"
        dialog.isVisible = true
        dialog.files.firstOrNull()?.toPath()
    } finally {
        dialog.dispose()
    }
}

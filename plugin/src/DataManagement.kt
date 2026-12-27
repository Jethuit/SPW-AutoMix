@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class, com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class)
package automix

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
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
    if (confirmClear) {
        val cancel = { if (!busy) confirmClear = false }
        EditorDialog("清空分析缓存？", cancel, actions = {
            DialogButton("取消", style = DialogButtonStyle.Outline, enabled = !busy, onClick = cancel)
            DialogButton("确认清空", style = DialogButtonStyle.Danger, enabled = !busy) {
                perform {
                    withContext(NonCancellable) {
                        withContext(Dispatchers.IO) { worker.clearAnalysis() }
                        plugin.manualAnalysis?.cacheCleared()
                        cache.clearAnalysis()
                    }
                    confirmClear = false
                    refresh()
                    "分析缓存已清空"
                }
            }
        }) {
            Label("将清空分析结果、曲库向量和所有 AI 过渡预设。", color = skin.error)
            if (plugin.manualAnalysis?.status?.batch != null) {
                Label("清空后本次批量分析将停止，无法继续。", color = skin.error)
            }
            Label("已保存的过渡、设置和今日自动分析计数会保留。")
            Label("开启自动分析或 Gemini 自动过渡后，播放或在编辑器选歌可能重新上传音频。", small = true)
            if (message.isNotBlank()) Label(message, small = true, color = if (failed) skin.error else skin.muted)
        }
        return
    }
    EditorDialog(
        title = "数据管理", close = { if (!busy) close() },
        footerStart = {
            DialogButton("清理旧数据", enabled = !busy) {
                perform {
                    val before = withContext(Dispatchers.IO) { worker.storageInfo().total }
                    worker.pruneAnalysisCache(force = true)
                    refresh()
                    val freed = before - checkNotNull(storage).total
                    if (freed > 0L) "已释放${formatBytes(freed)}" else "清理完成，暂无可释放空间"
                }
            }
            DialogButton("清空分析缓存", style = DialogButtonStyle.Danger, enabled = !busy) {
                message = ""
                confirmClear = true
            }
        },
        actions = { DialogButton("关闭", style = DialogButtonStyle.Outline, enabled = !busy, onClick = close) }
    ) {
        DialogSectionTitle("手动方案") { Label("${plans.size}组") }
        Label("导入时跳过已有曲对。导出的 JSON 包含歌曲路径，请妥善保管。", small = true)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            DialogButton("导入方案", enabled = !busy) {
                val file = chooseFile(false) ?: return@DialogButton
                perform {
                    withContext(Dispatchers.IO) {
                        val result = plugin.importPlans(file)
                        plugin.recoverSavedPairs(plugin.uiCache.library, worker)
                        result
                    }
                }
            }
            DialogButton("导出方案", enabled = plans.isNotEmpty() && !busy) {
                val file = chooseFile(true) ?: return@DialogButton
                perform {
                    withContext(Dispatchers.IO) { plugin.exportPlans(file) }
                    "已导出到 $file"
                }
            }
        }
        DialogSectionDivider()
        DialogSectionTitle("缓存与运行环境") {
            DialogButton("刷新", style = DialogButtonStyle.Link, enabled = !busy) {
                perform {
                    refresh()
                    ""
                }
            }
        }
        val info = storage
        if (info == null) {
            Label(if (failed) "暂时无法统计占用" else "正在统计…", small = true)
        } else {
            DialogInfoRow("分析数据库\u2002${info.tracks}首", formatBytes(info.database))
            DialogInfoRow("数据库日志与共享内存", formatBytes(info.journal))
            DialogInfoRow("历史分析缓存", formatBytes(info.history))
            DialogInfoRow("宿主索引", formatBytes(info.hostIndex))
            DialogInfoRow("AI 运行环境", formatBytes(info.runtime))
            DialogSectionTitle("总计") {
                BasicText(formatBytes(info.total), style = skin.type.dialogSection.copy(color = skin.text))
            }
        }
        Label("启动时自动回收已有替代结果的旧缓存和闲置运行环境。保留失联歌曲的分析结果。", small = true)
        if (message.isNotBlank()) Label(message, small = true, color = if (failed) skin.error else skin.muted)
    }
}

private fun formatBytes(bytes: Long) = when {
    bytes >= 1024L * 1024 -> "%.1fMiB".format(bytes / 1048576.0)
    bytes >= 1024L -> "%.1fKiB".format(bytes / 1024.0)
    else -> "${bytes}B"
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

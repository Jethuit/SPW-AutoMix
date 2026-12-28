package automix

import androidx.compose.runtime.*
import kotlinx.coroutines.*

/** One confirmed batch per plugin activation, independent of editor composition. */
internal class ManualLibraryAnalysis(
    private val worker: Worker,
    private val scope: CoroutineScope,
    private val onSuccess: (Int) -> Unit = {}
) {
    data class Status(
        val batch: AnalysisBatch? = null,
        val completed: Int = 0,
        val paused: Boolean = false,
        val message: String = "",
        val skipped: List<String> = emptyList(),
        val revision: Int = 0
    )

    var status by mutableStateOf(Status())
        private set
    private var job: Job? = null
    private var closed = false
    private var temporaryKey: String? = null

    @Synchronized
    fun start(batch: AnalysisBatch, key: String?) {
        if (closed || status.batch != null) return
        if (batch.revision != worker.analysisRevision.value) {
            status = Status(message = "分析缓存已清空，请重新预览分析列表。", revision = status.revision + 1)
            return
        }
        temporaryKey = key
        worker.manualIndexing.value = true
        status = Status(batch, revision = status.revision)
        AutoMixLog.info("批量分析开始 片段=${batch.clips.size}")
        runBatch(batch)
    }

    @Synchronized
    fun resume() {
        val batch = status.batch ?: return
        if (closed || !status.paused || job != null) return
        if (batch.revision != worker.analysisRevision.value) {
            cacheCleared()
            return
        }
        status = status.copy(paused = false, message = "")
        AutoMixLog.info("批量分析继续 已处理=${status.completed}")
        runBatch(batch)
    }

    private fun runBatch(batch: AnalysisBatch) {
        val offset = status.completed
        val key = temporaryKey
        val task = scope.async(start = CoroutineStart.LAZY) {
            val remaining = batch.clips.subList(offset, batch.clips.size)
            worker.indexClips(batch.revision, remaining, key) { done ->
                status = status.copy(completed = offset + done)
            }
        }
        job = task
        task.invokeOnCompletion { cause -> finish(batch, cause) }
        task.start()
    }

    @Synchronized
    private fun finish(batch: AnalysisBatch, cause: Throwable?) {
        job = null
        if (closed) return
        if (batch.revision != worker.analysisRevision.value) {
            end("分析缓存已清空，批量分析已停止。")
            return
        }
        val progress = "已处理${status.completed}/${batch.clips.size}段"
        val missing = batch.clips.asSequence().take(status.completed)
            .filter { it.vector == null }.map { it.source }.toSet()
        val skipped = batch.songs.filter { it.head.source in missing }.map {
            listOf(it.item.title, it.item.artist).filter(String::isNotBlank).joinToString("\u2002")
        }
        val message = when (cause) {
            null -> {
                AutoMixLog.info("批量分析完成 $progress 跳过歌曲=${skipped.size}")
                if (skipped.isEmpty()) {
                    end("")
                    onSuccess(batch.songs.size)
                    return
                }
                "批量分析结束，已跳过${skipped.size}首无法处理的歌曲。"
            }
            is CancellationException -> {
                AutoMixLog.info("批量分析用户停止 $progress")
                "已停止，$progress。已完成的片段已保留。"
            }
            is Worker.EmbeddingRequestFailure -> {
                AutoMixLog.info("批量分析请求失败，等待继续 $progress")
                // Keep automatic indexing suspended so it cannot retry the failed clip.
                status = status.copy(paused = true, message = cause.message.orEmpty(), skipped = skipped)
                return
            }
            else -> {
                AutoMixLog.info("批量分析失败 $progress")
                val reason = (cause as? GeminiFailure)?.message ?: "分析失败，请稍后重试。"
                "$reason $progress。已完成的片段已保留。"
            }
        }
        end(message, skipped)
    }

    private fun end(message: String, skipped: List<String> = emptyList()) {
        temporaryKey = null
        status = Status(message = message, skipped = skipped, revision = status.revision + 1)
        worker.manualIndexing.value = false
    }

    @Synchronized
    fun cacheCleared() {
        val batch = status.batch
        if (batch != null && batch.revision != worker.analysisRevision.value) {
            if (job != null) job?.cancel() else end("分析缓存已清空，批量分析已停止。")
        }
    }

    @Synchronized
    fun dismiss() {
        if (status.batch == null) status = Status(revision = status.revision)
    }

    @Synchronized
    fun stop() {
        if (status.paused) {
            AutoMixLog.info("批量分析用户停止 已处理=${status.completed}")
            end("已停止，已完成的片段已保留。", status.skipped)
        } else {
            job?.cancel()
        }
    }

    @Synchronized
    fun shutdown() {
        closed = true
        temporaryKey = null
        if (status.batch != null) {
            AutoMixLog.info("批量分析因插件停用结束 已处理=${status.completed}")
            job?.cancel()
        }
    }
}

package automix

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.coroutineContext

/** Scoped to the displayed pair. An automatic choice never creates a draft or starts playback. */
internal class EditorAutomaticTransition {
    var result by mutableStateOf<GeneratedTransitions?>(null)
        private set
    // Cards can be visible without changing the waveform or the selected algorithm.
    var plan by mutableStateOf<Plan?>(null)
        private set
    var status by mutableStateOf<String?>(null)
        private set
    var busy by mutableStateOf(false)
        private set
    var needsKey by mutableStateOf(false)
        private set
    var skipped by mutableStateOf(false)

    fun replacePresets(options: GeneratedTransitions) {
        require(options.candidates.isNotEmpty())
        result = options
        needsKey = false
        skipped = false
        status = null
    }

    suspend fun restoreCards(worker: Worker, pair: PairSnapshotKey, gains: PreviewGains, sections: Boolean) {
        if (result != null) return
        val cached = try {
            worker.cachedPresets(pair, gains, sections)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            AutoMixLog.failure("读取过渡预设", failure)
            return
        }
        if (result == null) result = cached
    }

    suspend fun load(
        worker: Worker, pair: PairSnapshotKey, settings: AutomaticSettings,
        gains: PreviewGains, isCurrent: () -> Boolean, awaitIdle: suspend () -> Unit
    ) {
        val context = coroutineContext
        val revision = worker.analysisRevision.value
        fun ensureCurrent() {
            context.ensureActive()
            if (skipped || !isCurrent() || revision != worker.analysisRevision.value) {
                throw CancellationException("自动过渡设置已变更")
            }
        }

        ensureCurrent()
        val previous = result
        needsKey = false
        status = if (settings.cacheOnly) "正在查找 AI 缓存…" else "正在准备 AI 过渡…"
        busy = true
        try {
            val selected = previous ?: worker.automaticTransitions(
                pair.pathA, pair.pathB, pair.analysis, gains, AutomaticRequest(settings, ::ensureCurrent)
            ) { status = it }
            if (selected == null) {
                needsKey = true
                status = null
                return
            }
            status = "AI 过渡已准备好，等待试听或编辑结束"
            awaitIdle()
            ensureCurrent()
            if (result !== previous) return
            result = selected
            plan = selected.candidates.first().plan
            status = null
        } catch (cancelled: CancellationException) {
            status = null
            throw cancelled
        } catch (failure: Exception) {
            status = when {
                failure is GeminiFailure && failure.rateLimited -> "Gemini 密钥均受限，使用 G 算法"
                failure is GeminiFailure -> "${failure.message}已改用 G 算法。"
                failure is java.net.SocketTimeoutException -> "Gemini 请求超时，使用 G 算法"
                failure is java.net.UnknownHostException || failure is java.net.ConnectException ->
                    "无法连接 Gemini，使用 G 算法"
                else -> "过渡分析失败，使用 G 算法"
            }
            if (failure !is GeminiFailure) AutoMixLog.failure("编辑器自动过渡", failure)
        } finally {
            busy = false
        }
    }
}

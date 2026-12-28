@file:OptIn(
    androidx.compose.foundation.ExperimentalFoundationApi::class,
    com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class
)

package automix

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.TooltipArea
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint.MediaItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import org.jetbrains.skia.Image as SkiaImage

// Observe the editor's validated index once, including the current playback upload.
// Neither drawing a handle nor scrolling past it starts an analysis.
internal class QueueVectors(
    val index: EmbeddingIndex?,
    private val active: String?,
    private val failed: Set<String>,
    private val uploaded: Set<String>
) {
    enum class Status(val label: String) {
        Ready("已分析"), Missing("待分析"), Working("分析中"), Failed("分析失败"), Skipped("无需分析"), Unknown("暂无数据")
    }

    fun status(clip: EmbeddingIndex.Clip?): Status = when {
        clip == null -> Status.Unknown
        clip.vector != null || clip.id in uploaded -> Status.Ready
        clip.id == active -> Status.Working
        clip.id in failed -> Status.Failed
        else -> Status.Missing
    }
}

@Composable
internal fun rememberQueueVectors(worker: Worker, state: RecommendationState): QueueVectors {
    val active by worker.analyzingClip.collectAsState()
    val failed by worker.failedClips.collectAsState()
    val uploaded by worker.automaticClips.collectAsState()
    val index = state.index
    return remember(index, active, failed, uploaded, state.completed) {
        QueueVectors(index, active, failed, uploaded)
    }
}

@Composable
internal fun AnalysisHandle(vectors: QueueVectors, track: MediaItem, enabled: Boolean, emphasized: Boolean) {
    val skin = LocalSkin.current
    val song = vectors.index?.byPath?.get(normPathStr(track.path))
    val top = vectors.status(song?.head)
    val bottom = vectors.status(song?.tail)
    val middle = when {
        song == null -> listOf(QueueVectors.Status.Unknown)
        song.body.isEmpty() -> listOf(QueueVectors.Status.Skipped)
        else -> song.body.map { vectors.status(it) }
    }
    val heading = buildString {
        append(if (enabled) "拖动调整歌曲位置" else "当前无法调整顺序")
        if (song == null) {
            append(if (vectors.index == null) "\n正在读取向量曲库…" else "\n暂无可用的曲库数据")
        }
    }
    val rows = remember(song, top, middle, bottom) {
        buildList {
            if (song == null) return@buildList
            add(EmbeddingIndex.Part.Head.label to top.label)
            if (song.body.isEmpty()) add(EmbeddingIndex.Part.Middle.label to "歌曲较短，无需单独分析")
            for ((i, clip) in song.body.withIndex()) add(clip.part.label to middle[i].label)
            add(EmbeddingIndex.Part.Tail.label to bottom.label)
        }
    }
    TooltipArea(tooltip = { AnalysisHandleTooltip(heading, rows) }) {
        Box(
            Modifier.size(playlistHandleWidth, playlistHandleHeight).semantics {
                contentDescription = buildString {
                    append(heading)
                    for ((part, status) in rows) append("\n$part\u2002$status")
                }
            },
            contentAlignment = Alignment.CenterEnd
        ) {
            Canvas(Modifier.padding(end = 2.dp).size(16.dp, 14.dp)) {
                val stroke = (if (emphasized) 2.1.dp else 1.8.dp).toPx()
                fun segment(status: QueueVectors.Status, row: Int, left: Float = 0f, right: Float = size.width) {
                    val color = when (status) {
                        QueueVectors.Status.Ready -> if (skin.isDark) skin.success else Color(0xFF098262)
                        QueueVectors.Status.Working -> if (skin.isDark) Color(0xFF67BDFF) else Color(0xFF0878DF)
                        QueueVectors.Status.Failed -> if (skin.isDark) skin.warning else Color(0xFFBE6700)
                        QueueVectors.Status.Skipped -> skin.muted.copy(alpha = 0.32f)
                        QueueVectors.Status.Missing, QueueVectors.Status.Unknown -> skin.muted.copy(alpha = 0.64f)
                    }
                    val y = size.height * (row + 0.5f) / 3f
                    val inset = stroke / 2 + if (status == QueueVectors.Status.Skipped) size.width * 0.23f else 0f
                    drawLine(color, Offset(left + inset, y), Offset(right - inset, y), stroke, StrokeCap.Round)
                }
                segment(top, 0)
                if (middle.size == 2 && middle[0] != middle[1]) {
                    segment(middle[0], 1, right = size.width / 2 - 1.dp.toPx())
                    segment(middle[1], 1, left = size.width / 2 + 1.dp.toPx())
                } else {
                    segment(middle.first(), 1)
                }
                segment(bottom, 2)
            }
        }
    }
}

@Composable
private fun AnalysisHandleTooltip(heading: String, rows: List<Pair<String, String>>) {
    val skin = LocalSkin.current
    val style = skin.type.secondary.copy(color = skin.text)
    Column(
        Modifier.background(skin.popupBackground(), skin.smallShape)
            .border(1.dp, skin.line, skin.smallShape).padding(10.dp)
    ) {
        BasicText(heading, style = style)
        if (rows.isEmpty()) return@Column
        val measurer = rememberTextMeasurer()
        val partWidth = with(LocalDensity.current) {
            rows.maxOf { (part, _) -> measurer.measure(part, style, softWrap = false).size.width }.toDp()
        }
        for ((part, status) in rows) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                BasicText(part, Modifier.width(partWidth).alignByBaseline(), style = style)
                BasicText(status, Modifier.alignByBaseline(), style = style)
            }
        }
    }
}

internal data class QueueTransition(val label: String, val bars: Int? = null)

private val noPreset = QueueTransition("未生成")

internal data class CachedQueueTransition(
    val sources: Pair<DspTrackCache.Source, DspTrackCache.Source>,
    val presetRevision: Int,
    val transition: QueueTransition
)

// Owned by the playlist, not the recycled row. Only accessed on the UI thread.
internal class QueueTransitionCache {
    val entries = object : LinkedHashMap<PairSnapshotKey, CachedQueueTransition>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<PairSnapshotKey, CachedQueueTransition>) = size > 1024
    }
}

// Lazy rows are keyed by the outgoing queue entry. A move can change its successor
// without replacing that entry, so scope every result to both paths in order.
@Composable
internal fun queueTransition(
    plugin: MainPlugin, host: HostPlayback?, from: MediaItem, to: MediaItem,
    settings: AutomaticSettings, cache: QueueTransitionCache
): QueueTransition {
    val worker = plugin.worker
    val mode by plugin.analysisAlgorithm.collectAsState()
    val revision by worker.analysisRevision.collectAsState()
    val changed by worker.presetRevision.collectAsState()
    val generating by worker.generatingPair.collectAsState()
    val pair = PairSnapshotKey(pairKey(from.id, to.id), from.path, to.path, MixAlgorithm.Spotify, mode, revision)
    var cached by remember(pair, cache) { mutableStateOf(cache.entries[pair]?.transition ?: QueueTransition("…")) }
    LaunchedEffect(pair, cache, changed) {
        delay(100) // Skip rows that only pass through the viewport during fast scrolling.
        try {
            val sources = worker.presetSources(pair)
            val previous = cache.entries[pair]
            if (previous != null && previous.presetRevision == changed && previous.sources == sources) {
                cached = previous.transition
                return@LaunchedEffect
            }
            val gains = host?.replayGain?.read(from.id, to.id)?.gains ?: PreviewGains()
            val recommended = worker.cachedPresets(sources, mode, gains, settings.sections)?.candidates?.firstOrNull()
            val result = when {
                recommended != null && recommended.plan.fits(from.duration, to.duration) -> {
                    val bars = recommended.plan.bars
                    QueueTransition("${recommended.label}\u2002${bars}小节", bars)
                }
                else -> noPreset
            }
            cache.entries[pair] = CachedQueueTransition(sources, changed, result)
            cached = result
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            cache.entries.remove(pair)
            cached = QueueTransition("读取失败")
        }
    }
    return when {
        generating == (from.path to to.path) -> QueueTransition("生成中…")
        cached == noPreset && settings.cacheOnly -> QueueTransition("未生成\u2002自动生成已关闭")
        else -> cached
    }
}

private val geminiLogo by lazy {
    val bytes = Worker::class.java.getResourceAsStream("/automix-gemini.png")?.use { it.readBytes() }
    bytes?.let { SkiaImage.makeFromEncoded(it).use { image -> image.toComposeImageBitmap() } }
}

@Composable
internal fun GeminiMark() {
    geminiLogo?.let { Image(it, contentDescription = "Gemini", modifier = Modifier.size(15.dp)) }
}

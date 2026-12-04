@file:OptIn(
    androidx.compose.runtime.InternalComposeApi::class,
    androidx.compose.ui.ExperimentalComposeUiApi::class,
    com.moriafly.salt.ui.UnstableSaltUiApi::class,
    com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class
)
package automix

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint.MediaItem
import com.xuncorp.spw.workshop.api.WorkshopApi
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.*

internal val Plan.hasOverlap get() = !useHost && !noMix

internal fun planName(p: Plan): String = when {
    p.useHost -> "沿用 SPW"
    p.noMix -> "无过渡"
    else -> Plan.presets.firstOrNull { it.matches(p) }?.label ?: Plan.volumes[p.volume] ?: "自定义"
}

internal fun planSummary(p: Plan): String =
    if (p.hasOverlap) "${planName(p)} · ${p.bars} 小节" else planName(p)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PairWorkspace(
    plugin: MainPlugin,
    a: MediaItem,
    b: MediaItem,
    covers: PlaylistCoverStore,
    savedPlan: Plan?,
    algorithm: MixAlgorithm,
    analysisAlgorithm: AnalysisAlgorithm,
    writingPlans: MutableMap<String, PlanWrite>,
    onBack: (() -> Unit)?,
    onPinPair: () -> Unit,
    onTrackAnalyzed: (String, TrackAnalysisMetadata) -> Unit,
    playlistPanel: @Composable (() -> Unit) -> Unit
) {
    val scope = rememberCoroutineScope()
    val skin = LocalSkin.current
    val scroll = rememberScrollState()
    val host by plugin.hosts.collectAsState()
    val replayGain = host?.replayGain
    var auditionLoudness by remember(replayGain, a.id, b.id) { mutableStateOf(AuditionLoudness()) }
    val liveHighPass = host?.liveHighPass?.collectAsState()?.value == true
    val liveThreeBand = host?.liveThreeBand?.collectAsState()?.value == true
    val liveReverb = host?.liveReverb?.collectAsState()?.value == true
    val pageEntering = LocalAutoMixPageEntering.current
    val pageClosing = LocalAutoMixPageClosing.current
    val canCommitState by rememberUpdatedState(!pageEntering && !pageClosing)

    val planKey = pairKey(a.id, b.id)
    val history = remember(plugin.uiCache, planKey) {
        plugin.uiCache.editHistories[planKey] ?: TransitionEditHistory()
    }
    val snapshotKey = PairSnapshotKey(planKey, a.path, b.path, algorithm, analysisAlgorithm)
    val cachedPair = remember(plugin.uiCache, snapshotKey) { plugin.uiCache.pairCache[snapshotKey] }
    var analyzing by remember(snapshotKey) { mutableStateOf(cachedPair == null) }
    var rendering by remember { mutableStateOf(false) }
    var waveA by remember(planKey) { mutableStateOf(cachedPair?.waveA) }
    var waveB by remember(planKey) { mutableStateOf(cachedPair?.waveB) }
    var autoPlan by remember(snapshotKey) { mutableStateOf(cachedPair?.autoPlan) }
    var reasons by remember(snapshotKey) { mutableStateOf(cachedPair?.reasons.orEmpty()) }
    var openParam by remember { mutableStateOf<TransitionParameter?>(null) }
    var hoveredPlan by remember { mutableStateOf<Plan?>(null) }
    var showReasons by remember { mutableStateOf(false) }
    var task by remember { mutableStateOf<Job?>(null) }
    var isPlaying by remember { mutableStateOf(false) }
    var playheadSec by remember { mutableStateOf<Double?>(null) }
    val writingPlan = planKey in writingPlans
    val pendingPosition = remember { AtomicReference<Double?>(null) }
    val draft = plugin.drafts[planKey]
    val p = draft ?: savedPlan ?: autoPlan
    fun effectiveLengthMs(item: MediaItem, wave: TrackWaves?): Long {
        val decodedMs = wave?.duration?.takeIf { it > 0.0 }?.let { (it * 1000.0).roundToLong() }
        return when {
            decodedMs == null -> item.duration
            item.duration <= 0L -> decodedMs
            abs(item.duration - decodedMs) <= 2500L -> min(item.duration, decodedMs)
            else -> decodedMs
        }
    }
    val lengthA = effectiveLengthMs(a, waveA)
    val lengthB = effectiveLengthMs(b, waveB)
    val window = p?.window(lengthA, lengthB)
    val dirty = draft != null && draft != savedPlan
    var editError by remember(planKey) { mutableStateOf<String?>(null) }

    fun setOpenParameter(parameter: TransitionParameter?) {
        hoveredPlan = null
        openParam = parameter
    }

    fun currentEdit(): TransitionEdit {
        val plan = plugin.drafts[planKey] ?: plugin.plans.value[planKey] ?: autoPlan
        return TransitionEdit(plan, history.selection)
    }

    DisposableEffect(plugin, a.id, b.id) {
        onDispose {
            history.finishGesture(currentEdit())
            plugin.worker.stopPreview()
        }
    }

    LaunchedEffect(plugin, a.id, b.id, pageEntering, pageClosing) {
        if (pageEntering || pageClosing) return@LaunchedEffect
        while (true) {
            val running = plugin.worker.isPlaying()
            isPlaying = running
            playheadSec = if (running) plugin.worker.positionSeconds() else null
            delay(if (running) 33L else 180L)
        }
    }

    LaunchedEffect(snapshotKey) {
        task?.cancel()
        plugin.worker.stopPreview()
        rendering = false
        isPlaying = false
        playheadSec = null
        hoveredPlan = null
        analyzing = cachedPair == null
        editError = null
        try {
            val data = plugin.worker.analyzePair(a.path, b.path, algorithm)
            fun DspTrack.metadata(outgoing: Boolean): TrackAnalysisMetadata {
                val key = if (outgoing) profile.outroKey else profile.introKey
                val bpm = if (outgoing) profile.outroBpm else profile.introBpm
                return TrackAnalysisMetadata(bpm ?: profile.bpm, key?.name ?: profile.keyName, key?.camelot ?: profile.camelot)
            }
            fun DspTrack.displayWave(metadata: TrackAnalysisMetadata): TrackWaves {
                return TrackWaves(
                    peaks = waveform.peaks,
                    low = waveform.low,
                    mid = waveform.mid,
                    high = waveform.high,
                    beats = profile.beats,
                    downbeats = profile.downbeats,
                    duration = profile.duration,
                    lufs = profile.lufs,
                    keyLabel = metadata.keyLabel
                )
            }
            val metadataA = data.a.metadata(outgoing = true)
            val metadataB = data.b.metadata(outgoing = false)
            val nextWaveA = data.a.displayWave(metadataA)
            val nextWaveB = data.b.displayWave(metadataB)
            val snapshot = PairAnalysisSnapshot(nextWaveA, nextWaveB, data.recommendation.plan, data.recommendation.reasons)
            if (!canCommitState) snapshotFlow { canCommitState }.first { it }
            plugin.uiCache.pairCache[snapshotKey] = snapshot
            waveA = nextWaveA
            waveB = nextWaveB
            autoPlan = snapshot.autoPlan
            onTrackAnalyzed(a.path, metadataA)
            onTrackAnalyzed(b.path, metadataB)
            reasons = snapshot.reasons
            analyzing = false
            if (data.hasPendingBeats) {
                val (completeA, completeB) = data.completedTracks()
                if (!canCommitState) snapshotFlow { canCommitState }.first { it }
                val completedWaveA = completeA.displayWave(completeA.metadata(outgoing = true))
                val completedWaveB = completeB.displayWave(completeB.metadata(outgoing = false))
                waveA = completedWaveA
                waveB = completedWaveB
                plugin.uiCache.pairCache[snapshotKey] = snapshot.copy(waveA = completedWaveA, waveB = completedWaveB)
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            editError = e.cause?.message ?: e.message ?: "分析失败"
        } finally {
            analyzing = false
        }
    }

    fun stopAudition() {
        task?.cancel()
        task = null
        plugin.worker.stopPreview()
        isPlaying = false
        playheadSec = null
        rendering = false
    }

    LaunchedEffect(replayGain, a.id, b.id) {
        val balance = replayGain ?: return@LaunchedEffect
        var previous: Long? = null
        balance.revisions.collectLatest { revision ->
            if (previous != null && previous != revision) stopAudition()
            previous = revision
            val next = balance.read(a.id, b.id)
            auditionLoudness = next
        }
    }

    val isAutoMatch = autoPlan != null && p == autoPlan
    val matchedPreset = p?.let { current -> Plan.presets.firstOrNull { it.matches(current) } }
    val editingCustom = history.selection.custom
    val preferPresetId = history.selection.presetId
    val preferredPreset = preferPresetId?.let { id -> matchedPreset?.takeIf { it.id == id } }
    val isAutoSelected = !editingCustom && isAutoMatch && preferredPreset == null
    val activePresetId = when {
        editingCustom || isAutoSelected -> null
        preferredPreset != null -> preferredPreset.id
        else -> matchedPreset?.id
    }
    val isCustom = editingCustom || (!isAutoSelected && activePresetId == null)

    fun updateDraft(next: Plan?, saving: Boolean = false) {
        val baseline = plugin.plans.value[planKey] ?: autoPlan.takeIf {
            plugin.algorithm.value == algorithm && plugin.analysisAlgorithm.value == analysisAlgorithm
        }
        val draft = transitionDraft(next, baseline, saving)
        if (draft == null) plugin.drafts.remove(planKey)
        else plugin.drafts[planKey] = draft
    }

    fun applyPlan(next: Plan?) {
        stopAudition()
        updateDraft(next, saving = writingPlans[planKey] == PlanWrite.Save)
        editError = null
    }

    fun recordEdit(before: TransitionEdit, after: TransitionEdit) {
        if (before != after) {
            onPinPair()
            plugin.uiCache.editHistories[planKey] = history
            history.record(before, after)
        }
    }

    fun adjust(next: Plan, selection: TransitionSelection? = null) {
        val before = currentEdit()
        val after = TransitionEdit(next, selection ?: before.selection.afterManualChange(before.plan, next))
        recordEdit(before, after)
        if (next != before.plan) applyPlan(next)
    }

    fun restoreEdit(redo: Boolean) {
        val current = currentEdit()
        val restored = (if (redo) history.redo(current) else history.undo(current)) ?: return
        onPinPair()
        setOpenParameter(null)
        applyPlan(restored.plan)
    }

    fun startAudition(position: Double? = null) {
        val plan = p ?: return
        val mix = window ?: return
        pendingPosition.set(position)
        if ((position != null && plugin.worker.seekSeconds(position)) || rendering) {
            return
        }
        rendering = true
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val loudness = replayGain?.read(a.id, b.id) ?: AuditionLoudness()
                auditionLoudness = loudness
                plugin.worker.preview(a.path, b.path, plan, mix, loudness.gains, pendingPosition::get)
                isPlaying = plugin.worker.isPlaying()
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                val reason = e.cause?.message ?: e.message ?: e.javaClass.simpleName
                WorkshopApi.ui.toast("试听失败 · $reason", WorkshopApi.Ui.ToastType.Error)
            } finally {
                if (task === coroutineContext[Job]) {
                    rendering = false
                    task = null
                }
            }
        }
        task = job
        job.start()
    }

    fun toggleAudition() {
        if (plugin.worker.isPlaying() || rendering) {
            stopAudition()
        } else {
            startAudition()
        }
    }

    LaunchedEffect(pageClosing) {
        if (pageClosing) {
            history.finishGesture(currentEdit())
            setOpenParameter(null)
            stopAudition()
        }
    }

    val canSave = p != null && (p.useHost || p.noMix || window != null)
    val saveAction: @Composable () -> Unit = {
        if (p != null) {
            val saveLabel = when {
                writingPlan -> "写入中…"
                savedPlan == p -> "已保存"
                savedPlan != null -> "保存修改"
                else -> "保存"
            }
            Chip(saveLabel, primary = true, compact = true, enabled = !analyzing && !writingPlan && canSave && savedPlan != p) {
                if (planKey in writingPlans) return@Chip
                onPinPair()
                writingPlans[planKey] = PlanWrite.Save
                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        withContext(Dispatchers.IO) { plugin.save(a.id, b.id, p) }
                        editError = null
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        editError = e.message ?: "保存失败"
                    } finally {
                        updateDraft(plugin.drafts[planKey])
                        writingPlans.remove(planKey)
                    }
                }
            }
        }
    }

    val editActions: @Composable () -> Unit = {
        val ready = !analyzing && !writingPlan && !pageClosing
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            MaterialSymbolButton(MaterialSymbol.Undo, enabled = ready && history.canUndo) { restoreEdit(redo = false) }
            MaterialSymbolButton(MaterialSymbol.Redo, enabled = ready && history.canRedo) { restoreEdit(redo = true) }
            saveAction()
        }
    }

    @Composable
    fun WaveformPlaceholder(text: String, feedback: String? = null) {
        SaltCard {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Label(text, small = true)
                    feedback?.let { Label(it, small = true) }
                }
                editActions()
            }
        }
    }

    val draftLabel = "未保存修改".takeIf { dirty }
    val editFeedback = editError ?: draftLabel
    fun removeCurrentPair() {
        val saved = savedPlan ?: return
        if (planKey in writingPlans) return
        onPinPair()
        writingPlans[planKey] = PlanWrite.Delete
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                val beforeDelete = currentEdit()
                withContext(Dispatchers.IO) { plugin.remove(a.id, b.id) }
                val remainingDraft = plugin.drafts[planKey]?.takeUnless { it == saved }
                if (remainingDraft != null && remainingDraft != autoPlan) {
                    applyPlan(remainingDraft)
                } else {
                    val baseline = TransitionEdit(autoPlan, TransitionSelection())
                    recordEdit(beforeDelete, baseline)
                    applyPlan(baseline.plan)
                }
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                editError = failure.message ?: "删除失败"
            } finally {
                writingPlans.remove(planKey)
            }
        }
    }
    Column(Modifier.fillMaxSize()) {
        EditorHeader(
            skin = skin,
            plugin = plugin,
            onBack = onBack
        )

        Row(Modifier.weight(1f).fillMaxWidth()) {
            BoxWithConstraints(
                Modifier.weight(1f).fillMaxHeight(),
                contentAlignment = Alignment.TopCenter
            ) {
                val deckHeight = ((maxHeight - playerBarInset - 405.dp) / 2).coerceIn(104.dp, 164.dp)
                Column(
                    Modifier
                        .widthIn(max = 1100.dp)
                        .fillMaxWidth()
                        .verticalScroll(scroll)
                        .padding(start = 20.dp, end = 10.dp, top = 8.dp, bottom = 20.dp + playerBarInset),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                val wA = waveA
                val wB = waveB
                val waveformColorOverrides by plugin.waveformColors.collectAsState()
                val customWaveColors = waveformColorOverrides.forTheme(skin.isDark)
                if (p != null && wA != null && wB != null) {
                    val palette = remember(skin, customWaveColors) { stagePalette(skin, customWaveColors) }

                    // 1. Hero Panoramic Stage (Centered-box draggable minimap -> Track A -> Waveforms -> Track B).
                    if (p.useHost) {
                        WaveformPlaceholder("此曲对由 SPW 按播放器设置切换，可在 SPW 播放时试听。", editFeedback)
                    } else if (p.noMix) {
                        WaveformPlaceholder("无过渡效果。保存后，上一首播到曲尾，下一首从头开始。", editFeedback)
                    } else {
                        val shown = hoveredPlan ?: p
                        val shownWindow = shown.window(lengthA, lengthB)
                        val showsAuditionTiming = shown.duration == p.duration && shown.cueA == p.cueA && shown.cueB == p.cueB
                        DeckStage(
                            trackA = a,
                            trackB = b,
                            covers = covers,
                            waveA = wA,
                            waveB = wB,
                            deckHeight = deckHeight,
                            editFeedback = editFeedback,
                            plan = shown,
                            editPlan = p,
                            audibleWindow = shownWindow,
                            lengthA = lengthA,
                            lengthB = lengthB,
                            canAudition = window != null,
                            snapEnabled = p.snap,
                            emphasizedParameter = openParam?.takeIf { it.hasCurve },
                            playheadSec = { if (showsAuditionTiming) playheadSec else null },
                            previewMixStart = window?.previewOrigin ?: 0.0,
                            isPlaying = isPlaying,
                            rendering = rendering,
                            onToggleAudition = { toggleAudition() },
                            onUpdate = { next -> adjust(next) },
                            onEditStart = {
                                onPinPair()
                                history.beginGesture(currentEdit())
                            },
                            onEditEnd = { history.finishGesture(currentEdit()) },
                            onSeekPreview = { sec ->
                                window?.let { startAudition((it.previewOrigin + sec).coerceAtLeast(0.0)) }
                            },
                            customWaveColors = customWaveColors,
                            onPreviewWaveColor = { band, rgb ->
                                val next = plugin.waveformColors.value.withBand(skin.isDark, band, rgb)
                                plugin.previewWaveformColors(next)
                            },
                            onCommitWaveColor = { band, rgb ->
                                val next = plugin.waveformColors.value.withBand(skin.isDark, band, rgb)
                                plugin.previewWaveformColors(next)
                                scope.launch(Dispatchers.IO) { plugin.persistWaveformColors() }
                            },
                            editActions = editActions
                        )
                        // Keep the menu anchor stable while hovering over length options.
                        if (window == null) {
                            Label("无法生成转场，请移动切点或调整过渡长度。", small = true)
                        }
                    }

                    TransitionControls(
                        p, autoPlan, isCustom, isAutoSelected, activePresetId,
                        reasons + auditionLoudness.explanation(wA.lufs, wB.lufs), showReasons,
                        lengthA, lengthB, liveHighPass, liveThreeBand, liveReverb, palette,
                        currentOpenParameter = { openParam },
                        onOpenParameter = ::setOpenParameter,
                        onHoverPlan = { hoveredPlan = it },
                        onToggleReasons = { showReasons = !showReasons },
                        onAdjust = ::adjust
                    )
                } else {
                    val hint = editError ?: if (analyzing) "正在分析双轨…" else "暂无可用的转场方案"
                    WaveformPlaceholder("${a.title}  →  ${b.title} · $hint", draftLabel)
                }
            }
        }
            playlistPanel(::removeCurrentPair)
        }
    }
}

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
import androidx.compose.ui.unit.Dp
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

internal fun planSummary(p: Plan, name: String = planName(p)): String {
    if (!p.hasOverlap) return name
    val speed = if (p.beatTempo != null) "\u2002变速" else ""
    return "$name\u2002${p.bars}小节$speed"
}

@Composable
internal fun PairWorkspace(
    plugin: MainPlugin,
    a: MediaItem,
    b: MediaItem,
    covers: PlaylistCoverStore,
    savedPlan: Plan?,
    algorithm: MixAlgorithm,
    selectionNeedsKey: Boolean,
    analysisAlgorithm: AnalysisAlgorithm,
    following: Boolean,
    waitingForSong: Boolean,
    writingPlans: MutableMap<String, PlanWrite>,
    titleBarInset: Dp,
    onPinPair: () -> Unit,
    replaceSongAction: @Composable (Boolean) -> Unit,
    onPickStart: () -> Unit,
    onTrackAnalyzed: (String, TrackAnalysisMetadata) -> Unit,
    playlistPanel: @Composable () -> Unit
) {
    val refresh = rememberDeckRefresh()
    val scope = rememberCoroutineScope()
    val skin = LocalSkin.current
    val scroll = rememberScrollState()
    val host by plugin.hosts.collectAsState()
    val replayGain = host?.replayGain
    var gainsReady by remember(replayGain, a.id, b.id) { mutableStateOf(replayGain == null) }
    var auditionLoudness by remember(replayGain, a.id, b.id) { mutableStateOf(AuditionLoudness()) }
    val liveHighPass = host?.liveHighPass?.collectAsState()?.value == true
    val liveThreeBand = host?.liveThreeBand?.collectAsState()?.value == true
    val liveReverb = host?.liveReverb?.collectAsState()?.value == true
    val pageEntering = LocalAutoMixPageEntering.current
    val pageClosing = LocalAutoMixPageClosing.current
    val canCommitState by rememberUpdatedState(!pageEntering && !pageClosing)

    val planKey = pairKey(a.id, b.id)
    val editKey = pairEditKey(planKey, a.path, b.path)
    val history = remember(plugin.uiCache, editKey) {
        plugin.uiCache.editHistories.getOrPut(editKey) { TransitionEditHistory() }
    }
    val cache = plugin.uiCache
    val snapshotKey = PairSnapshotKey(planKey, a.path, b.path, algorithm, analysisAlgorithm, cache.analysisRevision)
    val cachedPair = remember(plugin.uiCache, snapshotKey) { cache.pairCache[snapshotKey] }
    var analyzing by remember(snapshotKey) { mutableStateOf(cachedPair?.autoPlan == null) }
    var rendering by remember { mutableStateOf(false) }
    var waveA by remember(snapshotKey) { mutableStateOf(cachedPair?.waveA) }
    var waveB by remember(snapshotKey) { mutableStateOf(cachedPair?.waveB) }
    var recommended by remember(snapshotKey) { mutableStateOf(cachedPair?.autoPlan) }
    var reasons by remember(snapshotKey) { mutableStateOf(cachedPair?.reasons.orEmpty()) }
    var openParam by remember { mutableStateOf<TransitionParameter?>(null) }
    var hoveredPlan by remember { mutableStateOf<Plan?>(null) }
    var showReasons by remember { mutableStateOf(false) }
    var task by remember { mutableStateOf<Job?>(null) }
    var isPlaying by remember { mutableStateOf(false) }
    var playheadSec by remember { mutableStateOf<Double?>(null) }
    val writingPlan = planKey in writingPlans
    val pendingPosition = remember { AtomicReference<Double?>(null) }
    val draft = plugin.drafts[editKey]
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
    val previewGains = auditionLoudness.gains
    val automatic by plugin.automatic.collectAsState()
    val geminiSelected = automatic != null && algorithm == MixAlgorithm.Spotify
    val ai = remember(snapshotKey, automatic, previewGains) { EditorAutomaticTransition() }
    val generated = ai.result
    val morvanium = plugin.morvaniumEnabled() == true
    val cacheOnlyFollow = following && !morvanium
    val wantsAutomatic = geminiSelected && morvanium &&
        draft == null && savedPlan == null && !writingPlan && !ai.skipped
    val readyForPresets = geminiSelected && gainsReady && !pageEntering && !pageClosing
    val canAnalyze = wantsAutomatic && readyForPresets && !waitingForSong &&
        !analyzing && waveA != null && waveB != null
    val restoreOnly = readyForPresets && !wantsAutomatic

    // Both the initial cache refresh and full beat detection may replace the audible
    // plan. Publish the new waves and cues together, once the current edit is idle.
    suspend fun awaitPlanUpdate() {
        snapshotFlow {
            canCommitState && task == null && !rendering && !isPlaying && !history.editingGesture
        }.first { it }
    }

    val keyRevision = plugin.keyRevision()
    LaunchedEffect(ai, canAnalyze, restoreOnly, generated, keyRevision) {
        val settings = automatic ?: return@LaunchedEffect
        if (restoreOnly) {
            ai.restoreCards(plugin.worker, snapshotKey, previewGains, settings.sections)
            return@LaunchedEffect
        }
        if (!canAnalyze || (generated != null && ai.plan == generated.candidates.first().plan)) return@LaunchedEffect
        ai.load(plugin.worker, snapshotKey, settings, previewGains, isCurrent = {
            plugin.running && plugin.canGenerateAutomatically() && plugin.automatic.value == settings &&
                plugin.algorithm.value == algorithm &&
                plugin.analysisAlgorithm.value == analysisAlgorithm && editKey !in plugin.drafts &&
                (planKey !in plugin.activePlans || plugin.savedTracks(planKey)?.matchesPaths(a.path, b.path) != true)
        }, awaitIdle = ::awaitPlanUpdate)
    }
    val aiPlan = ai.plan?.takeIf { automatic != null && it.window(lengthA, lengthB) != null }
    val autoPlan = aiPlan ?: recommended
    val latestAutoPlan by rememberUpdatedState(autoPlan)
    val p = draft ?: savedPlan ?: autoPlan
    val showingAi = aiPlan != null && draft == null && savedPlan == null
    val window = p?.window(lengthA, lengthB)
    val dirty = draft != null && draft != savedPlan
    var editError by remember(planKey) { mutableStateOf<String?>(null) }

    fun setOpenParameter(parameter: TransitionParameter?) {
        hoveredPlan = null
        openParam = parameter
    }

    fun currentSavedPlan() = plugin.activePlans[planKey]?.takeIf {
        plugin.savedTracks(planKey)?.matchesPaths(a.path, b.path) == true
    }

    fun currentEdit(): TransitionEdit {
        val plan = plugin.drafts[editKey] ?: currentSavedPlan() ?: latestAutoPlan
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
    }

    // Changing Morvanium must not reset a manual audition.
    LaunchedEffect(snapshotKey, cacheOnlyFollow, following) {
        analyzing = waveA == null || waveB == null || p == null
        editError = null
        try {
            if (cacheOnlyFollow) {
                if (!analyzing) return@LaunchedEffect
                val snapshot = plugin.worker.cachedEditorPair(a.path, b.path, algorithm, analysisAlgorithm)
                    ?: return@LaunchedEffect
                awaitPlanUpdate()
                if (cache.analysisRevision != snapshotKey.revision) return@LaunchedEffect
                cache.pairCache[snapshotKey] = snapshot
                waveA = snapshot.waveA
                waveB = snapshot.waveB
                recommended = snapshot.autoPlan
                reasons = snapshot.reasons
                return@LaunchedEffect
            }
            val data = plugin.worker.analyzePair(a.path, b.path, algorithm, following)
            val snapshot = data.editorSnapshot(cachedPair)
            awaitPlanUpdate()
            if (cache.analysisRevision != snapshotKey.revision) return@LaunchedEffect
            cache.pairCache[snapshotKey] = snapshot
            waveA = snapshot.waveA
            waveB = snapshot.waveB
            recommended = snapshot.autoPlan
            onTrackAnalyzed(a.path, TrackAnalysisMetadata(data.a.profile))
            onTrackAnalyzed(b.path, TrackAnalysisMetadata(data.b.profile))
            reasons = snapshot.reasons
            analyzing = false
            if (data.hasPendingBeats) {
                val (completeA, completeB) = data.completedTracks()
                if (completeA === data.a && completeB === data.b) return@LaunchedEffect
                if (cache.analysisRevision != snapshotKey.revision) return@LaunchedEffect
                val completed = plugin.worker.analyzePair(a.path, b.path, algorithm, following)
                val updated = completed.editorSnapshot(snapshot)
                awaitPlanUpdate()
                if (cache.analysisRevision != snapshotKey.revision) return@LaunchedEffect
                waveA = updated.waveA
                waveB = updated.waveB
                onTrackAnalyzed(a.path, TrackAnalysisMetadata(completed.a.profile))
                onTrackAnalyzed(b.path, TrackAnalysisMetadata(completed.b.profile))
                // Update the automatic baseline only. A manual draft or saved transition still takes priority.
                recommended = updated.autoPlan
                reasons = updated.reasons
                cache.pairCache[snapshotKey] = updated
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            AutoMixLog.failure("编辑器双轨分析 algorithm=$algorithm mode=$analysisAlgorithm", e)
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

    var hadSavedPlan by remember(planKey) { mutableStateOf(savedPlan != null) }
    LaunchedEffect(savedPlan) {
        if (hadSavedPlan && savedPlan == null) {
            stopAudition()
            editError = null
        }
        hadSavedPlan = savedPlan != null
    }

    LaunchedEffect(replayGain, a.id, b.id) {
        val balance = replayGain ?: return@LaunchedEffect
        var previous: Long? = null
        balance.revisions.collectLatest { revision ->
            if (previous != null && previous != revision) stopAudition()
            previous = revision
            val next = balance.read(a.id, b.id)
            auditionLoudness = next
            gainsReady = true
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
        val baseline = currentSavedPlan() ?: autoPlan.takeIf {
            plugin.algorithm.value == algorithm && plugin.analysisAlgorithm.value == analysisAlgorithm
        }
        val draft = transitionDraft(next, baseline, saving)
        if (draft == null) plugin.drafts.remove(editKey)
        else plugin.drafts[editKey] = draft
    }

    fun applyPlan(next: Plan?) {
        stopAudition()
        updateDraft(next, saving = writingPlans[planKey] == PlanWrite.Save)
        editError = null
    }

    fun recordEdit(before: TransitionEdit, after: TransitionEdit) {
        if (before != after) {
            onPinPair()
            plugin.uiCache.editHistories[editKey] = history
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
        if (analyzing || !canCommitState || writingPlan) return
        val plan = p ?: return
        val mix = plan.window(lengthA, lengthB) ?: return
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
                AutoMixLog.failure("过渡试听 algorithm=$algorithm", e)
                val reason = e.cause?.message ?: e.message ?: e.javaClass.simpleName
                WorkshopApi.ui.toast("试听失败\u2002$reason", WorkshopApi.Ui.ToastType.Error)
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
    var confirmReplace by remember(p, savedPlan) { mutableStateOf(false) }
    val saveAction: @Composable () -> Unit = {
        if (p != null) {
            val saveLabel = when {
                writingPlan -> "写入中…"
                savedPlan == p -> "已保存"
                confirmReplace -> "确认覆盖"
                else -> "保存"
            }
            Chip(saveLabel, primary = dirty || confirmReplace, compact = true, enabled = !analyzing && !writingPlan && canSave && savedPlan != p) {
                if (planKey in writingPlans) return@Chip
                if (savedPlan != null && !confirmReplace) {
                    confirmReplace = true
                    return@Chip
                }
                confirmReplace = false
                onPinPair()
                writingPlans[planKey] = PlanWrite.Save
                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        withContext(Dispatchers.IO) { plugin.save(a, b, p) }
                        editError = null
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        editError = e.message ?: "保存失败"
                    } finally {
                        updateDraft(plugin.drafts[editKey])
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
            if (confirmReplace) Chip("取消", compact = true) { confirmReplace = false }
            saveAction()
        }
    }

    @Composable
    fun WaveformPlaceholder(text: String, feedback: String? = null, manual: Boolean = false) {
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
                if (manual) Chip("手动分析", compact = true, enabled = canCommitState) { onPinPair() }
                else editActions()
            }
        }
    }

    fun selectCandidate(plan: Plan) {
        setOpenParameter(null)
        adjust(plan, TransitionSelection(custom = plan != autoPlan))
    }

    fun restoreSaved() {
        val saved = currentSavedPlan() ?: return
        setOpenParameter(null)
        adjust(saved, TransitionSelection())
    }

    Row(Modifier.fillMaxSize()) {
        BoxWithConstraints(
            Modifier.weight(1f).fillMaxHeight(),
            contentAlignment = Alignment.TopCenter
        ) {
            val deckHeight = ((maxHeight - titleBarInset - playerBarInset - 425.dp) / 2).coerceIn(104.dp, 164.dp)
            Column(
                Modifier
                    .widthIn(max = 1100.dp)
                    .fillMaxWidth()
                    .padding(start = 20.dp, end = 10.dp, top = titleBarInset + 8.dp)
                    .verticalScroll(scroll)
                    // Scroll under the floating player, with room to bring the last control above it.
                    .padding(bottom = 20.dp + playerBarInset),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                val ready = p != null && !analyzing && !writingPlan && !pageEntering && !pageClosing
                val wA = waveA
                val wB = waveB
                val waveformColorOverrides by plugin.waveformColors.collectAsState()
                val customWaveColors = waveformColorOverrides.forTheme(skin.isDark)
                val palette = remember(skin, customWaveColors) { stagePalette(skin, customWaveColors) }
                val loading = analyzing && (p == null || wA == null || wB == null)
                if (!loading && (p == null || wA == null || wB == null || !p.hasOverlap)) {
                    SideEffect { refresh.clear() }
                    PickerSong(a, covers, Modifier.fillMaxWidth().clickable(onClick = onPickStart).padding(6.dp))
                }
                if (p != null && wA != null && wB != null) {
                    // 1. Hero Panoramic Stage (Centered-box draggable minimap -> Track A -> Waveforms -> Track B).
                    if (p.useHost) {
                        WaveformPlaceholder("此曲对由 SPW 按播放器设置切换，可在 SPW 播放时试听。", editError)
                    } else if (p.noMix) {
                        WaveformPlaceholder("无过渡效果。保存后，上一首播到曲尾，下一首从头开始。", editError)
                    } else {
                        val shown = hoveredPlan ?: p
                        val shownWindow = shown.window(lengthA, lengthB)
                        val showsAuditionTiming = shown.duration == p.duration && shown.cueA == p.cueA &&
                            shown.cueB == p.cueB && shown.beatTempo == p.beatTempo
                        val frame = refresh.frame(autoPlan, p, draft == null && savedPlan == null)
                        DeckStage(
                            refresh = refresh,
                            frame = frame,
                            trackA = a,
                            onPickStart = onPickStart,
                            trackB = b,
                            covers = covers,
                            waveA = wA,
                            waveB = wB,
                            deckHeight = deckHeight,
                            editFeedback = editError ?: when {
                                !canAnalyze || showingAi || ai.busy -> null
                                ai.plan != null -> "AI 过渡超出歌曲时长，使用 G 算法"
                                else -> ai.status
                            },
                            plan = shown,
                            editPlan = p,
                            audibleWindow = shownWindow,
                            lengthA = lengthA,
                            lengthB = lengthB,
                            canAudition = isPlaying || rendering || (ready && window != null),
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
                                scope.launch {
                                    try {
                                        withContext(Dispatchers.IO) { plugin.persistWaveformColors(next) }
                                    } catch (failure: Exception) {
                                        if (failure is CancellationException) throw failure
                                        WorkshopApi.ui.toast("波形配色保存失败，已恢复上次配色", WorkshopApi.Ui.ToastType.Error)
                                    }
                                }
                            },
                            editActions = editActions
                        )
                        // Keep the menu anchor stable while hovering over length options.
                        if (window == null) {
                            Label("无法生成过渡，请移动切点或调整过渡长度。", small = true)
                        }
                    }
                } else if (loading) {
                    PendingDeck(deckHeight, a, b, covers)
                } else if (cacheOnlyFollow) {
                    WaveformPlaceholder("下一首 ${b.title} 自动分析已暂停", editError, manual = true)
                } else {
                    val hint = editError ?: "暂无可用的过渡方案"
                    WaveformPlaceholder("下一首\u2002${b.title}\u2002$hint")
                }

                if (!pageClosing && !geminiSelected && selectionNeedsKey) {
                    TransitionKeyNotice(plugin.configEmbedded)
                }
                if (!pageClosing && geminiSelected) {
                    refresh.Panel {
                        if (p == null || wA == null || wB == null) {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Box(Modifier.weight(1f)) {
                                    if (selectionNeedsKey) TransitionKeyNotice(plugin.configEmbedded)
                                    else Label("AI 过渡", small = true)
                                }
                                replaceSongAction(!analyzing && !pageEntering && !writingPlan && !waitingForSong)
                            }
                        } else key(snapshotKey, lengthA, lengthB) {
                            FusionPanel(
                                plugin, snapshotKey, lengthA, lengthB, p, ready,
                                ai, { options ->
                                    ai.replacePresets(options)
                                    plugin.presetsChanged(snapshotKey)
                                }, previewGains,
                                wantsAutomatic = wantsAutomatic,
                                selectionNeedsKey = selectionNeedsKey,
                                keyRevision = keyRevision,
                                usingSavedPlan = savedPlan != null && p == savedPlan,
                                cacheOnly = automatic?.cacheOnly == true,
                                waitingForSong = waitingForSong,
                                replaceSongAction = replaceSongAction,
                                onPinPair = onPinPair,
                                onRestoreSaved = if (dirty && savedPlan != null) ::restoreSaved else null,
                                onSelect = { next -> if (next != p) selectCandidate(next) }
                            )
                        }
                    }
                }

                if (p != null && wA != null && wB != null) {
                    val session = generated
                    val selectedOption = session?.candidates?.firstOrNull { it.plan == p }
                    val displayedReasons = when {
                        selectedOption != null -> {
                            val pivot = (p.pivot * 100).toString().removeSuffix(".0")
                            listOf("${p.fusionSpeedLabel}\u2002交接$pivot%")
                        }
                        showingAi -> listOf(planSummary(p, "Gemini 自动过渡"), p.fusionSpeedLabel)
                        p == recommended -> reasons
                        else -> listOf("当前为自定义或已保存的方案。")
                    }

                    val scoring = when {
                        session == null || session.candidates.isEmpty() -> emptyList()
                        session.clips == 0 -> listOf(session.sourceLabel)
                        else -> {
                            val detail = if (session.rendered > 0) "实际渲染比较${session.rendered}组" else "解码不完整，仅按初筛排序"
                            listOf("双曲分析缓存命中${session.cacheHits}/${session.clips}组\u2002$detail")
                        }
                    }
                    TransitionControls(
                        p, autoPlan, isCustom, isAutoSelected, activePresetId,
                        displayedReasons + scoring + auditionLoudness.explanation(wA.lufs, wB.lufs), showReasons,
                        lengthA, lengthB, liveHighPass, liveThreeBand, liveReverb, palette,
                        currentOpenParameter = { openParam },
                        onOpenParameter = ::setOpenParameter,
                        onHoverPlan = { hoveredPlan = it },
                        onToggleReasons = { showReasons = !showReasons },
                        onAdjust = ::adjust
                    )
                }
            }
        }
        playlistPanel()
    }
}

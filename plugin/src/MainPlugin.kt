@file:OptIn(com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class)
package automix

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshotFlow
import com.xuncorp.spw.workshop.api.*
import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint.MediaItem
import com.xuncorp.spw.workshop.api.config.ConfigHelper
import com.xuncorp.spw.workshop.api.hook.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*
import java.awt.Desktop
import java.awt.EventQueue
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path

// Playback and Morvanium change independently. Check the effective state synchronously
// before uploading audio or changing the queue, even before flow collectors catch up.
internal class PlaybackAutomation {
    private var hostPlaying = false
    private val morvanium = MutableStateFlow<Boolean?>(null)
    private val activePlayback = MutableStateFlow(false)
    val enabled = morvanium.asStateFlow()
    val playing = activePlayback.asStateFlow()

    @Synchronized fun setPlaying(playing: Boolean) {
        hostPlaying = playing
        activePlayback.value = playing && morvanium.value == true
    }

    @Synchronized fun setMorvanium(enabled: Boolean?) {
        if (enabled != true) activePlayback.value = false
        morvanium.value = enabled
        if (enabled == true) activePlayback.value = hostPlaying
    }
}

class MainPlugin(context: PluginContext) : SpwPlugin(context) {
    private class Activation(val worker: Worker, version: String, openUpdateConfig: () -> ConfigHelper,
                             onUpdate: (AutoMixReleaseCheck.Available) -> Unit) {
        val handles = mutableListOf<AutoCloseable>() // EDT only
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val manualAnalysis = ManualLibraryAnalysis(worker, scope) { count ->
            EventQueue.invokeLater {
                if (current?.activation === this) {
                    runCatching { WorkshopApi.ui.toast("批量分析完成 ${count}首", WorkshopApi.Ui.ToastType.Success) }
                }
            }
        }
        val updates = AutoMixUpdates(version, scope, openSettings = openUpdateConfig, onUpdate = onUpdate)
        var discovery: Thread? = null
        var transitionFailure: String? = null
        var transitionInstalled = false
        val automation = PlaybackAutomation()
        @Volatile var position: Pair<String, Long>? = null
        val local = MutableStateFlow<Pair<UpcomingTransition, PreparedAutoMix>?>(null)
        @Volatile var enhanced: PreparedAutoMix? = null
        val keyRevision = MutableStateFlow(0)
        val transitionRevision = MutableStateFlow(0)
        val songReady = MutableStateFlow<PlayingSlot?>(null)
        val uiCache = AutoMixUiCache()
    }

    @Volatile private var activation: Activation? = null
    private val configManager by lazy { WorkshopApi.manager.createConfigManager() }
    private val config by lazy { configManager.getConfig("settings.json") }
    private val dataRoot get() = config.getConfigPath().parent
    internal val geminiKeys by lazy { GeminiKeyStore(dataRoot.resolve("gemini-key.dpapi")) }
    private val logDirectory get() = dataRoot.resolve("logs")
    private val library by lazy { PlanLibrary(dataRoot.resolve("library.sqlite3")) }
    private val statusState = mutableStateOf("等待宿主接入")
    private val savedPlans = MutableStateFlow(emptyMap<String, Plan>())
    internal val plans = savedPlans.asStateFlow()
    // Unresolved plans stay available for export and manual recovery, never for playback.
    private val verifiedPlans = MutableStateFlow(PlaybackPlans())
    internal val playbackPlans = verifiedPlans.asStateFlow()
    internal val activePlans get() = playbackPlans.value.active

    private val recoveryLock = Any()
    private val savedPairTracks get() = playbackPlans.value.sources
    private var libraryReady = false
    private val selectedAlgorithm = MutableStateFlow(MixAlgorithm.Original)
    internal val algorithm = selectedAlgorithm.asStateFlow()
    private val automaticSettings = MutableStateFlow<AutomaticSettings?>(null)
    internal val automatic = automaticSettings.asStateFlow()
    private val geminiPreferences = MutableStateFlow(AutomaticSettings())
    internal val automaticPreferences = geminiPreferences.asStateFlow()
    private val automaticMessage = MutableStateFlow("等待播放")
    internal val automaticStatus = automaticMessage.asStateFlow()
    private val matchingEnabled = MutableStateFlow(false)
    internal val songSelection = matchingEnabled.asStateFlow()
    private val analysisMessage = MutableStateFlow("等待播放")
    internal val libraryAnalysisStatus = analysisMessage.asStateFlow()
    private val analysisPause = MutableStateFlow<String?>(null)
    internal val libraryAnalysisPause = analysisPause.asStateFlow()
    private val savedMatching = MutableStateFlow(MatchingPreferences())
    internal val matchingPreferences = savedMatching.asStateFlow()
    private val songMessage = MutableStateFlow("等待播放")
    internal val songStatus = songMessage.asStateFlow()
    private val selectedAnalysisAlgorithm = MutableStateFlow(AnalysisAlgorithm.Legacy)
    internal val analysisAlgorithm = selectedAnalysisAlgorithm.asStateFlow()
    private val customWaveformColors = MutableStateFlow(WaveformColorOverrides())
    internal val waveformColors = customWaveformColors.asStateFlow()
    private var savedWaveformColors = WaveformColorOverrides()
    internal val drafts get() = uiCache.drafts
    @Volatile internal var running = false
    private val availableHost = MutableStateFlow<HostPlayback?>(null)
    internal val hosts = availableHost.asStateFlow()
    internal val bridge get() = availableHost.value
    internal val manualAnalysis get() = activation?.manualAnalysis
    internal val updates get() = activation?.updates
    internal val uiCache: AutoMixUiCache get() = activation?.uiCache ?: fallbackUiCache
    private val fallbackUiCache = AutoMixUiCache()
    internal lateinit var worker: Worker
        private set

    internal val playbackStatus: String get() = statusState.value
    internal val transitionInstalled get() = activation?.transitionInstalled == true
    internal var configEmbedded = false
    @Composable internal fun morvaniumEnabled(): Boolean? = activation?.automation?.enabled?.collectAsState()?.value
    @Composable internal fun morvaniumDisabled(): Boolean = morvaniumEnabled() == false
    internal fun canGenerateAutomatically(): Boolean =
        activation?.automation?.enabled?.value == true && bridge?.automixEnabled() == true

    @Composable internal fun waitingForNextSong(): Boolean {
        val state = activation ?: return false
        val host = bridge ?: return false
        if (!host.canReorderQueue || !songSelection.collectAsState().value ||
            !state.automation.playing.collectAsState().value) return false
        val snapshot = host.queueStates().collectAsState().value
        val slot = androidx.compose.runtime.remember(host, snapshot) { host.playingSlot(snapshot) } ?: return false
        return state.songReady.collectAsState().value != slot
    }

    private fun updateStatus(state: Activation, message: String) {
        if (EventQueue.isDispatchThread()) {
            if (activation === state) statusState.value = message
        } else EventQueue.invokeLater { updateStatus(state, message) }
    }

    private fun morvaniumStatus(enabled: Boolean?): String = when (enabled) {
        false -> "Morvanium 已关闭，自动过渡、匹配和曲库分析已暂停。"
        true -> "已就绪\u2002等待过渡"
        null -> "无法读取 SPW 的 Morvanium 智能过渡状态"
    }

    private fun updatePlaybackStatus(state: Activation, host: HostPlayback, message: String? = null) {
        if (!EventQueue.isDispatchThread()) {
            EventQueue.invokeLater { updatePlaybackStatus(state, host, message) }
            return
        }
        if (activation !== state) return
        val enabled = host.automixEnabled()
        val changed = state.automation.enabled.value != enabled
        if (changed) {
            state.automation.setMorvanium(enabled)
            state.worker.setPlaybackAnalysisEnabled(enabled == true)
            host.liveFxController?.setEnabled(enabled == true)
            if (enabled != true) {
                state.local.value = null
                state.enhanced = null
            } else if (state.transitionInstalled && activePlans.isNotEmpty()) {
                host.rescheduleAutomix()
            }
        }
        if (enabled == true && !state.transitionInstalled) {
            state.transitionFailure?.let { updateStatus(state, it) }
        } else if (message != null && enabled == true) {
            updateStatus(state, message)
        } else if (changed) {
            updateStatus(state, morvaniumStatus(enabled))
        }
    }

    private fun hasSavedTransition(pair: UpcomingTransition) = playbackPlans.value.savedKey(pair) != null

    private fun rescheduleSavedPair(key: String) {
        val host = bridge ?: return
        val pair = host.currentTransition()
        val hostKey = if (pair != null && playbackPlans.value.libraryKey(pair) == key) pair.key else key
        host.rescheduleAutomix(hostKey)
    }

    @Synchronized internal fun save(a: MediaItem, b: MediaItem, p: Plan) {
        check(running && p.valid())
        val key = pairKey(a.id, b.id)
        check(key !in plans.value || key in activePlans) { "原方案待确认，请先在已保存列表中关联或删除" }
        val refs = SavedPairTracks(a, b)
        val previous = savedPairTracks[key]
        if (previous != null && !previous.matches(refs)) {
            verifiedPlans.value = PlaybackPlans(activePlans - key, savedPairTracks, playbackPlans.value.paths)
            rescheduleSavedPair(key)
            error("音源已变化，请先在已保存列表中确认关联")
        }
        val next = plans.value + (key to p)
        persistPlans(next, savedPairTracks + (key to refs), "曲对设置写入失败", activePlans.keys + key)
        rescheduleSavedPair(key)
    }

    @Synchronized internal fun remove(key: String) {
        check(running)
        if (key !in plans.value) return
        val next = plans.value - key
        persistPlans(next, savedPairTracks - key, "曲对设置删除失败")
        rescheduleSavedPair(key)
    }

    internal fun savedTracks(key: String): SavedPairTracks? = savedPairTracks[key]

    internal fun recoverSavedPairs(tracks: List<MediaItem>, expectedWorker: Worker) {
        synchronized(recoveryLock) {
            val previous = synchronized(this) {
                if (!running || worker !== expectedWorker) return
                plans.value.keys.associateWith { savedPairTracks[it] }
            }
            val index = SavedPairLibrary(tracks)
            if (previous.isEmpty()) {
                synchronized(this) {
                    if (running && worker === expectedWorker) {
                        verifiedPlans.value = PlaybackPlans(activePlans, savedPairTracks, index.paths)
                    }
                }
                return
            }
            val matches = previous.mapNotNull { (key, refs) ->
                val (a, b) = index.resolve(key, refs) ?: return@mapNotNull null
                key to (pairKey(a.id, b.id) to SavedPairTracks(index.snapshot(a), index.snapshot(b)))
            }.toMap()
            val targets = matches.values.groupingBy { it.first }.eachCount()
            synchronized(this) {
                if (!running || worker !== expectedWorker) return
                val original = plans.value
                val next = original.toMutableMap()
                val references = savedPairTracks.toMutableMap()
                val verified = activePlans.keys.toMutableSet()
                for ((key, refs) in previous) {
                    if (key !in original || savedPairTracks[key] != refs) continue
                    verified.remove(key)
                    val (target, snapshot) = matches[key] ?: continue
                    if (key != target) {
                        if (target in original || targets[target] != 1) continue
                        next[target] = next.remove(key) ?: continue
                        references.remove(key)
                    }
                    references[target] = snapshot
                    verified.add(target)
                }
                val before = playbackPlans.value
                try {
                    persistPlans(next, references, "曲对关联写入失败", verified, index.paths)
                } catch (failure: Exception) {
                    // A failed relink must not keep a rejected identity active.
                    verifiedPlans.value = PlaybackPlans(before.active.filterKeys { it in verified }, savedPairTracks, index.paths)
                    throw failure
                } finally {
                    val host = bridge
                    val current = host?.currentTransition()
                    if (before.active != activePlans ||
                        (current != null && before.find(current) != playbackPlans.value.find(current))) {
                        host?.rescheduleAutomix()
                    }
                }
            }
        }
    }

    internal fun confirmPair(key: String, expected: Plan, a: MediaItem, b: MediaItem) {
        val target = pairKey(a.id, b.id)
        val refs = SavedPairTracks(a, b)
        synchronized(this) {
            check(running && plans.value[key] == expected) { "方案已更改，请刷新后重试" }
            check(key !in activePlans) { "曲对已关联，请刷新后重试" }
            check(target == key || target !in plans.value) { "目标曲对已有方案，已保留原方案" }
            persistPlans(plans.value - key + (target to expected), savedPairTracks - key + (target to refs),
                "曲对关联写入失败", activePlans.keys + target)
            bridge?.rescheduleAutomix()
        }
    }

    private fun persistPlans(
        next: Map<String, Plan>, references: Map<String, SavedPairTracks>, errorMessage: String,
        verified: Set<String> = activePlans.keys,
        paths: QueueTrackIndex = playbackPlans.value.paths
    ) {
        check(libraryReady) { "曲对库未能读取，已暂停写入" }
        val changed = buildMap {
            for ((key, plan) in next) {
                if (plans.value[key] != plan || savedPairTracks[key] != references[key]) {
                    put(key, SavedTransition(plan, references[key]))
                }
            }
        }
        try {
            library.update(changed, plans.value.keys - next.keys)
        } catch (failure: Exception) {
            throw IllegalStateException(errorMessage, failure)
        }
        verifiedPlans.value = PlaybackPlans(next.filterKeys { it in verified }, references, paths)
        savedPlans.value = next
    }

    @Synchronized internal fun exportPlans(path: Path) {
        check(running && libraryReady)
        PlanLibrary.export(path, plans.value.mapValues { (key, plan) -> SavedTransition(plan, savedPairTracks[key]) })
    }

    internal fun importPlans(path: Path): String {
        val imported = PlanLibrary.readExport(path)
        synchronized(this) {
            check(running && libraryReady)
            val added = imported.filterKeys { it !in plans.value }
            val references = savedPairTracks.toMutableMap()
            for ((key, item) in added) item.tracks?.let { references[key] = it }
            persistPlans(plans.value + added.mapValues { it.value.plan }, references, "导入失败")
            if (added.isNotEmpty()) bridge?.rescheduleAutomix()
            return "已导入${added.size}组，跳过${imported.size - added.size}组已有方案"
        }
    }

    private fun saveConfig(key: String, value: String, errorMessage: String) = synchronized(config) {
        val previous = runCatching { config.get(key, "") }.getOrDefault("")
        try {
            config.set(key, value)
            check(config.save()) { errorMessage }
        } catch (failure: Exception) {
            runCatching { config.set(key, previous) }.onFailure(failure::addSuppressed)
            throw failure
        }
    }

    // A missing key leaves the current algorithm intact. The editor shows the configuration path.
    @Synchronized internal fun selectAlgorithm(mode: TransitionMode): Boolean {
        check(running)
        val next = mode.localAlgorithm
        val settings = if (mode == TransitionMode.Gemini) geminiPreferences.value else null
        if (settings != null && !settings.cacheOnly && !geminiKeys.exists()) return false
        if (next == algorithm.value && settings == automatic.value) return true
        // Earlier builds stored the preferences only in the active Gemini selection.
        automatic.value?.let { rememberGeminiPreferences(it) }
        saveConfig("algorithm", settings?.selection ?: next.name, "算法设置写入失败")
        applyAlgorithm(next, settings)
        return true
    }

    private fun rememberGeminiPreferences(settings: AutomaticSettings) {
        if (config.get("geminiTransition", "") != settings.selection) {
            saveConfig("geminiTransition", settings.selection, "过渡设置写入失败")
        }
    }

    @Synchronized internal fun saveAutomaticPreferences(settings: AutomaticSettings) {
        check(running)
        if (settings == geminiPreferences.value) return
        if (automatic.value == null) {
            rememberGeminiPreferences(settings)
        } else {
            saveConfig("algorithm", settings.selection, "过渡设置写入失败")
            applyAlgorithm(MixAlgorithm.Spotify, settings)
        }
        geminiPreferences.value = settings
    }

    private fun applyAlgorithm(next: MixAlgorithm, settings: AutomaticSettings?) {
        activation?.enhanced = null
        automaticSettings.value = settings
        selectedAlgorithm.value = next
        bridge?.rescheduleAutomix()
    }

    @Composable internal fun keyRevision(): Int = activation?.keyRevision?.collectAsState()?.value ?: 0

    // Run the encrypted write and both notifications together, even if the user leaves the page.
    internal suspend fun saveGeminiKeys(keys: List<GeminiKeyEntry>, expectedRevision: Int): Int {
        val state = checkNotNull(activation)
        return kotlinx.coroutines.withContext(Dispatchers.IO) {
            synchronized(geminiKeys) {
                check(activation === state && state.keyRevision.value == expectedRevision)
                if (keys.isEmpty()) geminiKeys.clear() else geminiKeys.save(keys)
                state.keyRevision.value++
                state.transitionRevision.value++
                state.keyRevision.value
            }
        }
    }

    @Synchronized private fun pauseLibraryAnalysis(state: Activation, reason: String) {
        if (activation !== state) return
        analysisPause.value = reason
        // Only the pause flag is persistent. No error details or song data go into settings.
        try {
            saveConfig("libraryAnalysisPaused", "true", "无法保存暂停状态")
        } catch (failure: Exception) {
            AutoMixLog.failure("保存自动分析暂停状态", failure)
        }
    }

    @Synchronized internal fun resumeLibraryAnalysis() {
        if (!running || analysisPause.value == null) return
        try {
            saveConfig("libraryAnalysisPaused", "false", "无法恢复自动分析")
            analysisPause.value = null
        } catch (failure: Exception) {
            AutoMixLog.failure("恢复自动分析", failure)
            WorkshopApi.ui.toast("无法保存设置，请稍后重试。", WorkshopApi.Ui.ToastType.Error)
        }
    }

    @Synchronized internal fun saveMatching(next: MatchingPreferences) {
        check(running)
        if (next == savedMatching.value) return
        saveConfig("automaticSongSelection", next.encode(), "曲库设置写入失败")
        applyMatching(next)
    }

    private fun applyMatching(next: MatchingPreferences) {
        savedMatching.value = next
        val active = next.state == MatchingState.Enabled
        if (matchingEnabled.value != active) {
            activation?.songReady?.value = null
            matchingEnabled.value = active
        }
    }

    @Synchronized internal fun selectAnalysisAlgorithm(next: AnalysisAlgorithm) {
        check(running)
        val previous = analysisAlgorithm.value
        if (next == previous) return
        saveConfig("analysisAlgorithm", next.name, "音频分析算法设置写入失败")
        selectedAnalysisAlgorithm.value = next
        bridge?.rescheduleAutomix()
    }

    internal fun previewWaveformColors(next: WaveformColorOverrides) {
        customWaveformColors.value = next
    }

    @Synchronized internal fun persistWaveformColors(next: WaveformColorOverrides) {
        if (!running || customWaveformColors.value != next || next == savedWaveformColors) return
        try {
            saveConfig("waveformColors", next.toJsonString(), "波形配色保存失败")
            savedWaveformColors = next
        } catch (failure: Exception) {
            customWaveformColors.compareAndSet(next, savedWaveformColors)
            throw IllegalStateException("波形配色保存失败", failure)
        }
    }

    @Synchronized override fun start() {
        if (activation != null) return
        worker = Worker(
            cache = dataRoot.resolve("cache"),
            legacyCache = dataRoot.resolve("analysis"),
            geminiKeys = geminiKeys,
            onGeminiWarning = { source, message ->
                EventQueue.invokeLater {
                    if (running && activation?.worker === source) {
                        runCatching { WorkshopApi.ui.toast(message, WorkshopApi.Ui.ToastType.Warning) }
                    }
                }
            },
            masterVolume = { bridge?.masterVolume() },
            analysisMode = { analysisAlgorithm.value }
        ) {
            WorkshopApi.playback.pause()
        }
        val state = Activation(worker, pluginContext.pluginVersion, { loadUpdateSettings(config) }) { release ->
            EventQueue.invokeLater {
                val notice = updates?.notice?.value
                if (notice?.enabled == true && notice.available == release) {
                    runCatching { WorkshopApi.ui.toast("AutoMix 有新版本 v${release.version}，可在「关于」中查看。", WorkshopApi.Ui.ToastType.Success) }
                }
            }
        }
        activation = state
        configEmbedded = false
        current = this
        running = true
        try {
            AutoMixLog.start(logDirectory, pluginContext.pluginVersion, pluginContext.spwVersion)
            checkPermission()
            loadUserData()
            state.updates.start()
            state.uiCache.initialLoad = state.scope.async {
                try {
                    loadEditorLibrary(state.worker)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    AutoMixLog.failure("曲库预加载", failure)
                    null
                }
            }
            updateStatus(state, "正在识别 SPW ${pluginContext.spwVersion} 的宿主接口…")
            val loader = WorkshopApi.instance.javaClass.classLoader
            val symbolCache = dataRoot.resolve("cache/host-symbols.gz")
            val hostVersion = pluginContext.spwVersion
            state.discovery = Thread({
                try {
                    val oldIndex = dataRoot.resolve("host-symbols.gz")
                    if (Files.notExists(symbolCache) && Files.isRegularFile(oldIndex)) {
                        runCatching {
                            Files.createDirectories(symbolCache.parent)
                            Files.move(oldIndex, symbolCache)
                        }.onFailure { System.err.println("AutoMix 索引迁移失败 · ${it.detail()}") }
                    }
                    val symbols = HostSymbols.readCached(HostSymbols.source(loader), loader, hostVersion, symbolCache)
                    val playback = HostPlayback(symbols)
                    val sidebar = runCatching { SidebarBridge(symbols) }
                    val liveEffects = runCatching { HostLiveFxTargets(symbols) }
                    EventQueue.invokeLater { install(state, playback, sidebar, liveEffects) }
                } catch (failure: Exception) {
                    AutoMixLog.failure("识别宿主接口", failure)
                    updateStatus(state, "接入未启用\u2002${failure.detail()}")
                } catch (failure: LinkageError) {
                    AutoMixLog.failure("宿主接口不兼容", failure)
                    updateStatus(state, "宿主 API 不兼容\u2002${failure.detail()}")
                }
            }, "AutoMix host discovery").apply { isDaemon = true; start() }
            state.scope.launch {
                try {
                    state.worker.pruneAnalysisCache()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    System.err.println("AutoMix 分析缓存回收失败 · ${failure.detail()}")
                }
            }
            state.scope.launch(Dispatchers.IO) {
                while (true) {
                    kotlinx.coroutines.delay(60_000)
                    runCatching { state.worker.checkpointIfIdle() }
                        .onFailure { System.err.println("AutoMix 日志回收失败 · ${it.detail()}") }
                }
            }
        } catch (failure: Exception) {
            AutoMixLog.failure("插件启动", failure)
            updateStatus(state, "接入未启用\u2002${failure.detail()}")
        }
    }

    internal suspend fun loadEditorLibrary(expectedWorker: Worker): EditorLibrary = runInterruptible(Dispatchers.IO) {
        val tracks = WorkshopApi.library.getAllTracks().toCompletableFuture().get()
        try {
            recoverSavedPairs(tracks, expectedWorker)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            AutoMixLog.failure("曲对关联读取", failure)
            EventQueue.invokeLater {
                if (activation?.worker === expectedWorker) {
                    WorkshopApi.ui.toast("部分曲对关联未能保存", WorkshopApi.Ui.ToastType.Warning)
                }
            }
        }
        EditorLibrary(tracks.filter { it.path.isNotBlank() && it.id.isNotBlank() })
    }

    private fun prepareEditor(state: Activation, host: HostPlayback) {
        val cache = state.uiCache
        val initial = cache.initialLoad ?: return
        state.scope.launch {
            val catalog = initial.await() ?: return@launch
            val states = host.queueStates()
            val source = states.value
            val queue = host.queueView(source, catalog.tracks)
            // Publish immutable results on the UI thread only while the first open hasn't taken over.
            EventQueue.invokeLater {
                if (activation !== state || cache.initialLoad !== initial) return@invokeLater
                cache.catalog = catalog
                if (states.value === source) {
                    cache.queue = queue
                    cache.queueSource = source
                }
                AutoMixLog.info("编辑器预加载 曲库=${catalog.tracks.size} 队列=${cache.queue.entries.size}")
            }
            val (a, b) = queue.nextPair ?: return@launch
            val mode = algorithm.value
            val analysis = analysisAlgorithm.value
            val revision = state.worker.analysisRevision.value
            val snapshot = try {
                state.worker.cachedEditorPair(a.path, b.path, mode, analysis)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                AutoMixLog.failure("读取双轨预览缓存", failure)
                null
            } ?: return@launch
            EventQueue.invokeLater {
                if (activation !== state || cache.initialLoad !== initial || states.value !== source ||
                    revision != state.worker.analysisRevision.value || mode != algorithm.value ||
                    analysis != analysisAlgorithm.value) return@invokeLater
                val key = PairSnapshotKey(pairKey(a.id, b.id), a.path, b.path, mode, analysis, cache.analysisRevision)
                cache.pairCache.putIfAbsent(key, snapshot)
            }
        }
    }

    private fun loadUserData() {
        libraryReady = false
        verifiedPlans.value = PlaybackPlans()
        savedPlans.value = emptyMap()
        val oldFile = dataRoot.resolve("pairs.json")
        val legacy by lazy {
            if (Files.notExists(oldFile)) null else configManager.getConfig("pairs.json").also {
                check(it.reload()) { "旧配置无法读取，已保留原文件" }
            }
        }
        val settingsExist = Files.isRegularFile(config.getConfigPath()) && Files.size(config.getConfigPath()) > 0
        if (settingsExist) {
            check(config.reload()) { "设置读取失败，已保留原文件" }
        }
        if (config.get("migrated", "") != "1") {
            legacy?.let { previous ->
                for (key in listOf("algorithm", "analysisAlgorithm", "waveformColors")) {
                    config.set(key, config.get(key, previous.get(key, "")))
                }
            }
            config.set("migrated", "1")
            check(config.save()) { "设置迁移失败" }
        }
        val storedAlgorithm = config.get("algorithm", "")
        automaticSettings.value = AutomaticSettings.read(storedAlgorithm)
        geminiPreferences.value = automatic.value
            ?: AutomaticSettings.read(config.get("geminiTransition", "")) ?: AutomaticSettings()
        analysisPause.value = if (config.get("libraryAnalysisPaused", "false") == "true") {
            "上次分析中断，请确认网络和密钥可用后继续。"
        } else null
        applyMatching(MatchingPreferences.read(config.get("automaticSongSelection", "off")))
        // Retired local planner settings must never opt users into cloud requests.
        selectedAlgorithm.value = if (automatic.value != null || storedAlgorithm == "Fusion") MixAlgorithm.Spotify
            else MixAlgorithm.entries.firstOrNull { it.name == storedAlgorithm } ?: MixAlgorithm.Original
        val storedAnalysis = config.get("analysisAlgorithm", "")
        selectedAnalysisAlgorithm.value = AnalysisAlgorithm.entries.firstOrNull { it.name == storedAnalysis } ?: AnalysisAlgorithm.Legacy
        savedWaveformColors = WaveformColorOverrides.read(config.get("waveformColors", "{}"))
        customWaveformColors.value = savedWaveformColors

        var skipped = 0
        var isolated = 0
        val saved = library.load(onInvalid = { isolated = it }) {
            val data = Json.parseToJsonElement(legacy?.get("plans", "{}") ?: "{}").jsonObject
            buildMap {
                for ((key, value) in data) {
                    val item = runCatching { SavedTransition.read(key, value) }.getOrNull()
                    if (item == null) skipped++ else put(key, item)
                }
            }
        }
        val references = saved.mapNotNull { (key, item) -> item.tracks?.let { key to it } }.toMap()
        verifiedPlans.value = PlaybackPlans(sources = references)
        savedPlans.value = saved.mapValues { it.value.plan }
        libraryReady = true
        archiveOldSettings(oldFile)
        if (skipped + isolated > 0) EventQueue.invokeLater {
            val notices = buildList {
                if (skipped > 0) add("${skipped}组未能迁移，已保留原始 pairs.json")
                if (isolated > 0) add("${isolated}组异常方案已在曲对库内隔离")
            }
            if (running) WorkshopApi.ui.toast(notices.joinToString("\u2002"), WorkshopApi.Ui.ToastType.Warning)
        }
    }

    private fun checkPermission() {
        check(WorkshopApi.manager.isPermissionGranted(PluginPermission.CLASS_TRANSFORM)) { "请授权类变换并重新启用" }
    }

    internal fun playbackChanged(playing: Boolean) {
        val state = activation ?: return
        state.automation.setPlaying(playing)
        state.worker.playingChanged(playing)
    }

    internal fun recordPosition(positionMs: Long) {
        val state = activation ?: return
        val live = bridge?.currentPositionMs()
        if (live != null) {
            state.position = live
            return
        }
        val current = runCatching { WorkshopApi.playback.getCurrentMediaItem() }.getOrNull() ?: return
        state.position = current.id to positionMs
    }

    private fun prepareUpcoming(state: Activation, host: HostPlayback) {
        val queue = runCatching { host.queueStates() }.getOrNull() ?: return
        state.scope.launch {
            val requests = combine(queue, playbackPlans, algorithm, analysisAlgorithm, state.automation.enabled) {
                    value, saved, mode, analysis, enabled ->
                val pair = if (enabled != true) null else host.upcomingTransition(value)?.takeUnless { saved.find(it) != null }
                Triple(pair, mode, analysis)
            }.combine(state.worker.analysisRevision) { request, revision -> request to revision }
            requests.distinctUntilChanged().collectLatest { (request, revision) ->
                val (pair, mode, analysis) = request
                state.local.value = null
                state.enhanced = null
                if (pair == null || state.automation.enabled.value != true) return@collectLatest
                val plan = try {
                    state.worker.planPair(pair.from.path, pair.to.path, mode)
                } catch (failure: CancellationException) {
                    throw failure
                } catch (failure: Exception) {
                    AutoMixLog.failure("实播自动分析 algorithm=$mode mode=$analysis", failure)
                    if (activation === state && state.automation.enabled.value == true &&
                        algorithm.value == mode && analysisAlgorithm.value == analysis &&
                        host.upcomingTransition(queue.value) == pair && !hasSavedTransition(pair)) {
                        updatePlaybackStatus(state, host, "自动分析失败\u2002${failure.detail().take(120)}")
                    }
                    return@collectLatest
                }
                if (activation !== state || state.automation.enabled.value != true ||
                    state.worker.analysisRevision.value != revision || algorithm.value != mode || analysisAlgorithm.value != analysis ||
                    host.upcomingTransition(queue.value) != pair || hasSavedTransition(pair)) {
                    return@collectLatest
                }
                val prepared = PreparedAutoMix(pair.key, plan, mode, analysis, revision)
                state.local.value = pair to prepared
                EventQueue.invokeLater {
                    if (activation !== state || state.automation.enabled.value != true ||
                        state.worker.analysisRevision.value != revision || algorithm.value != mode || analysisAlgorithm.value != analysis ||
                        state.local.value?.second !== prepared || host.upcomingTransition(queue.value) != pair ||
                        hasSavedTransition(pair)) return@invokeLater
                    val position = host.currentPositionMs()?.takeIf { it.first == pair.from.id }?.second
                        ?: state.position?.takeIf { it.first == pair.from.id }?.second
                    val start = (plan.cueA + (-plan.cueB).coerceAtLeast(0.0)) * 1000.0
                    // With no position yet, the planner still checks Pisces' actual position before applying the cue.
                    if (position == null || position + HostPlayback.MIN_LEAD_MS < start) host.rescheduleAutomix(pair.key)
                }
            }
        }
    }

    // Refresh the pending mix only for this pair. Do not restart automatic song selection.
    internal fun presetsChanged(pair: PairSnapshotKey) {
        val state = activation ?: return
        val upcoming = state.local.value?.first ?: return
        if (automatic.value == null || upcoming.key != pair.pair ||
            upcoming.from.path != pair.pathA || upcoming.to.path != pair.pathB) return
        state.transitionRevision.value++
    }

    // A slow network call must never hold up the local planner for the next pair.
    private fun prepareGemini(state: Activation, host: HostPlayback) {
        val queue = host.queueStates()
        fun selectionDone() = !songSelection.value ||
            state.songReady.value?.let { it == host.playingSlot(queue.value) } == true
        val available = combine(state.local, state.automation.enabled, state.songReady, songSelection, queue) {
                local, enabled, _, _, snapshot ->
            local?.takeIf { enabled == true && selectionDone() && it.first == host.upcomingTransition(snapshot) }
        }.distinctUntilChanged()
        state.scope.launch {
            combine(available, automatic, state.automation.playing, state.transitionRevision, host.replayGain?.revisions ?: flowOf(0L)) {
                    local, settings, playing, _, _ -> Triple(local, settings, playing)
            }.collectLatest { (local, settings, playing) ->
                if (settings == null || local == null || !playing || local.second.algorithm != MixAlgorithm.Spotify) {
                    automaticMessage.value = when {
                        state.automation.enabled.value != true -> "请开启 SPW 智能过渡"
                        !playing -> "等待播放"
                        !selectionDone() -> "等待自动匹配"
                        host.upcomingTransition(queue.value)?.let(::hasSavedTransition) == true -> "优先使用已保存方案"
                        else -> "等待下一组过渡"
                    }
                    return@collectLatest
                }
                val (pair, base) = local
                val revision = state.transitionRevision.value
                fun current(): Boolean = activation === state && state.automation.playing.value && selectionDone() &&
                    state.transitionRevision.value == revision &&
                    state.automation.enabled.value == true && state.local.value?.second === base &&
                    algorithm.value == MixAlgorithm.Spotify && automatic.value == settings &&
                    analysisAlgorithm.value == base.analysis && state.worker.analysisRevision.value == base.revision &&
                    host.upcomingTransition(queue.value) == pair && !hasSavedTransition(pair)

                fun inTime(plan: Plan): Boolean {
                    val position = host.currentPositionMs() ?: state.position ?: return false
                    return position.first == pair.from.id &&
                        position.second + HostPlayback.MIN_LEAD_MS < plan.cueA * 1000
                }
                if (!current()) return@collectLatest
                if (!inTime(base.plan)) {
                    automaticMessage.value = "临近切点，沿用本地方案"
                    return@collectLatest
                }
                try {
                    val gains = host.replayGain?.read(pair.from.id, pair.to.id)?.gains ?: PreviewGains()
                    val request = AutomaticRequest(settings) {
                        if (!current() || host.automixEnabled() != true) throw CancellationException("过渡已变更")
                        if (!inTime(base.plan)) throw GeminiFailure("临近切点，沿用本地方案。")
                    }
                    automaticMessage.value = "正在准备 AI 过渡…"
                    val result = state.worker.automaticTransitions(
                        pair.from.path, pair.to.path, base.analysis, gains, request
                    ) { message -> if (current()) automaticMessage.value = message }
                    if (!current()) return@collectLatest
                    val plan = result?.candidates?.firstOrNull()?.plan
                    if (plan == null) {
                        automaticMessage.value = "未保存密钥，沿用本地方案"
                        return@collectLatest
                    }
                    EventQueue.invokeLater {
                        if (!current()) return@invokeLater
                        if (!inTime(base.plan) || !inTime(plan)) {
                            automaticMessage.value = "切点已过，沿用本地方案"
                            return@invokeLater
                        }
                        state.enhanced = base.copy(gemini = plan)
                        val source = if (result.clips == 0) "已复用自动方案" else "已选推荐方案"
                        automaticMessage.value = "$source\u2002${plan.bars}小节"
                        host.rescheduleAutomix(pair.key)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    if (current()) {
                        val reason = (failure as? GeminiFailure)?.message ?: "自动分析失败"
                        automaticMessage.value = "沿用本地方案\u2002$reason"
                        AutoMixLog.failure("Gemini 自动过渡回退本地", failure)
                    }
                }
            }
        }
    }

    private fun preAnalyzeFollowing(state: Activation, host: HostPlayback) {
        data class Lookahead(
            val tracks: List<PlaybackTrack>, val mode: MixAlgorithm, val analysis: AnalysisAlgorithm,
            val immediatePair: UpcomingTransition?
        )
        state.scope.launch {
            combine(host.queueStates(), algorithm, analysisAlgorithm, state.automation.enabled) { queue, mode, analysis, enabled ->
                if (enabled != true) return@combine null
                val count = if (mode == MixAlgorithm.Original) 2 else 3
                val tracks = host.followingTracks(queue, count).drop(1)
                if (tracks.isEmpty()) return@combine null
                // Restart J's wait when A or B changes, even if C stays in place.
                val immediatePair = if (mode == MixAlgorithm.Original) host.upcomingTransition(queue) else null
                Lookahead(tracks, mode, analysis, immediatePair)
            }.distinctUntilChanged().collectLatest { pending ->
                if (pending == null) return@collectLatest
                val revision = state.worker.analysisRevision.value
                kotlinx.coroutines.delay(if (pending.mode == MixAlgorithm.Original) 5_000L else 1_500L)
                for (track in pending.tracks) {
                    if (state.automation.enabled.value != true || revision != state.worker.analysisRevision.value) break
                    try {
                        state.worker.preAnalyze(track.path, pending.mode)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (failure: Exception) {
                        AutoMixLog.failure("队列预分析 algorithm=${pending.mode}", failure)
                        // Upcoming playback can still retry the analysis or use its host fallback.
                    }
                }
            }
        }
    }

    private fun observeMorvanium(state: Activation, host: HostPlayback) {
        val listening = runCatching {
            val target = host.automixToggle
            state.handles += WorkshopApi.hookRegistrar.hookMethod(target.declaringClass.name, target.name,
                target.parameterTypes.map { it.name }, object : MethodHook(50) {
                    override fun after(call: MethodHookParam) {
                        if (call.throwable != null) return
                        // Read after the current event so an internal off/on reschedule is seen as one change.
                        EventQueue.invokeLater { updatePlaybackStatus(state, host) }
                    }
                })
        }.onFailure {
            AutoMixLog.failure("智能过渡开关监听", it)
            System.err.println("AutoMix 智能过渡开关监听失败 · ${it.detail()}")
        }.isSuccess
        updatePlaybackStatus(state, host)
        // Retry if the player is not ready yet or the host lacks a working toggle hook.
        state.scope.launch {
            while (true) {
                if (listening) state.automation.enabled.first { it == null }
                kotlinx.coroutines.delay(1_000L)
                updatePlaybackStatus(state, host)
            }
        }
    }

    private fun install(
        state: Activation,
        host: HostPlayback,
        sidebar: Result<SidebarBridge>,
        liveEffects: Result<HostLiveFxTargets>
    ) {
        if (activation !== state) return
        try {
            checkPermission()
        } catch (failure: Exception) {
            AutoMixLog.failure("实播权限检查", failure)
            updateStatus(state, "接入未启用\u2002${failure.detail()}")
            return
        }

        runCatching {
            host.queueNotifications?.install(WorkshopApi.hookRegistrar::hookMethod)?.let(state.handles::add)
        }.onFailure {
            AutoMixLog.failure("队列提示接入", it)
            System.err.println("AutoMix 队列提示接入失败 · ${it.detail()}")
        }

        runCatching {
            host.replayGain?.install(WorkshopApi.hookRegistrar::hookMethod) { activation === state }?.let(state.handles::add)
        }.onFailure {
            AutoMixLog.failure("音量平衡监听", it)
            System.err.println("AutoMix 音量平衡监听失败 · ${it.detail()}")
        }

        val transition = runCatching {
            val target = host.planner
            state.handles += WorkshopApi.hookRegistrar.hookMethod(target.declaringClass.name, target.name,
                target.parameterTypes.map { it.name }, object : MethodHook(50) {
                    override fun after(call: MethodHookParam) {
                        if (activation !== state || call.throwable != null ||
                            state.automation.enabled.value != true || host.automixEnabled() != true) return
                        try {
                            val upcoming = host.currentTransition()
                            val local = state.local.value
                            val prepared = local?.second?.takeIf {
                                it.algorithm == algorithm.value && it.analysis == analysisAlgorithm.value &&
                                    it.revision == state.worker.analysisRevision.value &&
                                    upcoming == local.first
                            }
                            val enhanced = state.enhanced?.takeIf {
                                automatic.value != null && prepared != null && it.key == prepared.key &&
                                    it.plan === prepared.plan && it.revision == prepared.revision && it.analysis == prepared.analysis
                            }
                            val applicable = playbackPlans.value.forPlayback(upcoming)
                            host.apply(call, applicable, enhanced ?: prepared)?.let { updatePlaybackStatus(state, host, it) }
                        } catch (failure: Exception) {
                            AutoMixLog.failure("应用实播过渡，回退宿主", failure)
                            updatePlaybackStatus(state, host, "已保留宿主过渡\u2002${failure.detail()}")
                        }
                    }
                })
        }
        transition.onFailure { AutoMixLog.failure("实播过渡接入", it) }
        if (transition.isSuccess) liveEffects.onSuccess { effects ->
            val target = effects.lowPassParameters
            runCatching {
                state.handles += WorkshopApi.hookRegistrar.hookMethod(target.declaringClass.name, target.name,
                    target.parameterTypes.map { it.name }, object : MethodHook(50) {
                        override fun after(call: MethodHookParam) {
                            if (activation !== state || call.throwable != null || !host.liveHighPass.value ||
                                state.automation.enabled.value != true) return
                            val cutoff = (call.args.getOrNull(0) as? Double)?.let(HostHighPass::decode) ?: return
                            // Workshop advice leaves the returned reference in place; if rewriting fails, the host's
                            // clamped 18 kHz low-pass buffer remains valid as a safe fallback.
                            val updated = runCatching { HostBassLiveFilter.writeHighPass(call.result, cutoff) }
                                .onFailure { AutoMixLog.failure("实播高通写入", it) }
                                .getOrDefault(false)
                            if (!updated && host.liveHighPass.compareAndSet(true, false)) {
                                AutoMixLog.info("实播高通失效，回退仅试听")
                                updatePlaybackStatus(state, host, "高通仅试听\u2002宿主滤波接入失效")
                            }
                        }
                    })
                host.liveHighPass.value = true
            }.onFailure {
                AutoMixLog.failure("实播高通接入", it)
                System.err.println("AutoMix 实播高通接入失败 · ${it.detail()}")
            }

            effects.session.onSuccess { sessionTargets ->
                runCatching {
                    val controller = HostLiveFxController(sessionTargets, { key, session ->
                        if (activation === state) {
                            val queued = host.rescheduleAutomix(key, session)
                            val status = if (queued) "变速挂载失败，已请求原速重排" else "变速挂载失败，宿主未接受原速重排"
                            updatePlaybackStatus(state, host, status)
                        }
                    }) { detail ->
                        val disabledThreeBand = host.liveThreeBand.compareAndSet(true, false)
                        val disabledReverb = host.liveReverb.compareAndSet(true, false)
                        if (disabledThreeBand || disabledReverb) {
                            updatePlaybackStatus(state, host, "三频段EQ/混响已回退仅试听\u2002$detail")
                        }
                    }
                    val installed = mutableListOf<AutoCloseable>()
                    try {
                        installed += WorkshopApi.hookRegistrar.hookMethod(
                            sessionTargets.installEffects.declaringClass.name,
                            sessionTargets.installEffects.name,
                            sessionTargets.installEffects.parameterTypes.map { it.name },
                            object : MethodHook(50) {
                                override fun after(call: MethodHookParam) {
                                    if (activation !== state) return
                                    controller.onInstallEffects(call.thisObject, call.args.getOrNull(0),
                                        call.throwable == null && call.result == true)
                                }
                            }
                        )
                        installed += WorkshopApi.hookRegistrar.hookMethod(
                            sessionTargets.updateEffects.declaringClass.name,
                            sessionTargets.updateEffects.name,
                            sessionTargets.updateEffects.parameterTypes.map { it.name },
                            object : MethodHook(50) {
                                override fun after(call: MethodHookParam) {
                                    if (activation !== state || call.throwable != null) return
                                    val progress = (call.args.getOrNull(3) as? Double) ?: return
                                    controller.onUpdateEffects(call.args.getOrNull(sessionTargets.updateSessionIndex), progress)
                                }
                            }
                        )
                        installed += WorkshopApi.hookRegistrar.hookMethod(
                            sessionTargets.cleanup.declaringClass.name,
                            sessionTargets.cleanup.name,
                            sessionTargets.cleanup.parameterTypes.map { it.name },
                            object : MethodHook(50) {
                                override fun after(call: MethodHookParam) {
                                    controller.onCleanup(call.args.getOrNull(0))
                                }
                            }
                        )
                    } catch (failure: Throwable) {
                        installed.asReversed().forEach { runCatching { it.close() } }
                        controller.closeAll()
                        throw failure
                    }
                    state.handles.addAll(installed)
                    state.handles += AutoCloseable {
                        host.liveFxController = null
                        host.liveThreeBand.value = false
                        host.liveReverb.value = false
                        controller.closeAll()
                    }
                    host.liveFxController = controller
                    host.liveThreeBand.value = true
                    host.liveReverb.value = true
                }.onFailure {
                    AutoMixLog.failure("实播三频段 EQ 和混响接入", it)
                    System.err.println("AutoMix 实播三频段EQ/混响接入失败 · ${it.detail()}")
                }
            }.onFailure {
                AutoMixLog.failure("实播效果目标解析", it)
                System.err.println("AutoMix 实播效果目标解析失败 · ${it.detail()}")
            }
        }.onFailure { AutoMixLog.failure("实播效果接口", it) }
        val navigation = sidebar.mapCatching { entry ->
            state.handles += entry.register(this) { activation === state }
            entry.sidebarWarning
        }
        synchronized(this) {
            if (activation !== state) return
            availableHost.value = host
        }
        state.scope.launch {
            snapshotFlow { host.masterVolume() }.collect { state.worker.syncPreviewVolume() }
        }
        state.transitionFailure = transition.exceptionOrNull()?.let { "过渡未接入 ${it.detail()}" }
        state.transitionInstalled = transition.isSuccess
        observeMorvanium(state, host)
        AutoMixLog.info("宿主接入 transition=${transition.isSuccess} Morvanium=${state.automation.enabled.value}")
        val messages = listOfNotNull(
            state.transitionFailure ?: morvaniumStatus(state.automation.enabled.value),
            navigation.fold({ warning -> warning?.let { "侧栏不可用，可从模组配置打开\u2002$it" } },
                { "编辑器未接入\u2002${it.detail()}" }),
            host.warnings.filterNot { it.startsWith("过渡\u2002") }.takeIf(List<String>::isNotEmpty)?.joinToString("\u2002")
        )
        updateStatus(state, messages.joinToString("\u2002"))
        state.automation.setPlaying(runCatching { WorkshopApi.playback.isPlaying() }.getOrDefault(false))
        val analysis = AutomaticLibraryAnalysis(state.worker, matchingPreferences, analysisMessage, libraryAnalysisPause) {
            pauseLibraryAnalysis(state, it)
        }
        state.scope.launch {
            analysis.follow(host, state.automation.playing, state.keyRevision)
        }
        if (host.canReorderQueue && activation === state) {
            state.scope.launch {
                AutomaticSongPicker(state.worker, songSelection, analysis, songMessage, state.songReady).follow(
                    host, state.automation.playing, state.keyRevision,
                    position = { host.currentPositionMs() ?: state.position },
                    awaitSavedPlans = {
                        // Startup recovery may relink a saved pair to new media IDs.
                        val pending = state.uiCache.initialLoad
                        if (pending != null && !pending.isCompleted && plans.value.isNotEmpty()) {
                            songMessage.value = "正在核对已保存的过渡…"
                            withTimeoutOrNull(8_000L) { pending.join() }
                                ?: throw GeminiFailure("已保存的过渡仍在核对")
                        }
                    },
                    savedKey = { pair -> playbackPlans.value.savedKey(pair) }
                )
            }
        }
        if (transition.isSuccess && activation === state) {
            prepareUpcoming(state, host)
            prepareGemini(state, host)
            preAnalyzeFollowing(state, host)
        }
        if (navigation.isSuccess && activation === state) prepareEditor(state, host)
    }

    override fun stop() {
        val state = synchronized(this) {
            val enabled = activation ?: return
            activation = null
            running = false
            availableHost.value = null
            if (current === this) current = null
            enabled.manualAnalysis.shutdown()
            AutoMixLog.info("插件停用")
            AutoMixLog.stop()
            enabled
        }
        state.discovery?.interrupt()
        state.scope.cancel()
        EventQueue.invokeLater {
            AutoMixNav.close()
            state.uiCache.clearEdits()
            fallbackUiCache.clearEdits()
            state.handles.asReversed().forEach { handle ->
                runCatching { handle.close() }.onFailure { System.err.println("AutoMix Hook cleanup: ${it.detail()}") }
            }
            state.handles.clear()
        }
        state.worker.stop()
    }
    override fun delete() = stop()
    companion object {
        @Volatile internal var current: MainPlugin? = null
        @JvmStatic fun openPage() { EventQueue.invokeLater { AutoMixNav.requestOpen() } }
        @JvmStatic fun openUserGuide() = openSettingsLink("使用文档", userGuidePage)
        @JvmStatic fun openQQGroup() = openSettingsLink("QQ交流群", URI("https://qm.qq.com/q/mrvvlUR1lK"))

        private fun openSettingsLink(label: String, page: URI) {
            val state = current?.activation ?: return
            state.scope.launch(Dispatchers.IO) {
                try {
                    Desktop.getDesktop().browse(page)
                } catch (failure: Exception) {
                    AutoMixLog.failure("打开$label", failure)
                    EventQueue.invokeLater {
                        WorkshopApi.ui.toast("无法打开$label，请在浏览器打开 $page", WorkshopApi.Ui.ToastType.Error)
                    }
                }
            }
        }

        @JvmStatic fun openLogs() {
            val plugin = current ?: return
            val state = plugin.activation ?: return
            state.scope.launch(Dispatchers.IO) {
                try {
                    Desktop.getDesktop().open(Files.createDirectories(plugin.logDirectory).toFile())
                } catch (failure: Exception) {
                    AutoMixLog.failure("打开诊断日志目录", failure)
                    EventQueue.invokeLater {
                        WorkshopApi.ui.toast("无法打开 AutoMix 数据目录下的 logs 文件夹。", WorkshopApi.Ui.ToastType.Error)
                    }
                }
            }
        }
    }
}

private fun Throwable.detail() = cause?.message ?: message ?: javaClass.simpleName

class PlaybackEvents : PlaybackExtensionPoint {
    override fun onIsPlayingChanged(isPlaying: Boolean) { MainPlugin.current?.playbackChanged(isPlaying) }
    override fun onPositionUpdated(position: Long) { MainPlugin.current?.recordPosition(position) }
    override fun onSeekTo(position: Long) { MainPlugin.current?.recordPosition(position) }
    override fun onStateChanged(state: PlaybackExtensionPoint.State) {
        if(state==PlaybackExtensionPoint.State.Idle || state==PlaybackExtensionPoint.State.Ended)
            MainPlugin.current?.playbackChanged(false)
    }
}

@file:OptIn(
    androidx.compose.runtime.InternalComposeApi::class,
    androidx.compose.ui.ExperimentalComposeUiApi::class,
    com.moriafly.salt.ui.UnstableSaltUiApi::class,
    com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class
)
package automix

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.moriafly.salt.ui.SaltConfigs
import com.moriafly.salt.ui.SaltDynamicColors
import com.moriafly.salt.ui.SaltShapes
import com.moriafly.salt.ui.SaltTextStyles
import com.moriafly.salt.ui.SaltTheme
import com.moriafly.salt.ui.screen.BasicScreen

@Composable
internal fun NativeEditor(plugin: MainPlugin, skin: Skin, locateButton: HostLocateButton?, onBack: () -> Unit) {
    val scope = rememberCoroutineScope()
    val allPlans by plugin.plans.collectAsState()
    val savedPlans by plugin.activePlans.collectAsState()
    val host by plugin.hosts.collectAsState()
    val saltColors = remember(skin) { skin.toSaltColors() }
    val saltTextStyles = remember(skin) {
        SaltTextStyles(
            main = skin.main,
            sub = skin.sub,
            paragraph = skin.paragraph,
            largeTitle = skin.largeTitle
        )
    }
    val saltShapes = remember(skin) {
        SaltShapes(
            small = skin.smallShape,
            medium = skin.cardShape,
            large = skin.largeShape
        )
    }
    SaltTheme(
        configs = SaltConfigs.default(isDarkTheme = skin.isDark),
        dynamicColors = SaltDynamicColors(light = saltColors, dark = saltColors),
        textStyles = saltTextStyles,
        shapes = saltShapes
    ) {
        CompositionLocalProvider(LocalSkin provides skin) {

            val cache = plugin.uiCache
            val algorithm by plugin.algorithm.collectAsState()
            val analysisAlgorithm by plugin.analysisAlgorithm.collectAsState()
            val pageEntering = LocalAutoMixPageEntering.current
            val pageClosing = LocalAutoMixPageClosing.current
            val canCommitState = rememberUpdatedState(!pageEntering && !pageClosing)
            val state = remember(plugin, cache, scope) { EditorLibraryState(plugin, cache, scope, canCommitState) }
            val pair = state.displayedPair
            val playlistTab = state.playlistTab
            val queueScroll = rememberLazyListState()
            val playlistScroll = if (playlistTab == "queue") queueScroll else key(
                playlistTab, state.selectedPlaylistId.takeIf { playlistTab == "playlists" }
            ) {
                rememberLazyListState()
            }
            state.Observe(host, analysisAlgorithm, playlistScroll)
            fun openSongPicker() {
                if (state.playlistTab == "custom") playlistScroll.requestScrollToItem(0)
                state.selectTab("custom")
            }
            val panelContent = rememberUpdatedState<@Composable (Modifier, (() -> Unit)?) -> Unit>({ modifier, removeCurrent ->
                state.PlaylistPanel(modifier, removeCurrent, host, savedPlans, allPlans.keys, playlistScroll, locateButton)
            })
            // Keep the list's scroll, focus and search state when the editor switches to another pair.
            val playlistPanel = remember {
                movableContentOf<Modifier, (() -> Unit)?> { modifier, removeCurrent ->
                    panelContent.value(modifier, removeCurrent)
                }
            }

            AutoMixMenuBackdrop(Modifier.fillMaxSize(), enabled = !pageEntering && !pageClosing) {
                BasicScreen(
                    onBack = onBack,
                    modifier = Modifier.fillMaxSize().background(skin.pageBackground),
                    title = "AutoMix",
                    toolButtons = { EditorHeaderActions(skin, plugin, algorithm, analysisAlgorithm) },
                    contentPadding = PaddingValues(0.dp)
                ) { insets ->
                    val titleBarInset = insets.calculateTopPadding()
                    BoxWithConstraints(Modifier.fillMaxSize()) {
                        val playlistModifier = Modifier
                            .width((maxWidth * 0.31f).coerceIn(310.dp, 376.dp))
                            .fillMaxHeight()
                            .padding(top = titleBarInset)
                        val outgoing = pair.outgoing
                        val incoming = pair.incoming
                        if (outgoing != null && incoming != null) {
                            key(outgoing.id, incoming.id) {
                                val planKey = pairKey(outgoing.id, incoming.id)
                                PairWorkspace(
                                    plugin = plugin,
                                    a = outgoing,
                                    b = incoming,
                                    covers = state.covers,
                                    savedPlan = savedPlans[planKey]?.takeIf {
                                        plugin.savedTracks(planKey)?.matchesPaths(outgoing.path, incoming.path) == true
                                    },
                                    algorithm = algorithm,
                                    analysisAlgorithm = analysisAlgorithm,
                                    writingPlans = state.writingPlans,
                                    titleBarInset = titleBarInset,
                                    onPinPair = { if (state.following) state.showPair(pair) },
                                    onTrackAnalyzed = { path, metadata ->
                                        if (metadata.bpm != null || state.trackMetadata[path]?.bpm == null) {
                                            state.putTrackMetadata(path, metadata)
                                        }
                                    },
                                    playlistPanel = { removeCurrent -> playlistPanel(playlistModifier, removeCurrent) }
                                )
                            }
                        } else {
                            val scroll = rememberScrollState()
                            Row(Modifier.fillMaxSize()) {
                                Box(
                                    Modifier.weight(1f).fillMaxHeight().verticalScroll(scroll),
                                    contentAlignment = Alignment.TopCenter
                                ) {
                                    Column(
                                        Modifier
                                            .widthIn(max = 1100.dp)
                                            .fillMaxWidth()
                                            .padding(start = 20.dp, end = 10.dp, top = titleBarInset + 8.dp, bottom = 20.dp + playerBarInset),
                                        verticalArrangement = Arrangement.spacedBy(12.dp)
                                    ) {
                                        SaltCard {
                                            Label(outgoing?.let { "为《${it.title}》找下一首" } ?: "先选一首喜欢的歌")
                                            Label("可以手选下一首，也可以从已分析的歌曲里找。选好两首后就能设计和试听转场。", small = true)
                                            Chip("去选歌", primary = true, compact = true, click = ::openSongPicker)
                                            val note = state.message.ifBlank { if (state.following) state.queue.nextPairNote else "" }
                                            if (note.isNotBlank()) Label(note, small = true)
                                        }
                                    }
                                }
                                playlistPanel(playlistModifier, null)
                            }
                        }
                    }
                }
            }
        }
    }
}

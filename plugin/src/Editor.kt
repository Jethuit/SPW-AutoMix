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
internal fun AutoMixTheme(skin: Skin, useHostTextStyles: Boolean = false, content: @Composable () -> Unit) {
    val saltColors = remember(skin) { skin.toSaltColors() }
    val saltTextStyles = remember(skin, useHostTextStyles) {
        SaltTextStyles(
            main = if (useHostTextStyles) skin.main else skin.type.body,
            sub = if (useHostTextStyles) skin.sub else skin.type.control,
            paragraph = if (useHostTextStyles) skin.paragraph else skin.type.paragraphText,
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
        CompositionLocalProvider(LocalSkin provides skin, content = content)
    }
}

@Composable
internal fun NativeEditor(plugin: MainPlugin, skin: Skin, locateButton: HostLocateButton?, onBack: () -> Unit) {
    val scope = rememberCoroutineScope()
    val allPlans by plugin.plans.collectAsState()
    val savedPlans = plugin.playbackPlans.collectAsState().value.active
    val host by plugin.hosts.collectAsState()
    AutoMixTheme(skin) {
        val cache = plugin.uiCache
        val algorithm by plugin.algorithm.collectAsState()
        var selectionNeedsKey by remember(plugin, plugin.keyRevision()) { mutableStateOf(false) }
        val analysisAlgorithm by plugin.analysisAlgorithm.collectAsState()
        val pageEntering = LocalAutoMixPageEntering.current
        val pageClosing = LocalAutoMixPageClosing.current
        val canCommitState = rememberUpdatedState(!pageEntering && !pageClosing)
        val state = remember(plugin, cache, scope) { EditorLibraryState(plugin, cache, scope, canCommitState) }
        val pair = state.displayedPair
        val queueScroll = rememberLazyListState()
        val recommendationScroll = key(pair.outgoing?.id) { rememberLazyListState() }
        val activeTabScroll = key(state.playlistTab, state.selectedPlaylistId) { rememberLazyListState() }
        val playlistScroll = when (state.panelView) {
            "queue" -> queueScroll
            "recommend" -> recommendationScroll
            "search" -> rememberLazyListState()
            else -> activeTabScroll
        }
        state.Observe(host, analysisAlgorithm, playlistScroll)
        val recommendations = rememberRecommendations(state)
        val panelContent = rememberUpdatedState<@Composable (Modifier) -> Unit>({ modifier ->
            state.PlaylistPanel(modifier, host, savedPlans, allPlans.keys, playlistScroll, locateButton, recommendations)
        })
        // Keep the list's scroll, focus and search state when the editor switches to another pair.
        val playlistPanel = remember {
            movableContentOf<Modifier> { modifier ->
                panelContent.value(modifier)
            }
        }

        AutoMixMenuBackdrop(Modifier.fillMaxSize(), enabled = !pageEntering && !pageClosing) {
            BasicScreen(
                onBack = onBack,
                modifier = Modifier.fillMaxSize().background(skin.pageBackground),
                title = "AutoMix",
                toolButtons = { EditorHeaderActions(state, recommendations) { selectionNeedsKey = it } },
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
                        key(outgoing.id, incoming.id, outgoing.path, incoming.path) {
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
                                selectionNeedsKey = selectionNeedsKey,
                                analysisAlgorithm = analysisAlgorithm,
                                following = state.following,
                                waitingForSong = state.following && plugin.waitingForNextSong(),
                                writingPlans = state.writingPlans,
                                titleBarInset = titleBarInset,
                                replaceSongAction = { enabled -> state.ReplaceSongAction(pair, enabled) },
                                onPickStart = state::openStartPicker,
                                onPinPair = { state.showPair(pair) },
                                onTrackAnalyzed = { path, metadata ->
                                    if (metadata.bpm != null || state.trackMetadata[path]?.bpm == null) {
                                        state.putTrackMetadata(path, metadata)
                                    }
                                },
                                playlistPanel = { playlistPanel(playlistModifier) }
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
                                        if (outgoing == null && state.queueLoading && !state.choosingStart) {
                                            Label("正在读取播放队列…", small = true)
                                        } else if (outgoing == null) {
                                            Label("选择起始歌曲")
                                            Label("从右侧曲库搜索歌曲，或从队列和歌单中选择。", small = true)
                                        } else {
                                            PickerSong(outgoing, state.covers, Modifier.fillMaxWidth()
                                                .clickable(onClickLabel = "更换起始歌曲", onClick = state::openStartPicker)
                                                .padding(6.dp))
                                            Label("从右侧选一首歌，试听它和《${outgoing.title}》的过渡。", small = true)
                                            Chip("更换起始歌曲", compact = true, click = state::openStartPicker)
                                        }
                                        val note = state.message.ifBlank { if (state.following) state.queue.nextPairNote else "" }
                                        if (!state.queueLoading && note.isNotBlank()) Label(note, small = true)
                                    }
                                    if (selectionNeedsKey) {
                                        SaltCard { TransitionKeyNotice(plugin.configEmbedded) }
                                    }
                                }
                            }
                            playlistPanel(playlistModifier)
                        }
                    }
                }
            }
        }
    }
}

package automix

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.sound.sampled.AudioFileFormat
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioInputStream
import javax.sound.sampled.AudioSystem
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

fun main(args: Array<String>) {
    val (outgoing, outgoingFeatures) = fixture(120.0, "9B")
    val (incoming, incomingFeatures) = fixture(125.0, "10B")
    val comparison = SpotifyMixPlanning.transition(outgoing, incoming, outgoingFeatures, incomingFeatures)
    val plan = comparison.plan
    check(plan.valid() && plan.window(120_000, 120_000)?.durationMs == 8000L) { comparison }
    check(plan.cueA + plan.duration in 90.0..119.7 && plan.cueB in 0.0..24.0)
    check(comparison.reasons.first().contains("强拍窗口"))
    val lowConfidence = SpotifyMixPlanning.transition(outgoing, incoming.copy(bpmConfidence = 0.1),
        outgoingFeatures, incomingFeatures)
    check(!lowConfidence.plan.snap && lowConfidence.plan.window(120_000, 120_000) != null)
    check("不锁拍" in lowConfidence.reasons.first())

    val (denseA, featureA) = fixture(120.0, "9B", activity = 0.7f)
    val (denseB, featureB) = fixture(120.0, "9B", activity = 0.7f)
    val dense = SpotifyMixPlanning.transition(denseA, denseB, featureA, featureB).plan
    check(dense.volume == "mix-handoff" && dense.filter == "low-out")
    println("PASS 120/125 BPM four-bar plan, playback window, and adaptive envelope")
    checkBeatSearch(outgoing, outgoingFeatures)
    checkQuietProgramAndGainCurves()

    val profiles = listOf(
        fixture(125.0, "10B").first, fixture(156.0, "3A").first, fixture(120.0, "9B").first,
        null, fixture(122.0, "9B").first, fixture(122.0, "9B").first
    )
    val input = profiles.mapIndexed { i, profile -> profile?.let { SpotifyMixPlanning.sequenceTrack(i, it, null) } }
    val ordered = SpotifyMixPlanning.sequence(input)
    check(ordered.all.sorted() == input.indices.toList() && ordered.all.last() == 3)
    check(ordered.matched.toSet() == setOf(0, 2, 4, 5) && ordered.weakLinks == 2) { ordered }
    check(SpotifyMixPlanning.sequence(emptyList()).weakLinks == 0)
    val anchored = SpotifyMixPlanning.sequence(input, anchorFirst = true)
    check(anchored.all.first() == 0 && anchored.all.sorted() == input.indices.toList())
    checkDirectedEdges()
    checkOriginalQueueAnchor()
    checkQueueReordering()
    println("PASS harmonic sequencing, duplicate tracks, and unavailable entries")
    checkIdleAnalysisAfterCancellation()

    if (args.isNotEmpty()) {
        check(args.size == 1) { "Expected a scratch directory" }
        checkNativeQueueBatch()
        val root = Files.createTempDirectory(Path.of(args.single()), "spotify-mix-")
        checkAuditionLoudness(root)
        val a = synthesize(root.resolve("outgoing.wav"), 120.0, doubleArrayOf(196.0, 247.0, 294.0))
        val b = synthesize(root.resolve("incoming.wav"), 125.0, doubleArrayOf(294.0, 370.0, 440.0))
        validateCache(root.resolve("cache"), a.toString(), b.toString())
        if (Worker::class.java.getResource("/automix-runtime.zip") != null) {
            verifyProgressiveBeats(root.resolve("ai"), a.toString(), b.toString())
        }
    }
}

private fun checkIdleAnalysisAfterCancellation() {
    val started = CountDownLatch(1)
    val interrupted = CountDownLatch(1)
    val release = CountDownLatch(1)
    val backgroundRuns = AtomicInteger()
    TrackAnalysisScheduler<String, String>().use { scheduler ->
        Executors.newVirtualThreadPerTaskExecutor().use { requests ->
            val foreground = requests.submit<String> {
                scheduler.await("track", AnalysisPriority.Editor) {
                    started.countDown()
                    try {
                        check(release.await(10, TimeUnit.SECONDS))
                        error("Foreground analysis was not interrupted")
                    } catch (failure: InterruptedException) {
                        interrupted.countDown()
                        check(release.await(10, TimeUnit.SECONDS))
                        throw failure
                    }
                }
            }
            try {
                check(started.await(10, TimeUnit.SECONDS))
                check(foreground.cancel(true))
                check(interrupted.await(10, TimeUnit.SECONDS))
                val analyze: (AnalysisPriority) -> String = {
                    check(release.count == 0L)
                    backgroundRuns.incrementAndGet()
                    "full analysis"
                }
                val first = scheduler.offerIdle("track", analyze)
                val second = scheduler.offerIdle("track", analyze)
                check(!first.isDone && !second.isDone)
                release.countDown()
                check(first.get(10, TimeUnit.SECONDS) == "full analysis")
                check(second.get(10, TimeUnit.SECONDS) == "full analysis")
                check(backgroundRuns.get() == 1)
            } finally {
                release.countDown()
            }
        }
    }
    println("PASS idle analysis retries an abandoned decode and shares its replacement")
}

private fun checkAuditionLoudness(root: Path) {
    fun tone(name: String, amplitude: Double): String {
        val frames = 48_000 * 7
        val pcm = ByteBuffer.allocate(frames * 2).order(ByteOrder.LITTLE_ENDIAN)
        repeat(frames) { i ->
            val level = sin(2.0 * PI * 440.0 * i / 48_000) * amplitude
            pcm.putShort((level * Short.MAX_VALUE).toInt().toShort())
        }
        val path = root.resolve(name)
        val format = AudioFormat(48_000f, 16, 1, true, false)
        AudioInputStream(ByteArrayInputStream(pcm.array()), format, frames.toLong()).use {
            AudioSystem.write(it, AudioFileFormat.Type.WAVE, path.toFile())
        }
        return path.toString()
    }
    fun rms(wav: ByteArray, startMs: Long): Double {
        val pcm = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        pcm.position(44 + startMs.toInt() * 48 * 4)
        val count = 24_000 * 2
        var sum = 0.0
        repeat(count) {
            val sample = pcm.short.toDouble()
            sum += sample * sample
        }
        return sqrt(sum / count)
    }
    val a = tone("loud.wav", 0.4)
    val b = tone("quiet.wav", 0.1)
    val plan = Plan(3.0, 0.0, 120.0, 120.0, 1, "smooth", false, 0.5, eq = "none")
    val window = checkNotNull(plan.window(7_000, 7_000))
    val natural = AuditionLoudness(balanceEnabled = false)
    val balanced = AuditionLoudness(balanceEnabled = true, gainA = -6.0206f, gainB = 6.0206f)
    val before = 1_000L
    val after = window.previewBeforeMs + window.durationMs + 1_000
    val raw = DspPreview.render(a, b, 7.0, plan, window, natural.gains)
    val adjusted = DspPreview.render(a, b, 7.0, plan, window, balanced.gains)
    check(abs(rms(raw, before) / rms(raw, after) - 4.0) < 0.01)
    check(abs(rms(adjusted, before) / rms(raw, before) - 0.5) < 0.01)
    check(abs(rms(adjusted, after) / rms(raw, after) - 2.0) < 0.01)
    check(AuditionLoudness(balanceEnabled = true, gainA = -3f).gains == PreviewGains(-3f, 0f))
    check(natural.explanation(-12.0, -24.0).contains("− A -12.0 dB"))
    val protected = DspPreview.render(a, b, 7.0, plan, window, PreviewGains(16f))
    val pcm = ByteBuffer.wrap(protected).order(ByteOrder.LITTLE_ENDIAN).apply { position(44) }
    var peak = 0
    while (pcm.hasRemaining()) peak = maxOf(peak, abs(pcm.short.toInt()))
    check(peak <= 29_210) { "Audition limiter exceeded -1 dBTP: $peak" }
    println("PASS audition preserves source loudness with balance off, applies ReplayGain with balance on, and limits peaks")
}

private fun checkNativeQueueBatch() = runBlocking {
    val loader = HostPlayback::class.java.classLoader
    val symbols = HostSymbols.read(HostSymbols.source(loader), loader)
    val queue = symbols.named("com.xuncorp.spc.core.queue.PlaybackQueue")
    val item = symbols.named("com.xuncorp.spc.core.queue.PlaybackQueueItem")
    val state = symbols.named("com.xuncorp.spc.core.queue.PlaybackQueueState")
    val nativeQueue = symbols.resolve(queue).getConstructor().newInstance()
    val queueStates = symbols.method(queue.method("test native queue state") {
        it.isPublic && it.symbol.descriptor == "()Lkotlinx/coroutines/flow/StateFlow;"
    }.symbol)
    val setQueue = symbols.method(queue.method("test initialize native queue") {
        it.isPublic && it.symbol.descriptor == "(Ljava/util/List;ILkotlin/coroutines/Continuation;)Ljava/lang/Object;"
    }.symbol)
    val itemId = symbols.field(item.dataField("id", "I"))
    val normalQueue = symbols.field(state.dataField("normalQueue", "Ljava/util/List;"))
    val normalIndex = symbols.field(state.dataField("normalIndex", "I"))
    val tracks = listOf("played", "current", "next", "later", "last")
    suspendCoroutineUninterceptedOrReturn<Any?> { setQueue.invoke(nativeQueue, tracks, 1, it) }

    val states = queueStates.invoke(nativeQueue) as StateFlow<*>
    val original = normalQueue.get(states.value) as List<*>
    val ids = original.map(itemId::getInt)
    val initial = QueueOrder(ids, 1, false)
    val indices = listOf(0, 1, 4, 3, 2)
    val target = indices.map(ids::get)
    val batch = HostQueueBatch(symbols, queue, itemId, queueStates)
    val publications = mutableListOf<Any?>()
    val collector = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
        states.collect { publications.add(it) }
    }
    try {
        check(batch.reorder(nativeQueue, initial, target) { false } == null)
        check(batch.reorder(nativeQueue, initial, target) { true } == QueueReorderOutcome(true, 1))
        val after = states.value
        val ordered = normalQueue.get(after) as List<*>
        check(normalIndex.getInt(after) == 1)
        check(indices.indices.all { ordered[it] === original[indices[it]] })
        check(batch.reorder(nativeQueue, initial, target) { true } == QueueReorderOutcome(false, 0))
        check(publications.size == 2 && publications.last() === after) { "Native queue published more than once" }
    } finally {
        collector.cancel()
    }
    println("PASS native upcoming reorder preserves the current entry and publishes once")
}

private fun checkDirectedEdges() {
    val (legacy, _) = fixture(120.0, "8B")
    fun key(camelot: String) = DspTonality.Key(camelot, camelot)
    val outgoing = legacy.copy(outroBpm = 124.0, outroKey = key("2B"))
    val third = legacy.copy(introBpm = 80.0, introKey = key("10B"))
    val second = legacy.copy(introBpm = 124.0, introKey = key("2B"), outroBpm = 80.0, outroKey = key("10B"))
    val summaries = listOf(outgoing, third, second).mapIndexed { index, profile ->
        SpotifyMixPlanning.sequenceTrack(index, profile, null)
    }
    val ordered = SpotifyMixPlanning.sequence(summaries, anchorFirst = true)
    check(ordered.all == listOf(0, 2, 1) && ordered.weakLinks == 0) { ordered }
    println("PASS directed G sequencing uses each outgoing tail and incoming intro")
}

private fun verifyProgressiveBeats(root: Path, a: String, b: String) = runBlocking {
    val worker = Worker(root, analysisMode = { AnalysisAlgorithm.Ai })
    try {
        val start = System.nanoTime()
        val initial = worker.analyzePair(a, b, MixAlgorithm.Spotify)
        val initialMs = (System.nanoTime() - start) / 1_000_000
        check(initial.recommendation.plan.valid() && initial.hasPendingBeats)
        check(initial.a.profile.beatCoverage == BeatCoverage.Outro && initial.b.profile.beatCoverage == BeatCoverage.Intro) {
            "AI scope: ${initial.a.profile.analyzer}/${initial.a.profile.beatCoverage}, ${initial.b.profile.analyzer}/${initial.b.profile.beatCoverage}"
        }
        check(initial.a.profile.beats.all { it >= 12.0 } && initial.b.profile.beats.all { it <= 60.0 })
        check(TrackAnalysisMetadata(initial.a.profile).bpm == null)
        check(TrackAnalysisMetadata(initial.b.profile).bpm == null)
        val (fullA, fullB) = initial.completedTracks()
        check(fullA.profile.beatCoverage == BeatCoverage.Full && fullB.profile.beatCoverage == BeatCoverage.Full)
        check(fullA.profile.beats.any { it < 12.0 } && fullB.profile.beats.any { it >= 60.0 })
        val metadata = worker.cachedTrackMetadata(listOf(a, b))
        check(metadata.getValue(a) == TrackAnalysisMetadata(fullA.profile))
        check(metadata.getValue(b) == TrackAnalysisMetadata(fullB.profile))
        val reopened = worker.analyzePair(a, b, MixAlgorithm.Spotify)
        check(!reopened.hasPendingBeats && reopened.a.profile.beats.contentEquals(fullA.profile.beats))
        println("PASS Beat This! edge-first pair in ${initialMs} ms, deferred coverage, and complete SQLite cache")
    } finally {
        worker.stop()
    }
}

private fun checkBeatSearch(outgoing: DspProfile, features: DspMixFeatures) {
    fun plan(bpm: Double): DspRecommendation {
        val (incoming, incomingFeatures) = fixture(bpm, "9B")
        return SpotifyMixPlanning.transition(outgoing, incoming, features, incomingFeatures)
    }
    val short = plan(135.0)
    check(short.plan.snap && short.plan.bars == 1 && Plan.read(short.plan.json()) == short.plan) { short }
    val half = plan(60.0)
    check(half.plan.snap && "倍半速" in half.reasons.first()) { half }
    val wide = plan(93.0)
    check(!wide.plan.snap && "不锁拍" in wide.reasons.first() && wide.plan.window(120_000, 120_000) != null) { wide }
    val ordinary = SpotifyMixPlanning.transition(
        outgoing.copy(downbeats = doubleArrayOf()), outgoing, features, features
    )
    check(ordinary.plan.snap && "普通拍点" in ordinary.reasons.first()) { ordinary }
    val coarse = SpotifyMixPlanning.transition(outgoing, outgoing, null, features)
    check(!coarse.plan.snap && "不锁拍" in coarse.reasons.first() && coarse.plan.window(120_000, 120_000) != null)
    println("PASS one-bar beatmatch, half/double tempo, regular-beat search, and unaligned spectral handoff")
}

private fun checkQuietProgramAndGainCurves() {
    val (outgoing, outFeatures) = fixture(120.0, "9B")
    val (incoming, inFeatures) = fixture(90.0, "8B")
    val tail = outFeatures.copy(loudness100ms = FloatArray(1200) { i ->
        when {
            i < 1140 -> -14f
            i < 1180 -> -47f
            else -> -110f
        }
    })
    val head = inFeatures.copy(audibleStart = 8.0, loudness100ms = FloatArray(1200) { i ->
        when {
            i < 32 -> -110f
            i < 80 -> -44f
            else -> -14f
        }
    })
    val measuredTail = MixLoudness(outgoing, tail)
    val measuredHead = MixLoudness(incoming, head)
    check(measuredTail.audibleEnd in 117.9..118.2 && measuredHead.audibleStart in 3.0..3.2)
    val p = SpotifyMixPlanning.transition(outgoing, incoming, tail, head).plan
    check(!p.snap && p.cueB >= 3.0 && p.window(120_000, 120_000) != null) { p }
    val coarse = SpotifyMixPlanning.transition(outgoing, incoming, null, null).plan
    check(coarse.cueB == 0.0 && !coarse.snap && coarse.volume == "mix-power") { coarse }

    fun overlap(curve: String): Int {
        val plan = p.copy(volume = curve, swap = 0.43)
        val window = checkNotNull(plan.window(120_000, 120_000))
        val knots = window.gains(plan)
        check(knots.first().second == 1.0 && knots.first().third == 0.0)
        check(knots.last().second == 0.0 && knots.last().third == 1.0)
        check(knots.all { (_, a, b) -> abs(a * a + b * b - 1.0) < 1e-9 })
        check(knots.any { (phase, a, b) -> abs(phase - 0.43) < 1e-6 && abs(a - b) < 1e-6 })
        check(Plan.read(plan.json()) == plan)
        return knots.count { (_, a, b) -> a > 0.4 && b > 0.4 }
    }
    check(overlap("mix-handoff") < overlap("mix-power"))
    println("PASS short-term analysis recognizes quiet audio, and automatic envelopes retain mix power")
}

private fun checkOriginalQueueAnchor() {
    val current = fixture(129.0, "9B").first.copy(lufs2s = DoubleArray(60) { if (it >= 52) -2.0 else -14.0 })
    val upcoming = listOf(120.0, 123.0, 126.0).map { fixture(it, "9B").first }
    val profiles = listOf(current) + upcoming

    val unanchored = DspPlanning.sequence(profiles)
    check(unanchored.all == listOf(1, 2, 3, 0)) { unanchored }
    val anchored = DspPlanning.sequence(profiles, anchorFirst = true)
    check(anchored.all == listOf(0, 3, 2, 1) && anchored.weakLinks == 0) { anchored }

    for (unavailable in listOf(null, current.copy(bpmConfidence = 0.1))) {
        val result = DspPlanning.sequence(listOf(unavailable) + upcoming, anchorFirst = true)
        check(result.all.first() == 0 && result.all.sorted() == profiles.indices.toList()) { result }
    }
    println("PASS original queue sequencing optimizes the first transition from the playing track")
}

private fun checkQueueReordering() = runBlocking {
    val initial = QueueOrder(listOf(43, 3, 51, 52, 19, 24), currentIndex = 1, shuffled = false)
    val target = listOf(43, 3, 24, 51, 19, 52)
    var state = initial
    val outcome = applyUpcomingQueueOrder(initial, target, { state }) { before, from, to ->
        check(from >= initial.fixedPrefix && to >= initial.fixedPrefix)
        state = before.copy(ids = before.ids.toMutableList().apply { add(to, removeAt(from)) })
        state
    }
    check(outcome.complete && outcome.moves == 2 && state.ids == target && state.currentIndex == initial.currentIndex)

    val stale = applyUpcomingQueueOrder(initial, target, { state }) { _, _, _ -> error("Stale reorder must not move") }
    check(!stale.complete && stale.moves == 0)
    state = initial
    val duringPlaybackChange = applyUpcomingQueueOrder(initial, target, { state }) { before, from, to ->
        state = before.copy(
            ids = before.ids.toMutableList().apply { add(to, removeAt(from)) }, currentIndex = 2
        )
        state
    }
    check(!duringPlaybackChange.complete && state.currentIndex == 2)
    val shuffled = initial.copy(shuffled = true)
    val skipped = applyUpcomingQueueOrder(shuffled, target, { shuffled }) { _, _, _ -> error("Shuffle must not move") }
    check(!skipped.complete && skipped.moves == 0)
    println("PASS current queue keeps its playback anchor and stops on stale order or playback changes")
}

private fun fixture(bpm: Double, key: String, activity: Float = 0.08f): Pair<DspProfile, DspMixFeatures> {
    val duration = 120.0
    val times = DoubleArray((duration * bpm / 60).toInt()) { it * 60 / bpm }
    val downbeats = times.filterIndexed { index, _ -> index % 4 == 0 }.toDoubleArray()
    val profile = DspProfile(duration, bpm, 0.9, times, downbeats, key, key, -14.0,
        DoubleArray(60) { -14.0 }, DoubleArray(120) { 0.4 }, 0.4, 0.4)
    val width = DspMixFeatures.WIDTH
    val features = DspMixFeatures(times, FloatArray(times.size * width) { i ->
        when (i % width) {
            0, DspMixFeatures.CHROMA -> 1f
            DspMixFeatures.LEVEL -> 0.9f
            DspMixFeatures.VOICE -> activity
            DspMixFeatures.BASS -> 0.4f
            else -> 0f
        }
    }, FloatArray(times.size), FloatArray(times.size), 1.0, times.last())
    return profile to features
}

private fun synthesize(path: Path, bpm: Double, pitches: DoubleArray): Path {
    val rate = 22050
    val count = 72 * rate
    val samples = ByteBuffer.allocate(count * 2).order(ByteOrder.LITTLE_ENDIAN)
    val random = Random(11)
    val period = 60.0 / bpm
    for (i in 0 until count) {
        val time = i.toDouble() / rate
        val beat = (time / period).toInt()
        val bar = beat / 4
        val phase = time - beat * period
        val accent = if (beat % 4 == 0) 0.50 else 0.32
        val kick = accent * sin(2 * PI * (55 * phase + 0.9 * (1 - exp(-30 * phase)))) * exp(-40 * phase)
        val snare = (random.nextDouble() * 2 - 1) * exp(-65 * phase) * if (beat % 2 == 0) 0.025 else 0.18
        val root = pitches[bar / 4 % pitches.size]
        val harmonyGain = if (bar in 5..29) 0.033 else 0.012
        val chord = harmonyGain * (sin(2 * PI * root * time) + sin(2 * PI * pitches[1] * time) + sin(2 * PI * pitches[2] * time))
        val tail = ((71.75 - time) / 1.5).coerceIn(0.0, 1.0)
        samples.putShort(((kick + snare + chord) * tail * 30_000).toInt().toShort())
    }
    val format = AudioFormat(rate.toFloat(), 16, 1, true, false)
    AudioInputStream(ByteArrayInputStream(samples.array()), format, count.toLong()).use {
        AudioSystem.write(it, AudioFileFormat.Type.WAVE, path.toFile())
    }
    return path
}

private fun validateCache(root: Path, a: String, b: String) {
    val decodes = AtomicInteger()
    val slowPath = Path.of(a).toRealPath()
    val started = CountDownLatch(1)
    val release = CountDownLatch(1)
    DspTrackCache(root, decode = { path ->
        decodes.incrementAndGet()
        if (Path.of(path) == slowPath) {
            started.countDown()
            check(release.await(30, TimeUnit.SECONDS)) { "Background fixture was not released" }
        }
        DspPcm.read(path, 22_050, 1)
    }).use { cache ->
        val start = System.nanoTime()
        val (legacy, editor, second) = Executors.newVirtualThreadPerTaskExecutor().use { requests ->
            val background = requests.submit<DspProfile> { cache.profile(a, AnalysisPriority.Background) }
            try {
                check(started.await(30, TimeUnit.SECONDS)) {
                    if (background.isDone) background.get() // Surface failures before the decode stage.
                    "Background analysis did not enter the decoder"
                }
                val joining = requests.submit<Pair<DspTrack, DspMixFeatures?>> { cache.trackAndMix(a) }
                val urgent = requests.submit<Pair<DspProfile, DspMixFeatures>> { cache.mix(b, AnalysisPriority.Playback) }
                val playback = urgent.get(30, TimeUnit.SECONDS)
                release.countDown()
                Triple(background.get(30, TimeUnit.SECONDS), joining.get(30, TimeUnit.SECONDS), playback)
            } finally {
                release.countDown()
            }
        }
        val first = cache.mix(a)
        val coldMs = (System.nanoTime() - start) / 1_000_000
        check(decodes.get() == 2 && first.first === legacy && first.first === editor.first.profile)
        check(first.second === editor.second)
        check(abs(first.first.bpm - 120.0) < 1.0 && abs(second.first.bpm - 125.0) < 1.0) {
            "BPM estimates: ${first.first.bpm}, ${second.first.bpm}"
        }
        val warmStart = System.nanoTime()
        DspTrackCache(root, decode = { error("A warm SQLite cache must not decode") }).use { warm ->
            val (firstWarm, featuresWarm) = warm.mix(a)
            warm.mix(b)
            check(first.first.beats.contentEquals(firstWarm.beats))
            check(first.second.descriptors.contentEquals(featuresWarm.descriptors))
            check(checkNotNull(first.second.loudness100ms).contentEquals(checkNotNull(featuresWarm.loudness100ms)))
            check(warm.cachedTrackMetadata(listOf(a, b)).getValue(a).bpm == legacy.bpm)
            val storedWave = warm.trackAndMix(a).first.waveform
            check(storedWave.peaks.contentEquals(editor.first.waveform.peaks))
            check(storedWave.low.contentEquals(editor.first.waveform.low))
        }
        val warmMs = (System.nanoTime() - warmStart) / 1_000_000
        check(Files.isRegularFile(root.resolve("tracks.sqlite3")))

        val originalPlan = DspPlanning.transition(first.first, second.first).plan
        val updated = SpotifyMixPlanning.transition(first.first, second.first, first.second, second.second)
        for (plan in listOf(originalPlan, updated.plan)) {
            val window = checkNotNull(plan.window((first.first.duration * 1000).toLong(), (second.first.duration * 1000).toLong()))
            val wav = DspPreview.render(a, b, second.first.duration, plan, window)
            AudioSystem.getAudioInputStream(ByteArrayInputStream(wav)).use {
                check(it.format.channels == 2)
                check(it.frameLength == (window.previewBeforeMs + window.durationMs + 10_000L) * 48)
                check(it.readNBytes(48_000).any { sample -> sample != 0.toByte() })
            }
        }
        check(updated.reasons.first().contains("强拍窗口")) { updated }
        println("PCM original plan: ${originalPlan.cueA}/${originalPlan.cueB}, ${originalPlan.bars} bars")
        println("PCM Spotify plan: ${updated.plan.cueA}/${updated.plan.cueB}, ${updated.plan.bars} bars")
        println("PCM cache: preparation ${coldMs} ms, SQLite hits ${warmMs} ms")

        val changed = Path.of(a)
        Files.setLastModifiedTime(changed, FileTime.fromMillis(Files.getLastModifiedTime(changed).toMillis() + 1500))
        check(cache.cachedMix(a) == null)
        cache.mix(a)
        check(decodes.get() == 3)
    }

    val full = DspPcm.read(a, 48_000, 2, frames = 54_000)
    val clip = DspPcm.read(a, 48_000, 2, startFrame = 48_411, frames = 5000)
    check(clip.size == 10_000 && full.size == 108_000)
    check(clip.indices.all { abs(clip[it] - full[2 * 48_411 + it]) < 0.001f })
    println("PASS BASS frame seeking and rendering, priority and SingleFlight, SQLite BLOB and metadata, and source invalidation")
}

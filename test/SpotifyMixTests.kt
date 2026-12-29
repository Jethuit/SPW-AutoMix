@file:OptIn(com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class)
package automix

import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint.MediaItem
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.sound.sampled.AudioFileFormat
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioInputStream
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.BooleanControl
import javax.sound.sampled.FloatControl
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

fun main(args: Array<String>) {
    val (outgoing, outgoingFeatures) = fixture(120.0, "9B")
    val (incoming, incomingFeatures) = fixture(125.0, "10B")
    checkBinaryAnalysis(outgoing)
    checkPreviewMasterVolume()
    val comparison = SpotifyMixPlanning.transition(outgoing, incoming, outgoingFeatures, incomingFeatures)
    val plan = comparison.plan
    check(plan.valid() && plan.window(120_000, 120_000)?.durationMs == 7830L) { comparison }
    val tempo = checkNotNull(plan.beatTempo)
    check("变速" in FusionCandidate("G", plan).buttonLabel)
    check(Plan.read(plan.json()) == plan)
    check(Plan.read(plan.copy(snap = false).json()).beatTempo == tempo)
    check(plan.copy(volume = "off").originalSpeed().noMix)
    check(plan.withBars(2, 120_000, 120_000).beatTempo == null)
    check(plan.originalSpeed().duration == 8.0 && plan.originalSpeed().beatTempo == null)
    checkBeatClocks(tempo)
    checkTempoWindowEdges(plan)
    checkTimeStretch(tempo)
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
    checkSpotifySections()
    checkSpotifyCues(outgoing, outgoingFeatures)
    checkQuietProgramAndGainCurves()

    checkDirectedEdges()
    checkPhraseAndForegroundSeparation()
    checkIdleAnalysisAfterCancellation()
    checkPlaybackAnalysisPause()

    if (args.isNotEmpty()) {
        check(args.size == 1) { "Expected a scratch directory" }
        val root = Files.createTempDirectory(Path.of(args.single()), "spotify-mix-")
        checkSpotifyDropInput(root, outgoing)
        checkAuditionLoudness(Files.createDirectories(Path.of(args.single()).resolve("audition")))
        val a = synthesize(root.resolve("outgoing.wav"), 120.0, doubleArrayOf(196.0, 247.0, 294.0))
        val b = synthesize(root.resolve("incoming.wav"), 125.0, doubleArrayOf(294.0, 370.0, 440.0))
        checkGeminiAudio(root, a, b, outgoing)
        checkAutomaticGemini(root.resolve("automatic"), a, b, plan)
        checkManualPresetCache(root.resolve("presets"), a.toString(), b.toString())
        checkLiveTempo(a, tempo)
        checkDataLifecycle(root, a, plan)
        validateCache(root.resolve("cache"), a.toString(), b.toString())
        if (Worker::class.java.getResource("/automix-runtime.zip") != null) {
            verifyProgressiveBeats(root.resolve("ai"), a.toString(), b.toString())
        }
    }
}

/** Exercise the packaged JNA encoder and all upload paths without a key or network request. */
private fun checkAutomaticGemini(root: Path, a: Path, b: Path, plan: Plan) {
    val options = AutomaticSettings(cacheOnly = true, sections = false)
    check(AutomaticSettings.read("Fusion") == null)
    check(AutomaticSettings.read(options.selection) == options)
    check(AutomaticSettings.read("Gemini/0/false") == options)
    check(AutomaticSettings.read("Gemini/200/true") == AutomaticSettings())
    check(AutomaticSettings.read("Gemini/online/true") == AutomaticSettings())
    check(AutomaticSettings.read("Gemini/-1/true") == null)
    val db = GeminiCache(root.resolve("gemini.sqlite3"))
    val day = java.time.LocalDate.of(2026, 1, 1)
    check(!db.reserveEmbedding(0, day) && db.reserveEmbedding(1, day))
    db.clear()
    check(!db.reserveEmbedding(1, day) && db.embeddingUsage(day) == 1)
    check(db.reserveEmbedding(1, day.plusDays(1)))
    val mode = AnalysisAlgorithm.Legacy
    val gains = PreviewGains()
    val (key, sectionKey) = DspTrackCache(root).use { tracks ->
        val first = tracks.source(a.toString())
        val second = tracks.source(b.toString())
        val id = AutomaticTransition.key(first, second, mode, gains, false)
        check(id != AutomaticTransition.key(second, first, mode, gains, false))
        check(id != AutomaticTransition.key(first, second, mode, gains, true))
        check(id != AutomaticTransition.key(first, second, mode, PreviewGains(-3f), false))
        id to AutomaticTransition.key(first, second, mode, gains, true)
    }
    db.writeBinary(GeminiCache.Store.Automatic, key, AutomaticTransition.pack(plan))
    val worker = Worker(root)
    try {
        val result = runBlocking {
            val pair = PairSnapshotKey("1:AB", a.toString(), b.toString(), MixAlgorithm.Spotify, mode)
            val editor = EditorAutomaticTransition()
            editor.load(worker, pair, options, gains, isCurrent = { true }) {
                check(editor.plan == null)
            }
            check(editor.plan == plan && !editor.busy)
            // A legacy result for either analysis range is now reusable. Start the sharing test cold.
            check(worker.cachedPresets(pair, gains, true)?.candidates?.single()?.plan == plan)
            db.clear()
            val advice = PairAdvice(StructurePlanning.Style.entries.associateWith { .1 }, .2, .3, .4, .5)
            val choices = listOf(FusionCandidate("旋律衔接", plan, advice), FusionCandidate("自然衔接", plan.originalSpeed()))
            val sections = options.copy(sections = true)
            val started = CompletableDeferred<Unit>()
            val playback = async {
                worker.automaticTransitions(pair.pathA, pair.pathB, mode, gains,
                    AutomaticRequest(sections) { started.complete(Unit) }) {
                    // Supply a completed analysis without sending a network request.
                    db.writeBinary(GeminiCache.Store.Automatic, sectionKey, AutomaticTransition.packCandidates(choices))
                }
            }
            started.await()
            val following = EditorAutomaticTransition()
            following.load(worker, pair, sections, gains, isCurrent = { true }) {}
            val shared = checkNotNull(playback.await())
            check(shared === following.result && shared.candidates == choices && following.plan == plan)
            val reopened = EditorAutomaticTransition()
            reopened.load(worker, pair, sections, gains, isCurrent = { true }) {}
            check(reopened.result?.candidates == choices && reopened.plan == plan)
            println("PASS Gemini playback and editor share the recommendation and cached alternatives")
            db.writeBinary(GeminiCache.Store.Automatic, key, AutomaticTransition.pack(plan))
            worker.generateTransitions(a.toString(), b.toString(), null, null, null, gains,
                automatic = AutomaticRequest(options) {})
        }
        check(result?.candidates?.single()?.plan == plan && result.cacheHits == 1)
        println("PASS Gemini settings migration, tempo round-trip, offline reuse and embedding limit")
    } finally {
        worker.stop()
    }
}

private fun checkManualPresetCache(root: Path, a: String, b: String) = runBlocking {
    val db = GeminiCache(root.resolve("gemini.sqlite3"))
    val pair = PairSnapshotKey("1:AB", a, b, MixAlgorithm.Original)
    val gains = PreviewGains()
    // Supply only the audio judgments. The manual path must still rank and persist the presets.
    DspTrackCache(root).use { tracks ->
        fun regions(path: String, outgoing: Boolean): List<GeminiStructure> {
            val (profile, features) = tracks.mix(path)
            val levels = MixLoudness(profile, features)
            val edge = GeminiStructure(profile, levels, 72_000L, outgoing)
            val middle = SectionSearch.find(profile, features, edge, outgoing)
            return listOfNotNull(edge, middle?.let { GeminiStructure(profile, levels, 72_000L, outgoing, it.time) })
        }
        fun cells(region: GeminiStructure) = listOf(MusicCell(region.start, region.end, .1, .8, .2, .7, .6, .2))
        val advice = PairAdvice(StructurePlanning.Style.entries.associateWith { .1 }, .2, .1, .1, .1)
        val heads = regions(b, false)
        for (tail in regions(a, true)) for (head in heads) {
            val key = GeminiPair(tail, head).key(tracks.source(a), tracks.source(b))
            db.writeBinary(GeminiCache.Store.Pair, key, PairAssessment(cells(tail), cells(head), advice).pack())
        }
    }
    val manual = Worker(root)
    val generated = try {
        checkNotNull(manual.generateTransitions(a, b, 72_000L, 72_000L, null, gains))
    } finally {
        manual.stop()
    }
    check(generated.candidates.isNotEmpty())
    check(generated.sourceLabel == "已复用 Gemini 分析结果，在本机重新计算过渡")
    val reopened = Worker(root)
    try {
        for (mode in MixAlgorithm.entries) {
            val editor = EditorAutomaticTransition()
            editor.restoreCards(reopened, pair.copy(mode = mode), gains, false)
            check(editor.result?.candidates == generated.candidates && editor.plan == null)
            check(editor.result?.sourceLabel == "已复用之前生成的 Gemini 过渡方案")
        }
        check(reopened.cachedPresets(pair.copy(pathA = b, pathB = a), gains, false) == null)
        val playback = reopened.automaticTransitions(a, b, AnalysisAlgorithm.Ai, PreviewGains(-3f),
            AutomaticRequest(AutomaticSettings(cacheOnly = true, sections = false)) {}) { error("Unexpected analysis: $it") }
        checkNotNull(playback)
        check(playback.candidates == generated.candidates && playback.clips == 0)
        db.clear()
        check(reopened.cachedPresets(pair, gains, true) == null)
        println("PASS Gemini manual presets survive restart, restore silently in J/G and serve automatic playback")
    } finally {
        reopened.stop()
    }
}

private fun checkGeminiAudio(root: Path, a: Path, b: Path, profile: DspProfile) {
    val levels = MixLoudness(profile, null)
    val tail = GeminiStructure(profile, levels, 60_000, true)
    val head = GeminiStructure(profile, levels, 60_000, false)
    val pair = GeminiPair(tail, head).request(a.toString(), b.toString(), true, true)
    fun verify(body: ByteArray, count: Int): ByteArray {
        val input = Json.parseToJsonElement(body.decodeToString()).jsonObject.getValue("input").jsonArray
        val clips = input.map { it.jsonObject }.filter { it.getValue("type").jsonPrimitive.content == "audio" }
        check(clips.size == count)
        return clips.map { clip ->
            check(clip.getValue("mime_type").jsonPrimitive.content == "audio/opus")
            val bytes = Base64.getDecoder().decode(clip.getValue("data").jsonPrimitive.content)
            check(bytes.decodeToString(0, 4) == "OggS" && bytes.decodeToString(28, 36) == "OpusHead")
            val header = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            check(header.get(37).toInt() == 2 && header.getInt(40) == 48_000)
            // Each 20 ms audio packet at 64 kbps occupies one 160-byte Ogg segment.
            var offset = 0
            var packets = 0
            while (offset < bytes.size) {
                val segments = bytes[offset + 26].toInt() and 255
                var size = 27 + segments
                for (index in 0 until segments) {
                    val length = bytes[offset + 27 + index].toInt() and 255
                    if (header.getInt(offset + 18) >= 2) {
                        check(length == 160) { "Unexpected Opus segment size: $length" }
                        packets++
                    }
                    size += length
                }
                offset += size
            }
            check(offset == bytes.size && packets in 1400..1402) { "Unexpected packet count: $packets" }
            bytes
        }.first()
    }
    val opus = Files.write(root.resolve("decision.opus"), verify(pair, 2))
    val decoded = DspPcm.read(opus.toString(), 48_000, 2)
    check(abs(decoded.size / 2 - 28 * 48_000) < 960 && decoded.any { abs(it) > 0.01f })
    val source = DspTrackCache.Source(a, Files.size(a), 0)
    val clip = EmbeddingIndex.Clip(source, 0, 20_000)
    check(clip.id != source.key("gemini-embedding-2:mono16-v1:3072:0:20000"))
    val embedding = clip.request()
    val parts = Json.parseToJsonElement(embedding.decodeToString()).jsonObject.getValue("content").jsonObject.getValue("parts")
    val data = parts.jsonArray.single().jsonObject.getValue("inline_data").jsonObject
    check(data.getValue("mime_type").jsonPrimitive.content == "audio/mpeg")
    val mp3 = Base64.getDecoder().decode(data.getValue("data").jsonPrimitive.content)
    // MPEG-1 Layer III at 128 kbps and 48 kHz has 384 bytes per 1152-sample frame.
    val frameBytes = 384
    check(mp3.size % frameBytes == 0 && mp3.size / frameBytes in 834..837) { "MP3 size: ${mp3.size}" }
    val frames = ByteBuffer.wrap(mp3)
    for (offset in mp3.indices step frameBytes) {
        val header = frames.getInt(offset)
        check((header ushr 16) == 0xfffb && (header ushr 10 and 63) == 0b100101 && (header ushr 6 and 3) <= 1) {
            "Unexpected MP3 header at $offset: ${header.toUInt().toString(16)}"
        }
    }
    val mp3File = Files.write(root.resolve("embedding.mp3"), mp3)
    val audio = DspPcm.read(mp3File.toString(), 48_000, 2)
    check(abs(audio.size / 2 - 20 * 48_000) < 4 * 1152 && audio.any { abs(it) > 0.01f })
    println("PASS Decision 2 Opus 64 kbps, pair request ${pair.size} bytes, Embedding MP3 48 kHz stereo CBR 128 kbps, request ${embedding.size} bytes")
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

private fun checkPlaybackAnalysisPause() {
    val started = CountDownLatch(1)
    val interrupted = CountDownLatch(1)
    TrackAnalysisScheduler<String, String>().use { scheduler ->
        val running = scheduler.offerIdle("playing", {
            started.countDown()
            try {
                Thread.sleep(10_000)
                error("Playback analysis was not interrupted")
            } catch (failure: InterruptedException) {
                interrupted.countDown()
                throw failure
            }
        }, playback = true)
        check(started.await(5, TimeUnit.SECONDS))
        val queued = scheduler.offerIdle("queued", { "unexpected" }, playback = true)
        val shared = scheduler.offerIdle("shared", { "waveform" }, playback = true)
        val editor = scheduler.offerIdle("shared", { error("duplicate waveform") })
        scheduler.setPlaybackEnabled(false)
        check(interrupted.await(5, TimeUnit.SECONDS))
        check(runCatching { running.get(5, TimeUnit.SECONDS) }.exceptionOrNull() is java.util.concurrent.ExecutionException)
        check(queued.isCancelled)
        check(editor === shared && editor.get(5, TimeUnit.SECONDS) == "waveform")
        check(scheduler.offerIdle("late", { "unexpected" }, playback = true).isCompletedExceptionally)
        scheduler.setPlaybackEnabled(true)
        check(scheduler.offerIdle("playing", { "resumed" }, playback = true).get(5, TimeUnit.SECONDS) == "resumed")
    }
    println("PASS Morvanium stops playback-only beat analysis and preserves shared editor work")
}

private fun checkPreviewMasterVolume() {
    val gain = object : FloatControl(FloatControl.Type.MASTER_GAIN, -80f, 6f, 0.01f, -1, 0f, "dB") {}
    val mute = object : BooleanControl(BooleanControl.Type.MUTE, false) {}
    applyPreviewVolume(gain, mute, 0f)
    check(mute.value)
    applyPreviewVolume(gain, mute, 0.5f)
    check(!mute.value && abs(gain.value + 6.0206f) < 0.001f)
    applyPreviewVolume(gain, mute, 0.1f)
    check(!mute.value && abs(gain.value + 20f) < 0.001f)
    applyPreviewVolume(gain, mute, 0f)
    check(mute.value)
    applyPreviewVolume(gain, mute, 1f)
    check(!mute.value && gain.value == 0f)
    applyPreviewVolume(gain, mute, Float.NaN)
    check(mute.value)
    println("PASS preview starts muted at zero, follows volume changes and safely unmutes")
}

private fun checkAuditionLoudness(root: Path) {
    fun tone(name: String, amplitude: Double, seconds: Int = 7): String {
        val frames = 48_000 * seconds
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
    check(natural.explanation(-12.0, -24.0).contains("− A -12.0dB"))
    val protected = DspPreview.render(a, b, 7.0, plan, window, PreviewGains(16f))
    val pcm = ByteBuffer.wrap(protected).order(ByteOrder.LITTLE_ENDIAN).apply { position(44) }
    var peak = 0
    while (pcm.hasRemaining()) peak = maxOf(peak, abs(pcm.short.toInt()))
    check(peak <= 29_210) { "Audition limiter exceeded -1 dBTP: $peak" }
    println("PASS audition preserves source loudness with balance off, applies ReplayGain with balance on, and limits peaks")

    // Both decks end exactly at EOF but use different amounts of source audio.
    // Include another audition so neither stretch starts at the shared buffer's origin.
    val tempo = checkNotNull(MixTempo.fit(List(9) { it * 250 }, List(9) { it * 240 }))
    val mapped = Plan(5.0, 5.08, 240.0, 250.0, 2, "mix-power", false, .5, snap = true, tempo = tempo)
    val mappedWindow = checkNotNull(mapped.window(7000, 7000))
    val both = listOf(window, mappedWindow)
    val shared = DspPreview.Sources(a, b, 7.0, both)
    val solo = DspPreview.Sources(a, b, 7.0, listOf(mappedWindow))
    val mix = DspPreview.mix(shared, mapped, mappedWindow, balanced.gains)
    check(mix.frames == mix.before + mix.overlap && mix.overlap == 1955 * 48)
    check(mix.samples.contentEquals(DspPreview.mix(solo, mapped, mappedWindow, balanced.gains).samples))
    val renderer = RenderedMixScorer(a, b, 7.0)
    renderer.prepare(both)
    check(renderer.cost(mapped, mappedWindow, balanced.gains).isFinite() && renderer.rendered == 1)
    println("PASS shared tempo render matches standalone preview at both source ends")

    // A remote entry must use its own PCM origin even when the same A tail
    // also competes against the start of B.
    val longB = tone("distant.wav", .1, 147)
    val overlay = Plan(3.0, 119.1, 120.0, 109.0, 4, "full-overlap", true, .375, filter = "low-in")
    val late = checkNotNull(overlay.window(7000, 147000))
    val comparison = RenderedMixScorer(a, longB, 147.0)
    comparison.prepare(listOf(window, late))
    val combined = comparison.cost(overlay, late, natural.gains)
    check(combined.isFinite() && comparison.rendered == 1)
    comparison.prepare(listOf(late))
    check(comparison.cost(overlay, late, natural.gains) == combined)
    println("PASS distant overlay scoring matches isolated rendering")

    // Identical per-track levels and spectra, but one pair cancels at the handoff.
    // A feature-only estimator cannot distinguish these two mixes.
    val inverted = tone("inverted.wav", -0.4)
    // Moving B by an extra millisecond turns 440 Hz almost back into phase.
    val later = plan.copy(cueA = 4.0, cueB = 1.001)
    val laterWindow = checkNotNull(later.window(7_000, 7_000))
    val aligned = RenderedMixScorer(a, a, 7.0)
    val opposed = RenderedMixScorer(a, inverted, 7.0)
    val windows = listOf(window, laterWindow)
    aligned.prepare(windows)
    opposed.prepare(windows)
    val stable = aligned.cost(plan, window, natural.gains)
    val dip = opposed.cost(plan, window, natural.gains)
    check(dip > stable + .1) { "Phase cancellation missed: stable=$stable dip=$dip" }
    val shifted = opposed.cost(later, laterWindow, natural.gains)
    check(shifted + .1 < dip && opposed.rendered == 2)
    val limited = aligned.cost(plan, window, PreviewGains(12f, 12f))
    check(limited > stable + .1)
    println("PASS rendered mix scoring: stable=$stable dip=$dip shifted=$shifted limited=$limited")

    val fixture = FusionFixture(root)
    val estimates = fixture.generate(null)
    val scorer = fixture.renderer()
    val ranked = fixture.generate(scorer)
    check(estimates.first().plan.cueB == .0 && ranked.first().plan.cueB == 1.001) {
        "Expected a different entry after rendering: $estimates -> $ranked"
    }
    check(scorer.rendered in 2..25)
    val truncated = RenderedMixScorer(a, tone("truncated.wav", .1, 1), 7.0)
    check(fixture.generate(truncated) == estimates && truncated.rendered == 0)
    println("PASS actual mix reranks entry points and truncated input restores the full estimate order")
}

private fun checkDirectedEdges() {
    val (legacy, _) = fixture(120.0, "8B")
    fun key(camelot: String) = DspTonality.Key(camelot, camelot)
    val outgoing = legacy.copy(outroBpm = 124.0, outroKey = key("2B"))
    val third = legacy.copy(introBpm = 80.0, introKey = key("10B"))
    val second = legacy.copy(introBpm = 124.0, introKey = key("2B"), outroBpm = 80.0, outroKey = key("10B"))
    fun audio(profile: DspProfile) = AutomaticSongRanking.Audio(SpotifyMixPlanning.trackEdges(profile, null), null)
    val source = audio(outgoing)
    check(source.penalty(audio(second)) < source.penalty(audio(third)))

    check(Plan.canAlignBeatMatch(70.0, 140.0, 4) && Plan.canAlignBeatMatch(120.0, 60.0, 4))
    check(!Plan.canAlignBeatMatch(120.0, 93.0, 4))
    val slow = audio(legacy.copy(outroBpm = 70.0))
    val fast = audio(legacy.copy(introBpm = 140.0))
    check(slow.penalty(fast) < slow.penalty(audio(third)))
    println("PASS next-song audio scoring uses directed edges and half/double beat alignment")
}

private fun checkPhraseAndForegroundSeparation() {
    val rate = 22_050
    val bpm = 120.0
    val period = 60.0 / bpm
    val totalBeats = 80 // 20 bars (40 s)
    val totalSamples = (totalBeats * period * rate).toInt()
    val beats = DoubleArray(totalBeats) { it * period }
    val downbeats = beats.filterIndexed { index, _ -> index % 4 == 0 }.toDoubleArray()
    val random = Random(29)

    // Bars 0..7 (beats 0..31): drum groove + repeating low chord intro (minor 1-bar fill at beat 15).
    // Bars 8..11 (beats 32..47): major section change + repeating chord + modulated non-repeating vocal-like lead.
    // Bars 12..19 (beats 48..79): same section chord + drum groove without the vocal-like lead.
    val drumAndMusic = FloatArray(totalSamples)
    val smoothPadOnly = FloatArray(totalSamples)
    var leadPhase = 0.0
    for (s in 0 until totalSamples) {
        val time = s.toDouble() / rate
        val beat = (time / period).toInt().coerceIn(0, totalBeats - 1)
        val bar = beat / 4
        val phase = time - beat * period

        val kick = 0.48 * sin(2 * PI * (58 * phase + 0.8 * (1 - exp(-32 * phase)))) * exp(-38 * phase)
        val snare = if (beat % 2 == 1) (random.nextDouble() * 2 - 1) * exp(-70 * phase) * 0.24 else 0.0
        val fill = if (beat == 15) (random.nextDouble() * 2 - 1) * exp(-45 * phase) * 0.14 else 0.0

        val chordFreqs = if (bar < 8) doubleArrayOf(130.81, 164.81, 196.0) else doubleArrayOf(220.0, 277.18, 329.63)
        val chordAmp = if (bar < 8) 0.06 else 0.11
        val chord = chordAmp * (sin(2 * PI * chordFreqs[0] * time) +
            0.8 * sin(2 * PI * chordFreqs[1] * time) +
            0.7 * sin(2 * PI * chordFreqs[2] * time))

        val lead = if (bar in 8..11) {
            val syllabic = 0.55 + 0.45 * sin(2 * PI * 5.4 * time)
            val melodyHz = 520.0 + 95.0 * sin(2 * PI * 0.42 * time) + 9.0 * sin(2 * PI * 5.8 * time)
            leadPhase += 2 * PI * melodyHz / rate
            0.16 * syllabic * (sin(leadPhase) + 0.55 * sin(2 * leadPhase))
        } else 0.0

        drumAndMusic[s] = (kick + snare + fill + chord + lead).coerceIn(-0.98, 0.98).toFloat()
        smoothPadOnly[s] = (0.14 * (sin(2 * PI * 220.0 * time) + sin(2 * PI * 329.63 * time))).toFloat()
    }

    val baseProfile = DspProfile(
        duration = totalBeats * period, bpm = bpm, bpmConfidence = 0.95,
        beats = beats, downbeats = downbeats, keyName = "A minor", camelot = "8A",
        lufs = -14.0, lufs2s = DoubleArray(20) { -14.0 }, lowRatio1s = DoubleArray(40) { 0.35 },
        lowRatioHead = 0.35, lowRatioTail = 0.30
    )
    val loudness = FloatArray(totalBeats * 5) { -14f }
    val mix = DspMixAnalysis.extract(DspMixAnalysis.describe(drumAndMusic), baseProfile, loudness)
    val padMix = DspMixAnalysis.extract(DspMixAnalysis.describe(smoothPadOnly), baseProfile, loudness)

    // Major 8-bar section transition (beat 32) outweighs the 1-bar mid-intro fill (beat 16).
    check(mix.phraseBoundaries[32] > mix.phraseBoundaries[16] + 0.10f) {
        "Phrase boundary at bar 9 (${mix.phraseBoundaries[32]}) did not exceed bar 5 fill (${mix.phraseBoundaries[16]})"
    }
    // Percussive descriptor distinguishes drum groove from smooth harmonic pad.
    val drumPerc = mix.featureMean(DspMixFeatures.PERC, 4.0, 36.0)
    val padPerc = padMix.featureMean(DspMixFeatures.PERC, 4.0, 36.0)
    check(drumPerc > padPerc + 0.12 && padPerc < 0.12) { "PERC drum=$drumPerc vs pad=$padPerc" }
    // Foreground vocal proxy highlights modulated non-repeating lead (16..24s) over repeating accompaniment (26..36s).
    val leadVoice = mix.featureMean(DspMixFeatures.VOICE, 16.5, 23.5)
    val accompVoice = mix.featureMean(DspMixFeatures.VOICE, 26.0, 36.0)
    check(leadVoice > accompVoice * 1.35) { "VOICE lead=$leadVoice vs repeating accompaniment=$accompVoice" }
    println("PASS multi-scale 8-bar phrase boundary, HPSS percussive separation, and REPET-SIM vocal foreground")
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

private fun checkBeatClocks(tempo: MixTempo) {
    check(abs(tempo.rateA(0.0) - 500.0 / 498.75) < 1e-9 && tempo.rateB(1.0) == 1.0)
    val oldJson = kotlinx.serialization.json.JsonObject(tempo.json() - "interpolation")
    val old = checkNotNull(MixTempo.read(oldJson))
    check(abs(old.duration - 7.84) < 1e-9 && old.rateA(0.0) == 1.0 && old != tempo && old.json() == oldJson)
    // Integrate the same rate commands that a host sends at 25 ms intervals.
    var a = 0.0
    var b = 0.0
    var output = 0.0
    for (beat in 1..16) {
        val end = tempo.playbackSeconds(beat * 0.50, true)
        val expected = beat * 0.50 - 0.02 * beat * (beat + 1) / 32
        check(abs(end - expected) < 1e-9)
        check(abs(end - tempo.playbackSeconds(beat * 0.48, false)) < 1e-6)
        while (output < end) {
            val step = minOf(0.025, end - output)
            a += step * tempo.rateA(output / tempo.duration)
            b += step * tempo.rateB(output / tempo.duration)
            output += step
        }
        check(abs(a - beat * 0.50) < 0.004 && abs(b - beat * 0.48) < 0.004)
    }
    val regular = (0..16).map { it * 500 }
    val missed = regular.toMutableList().apply { this[8] += 110 }
    check(MixTempo.fit(regular, missed) == null)
    val jitter = (0..16).map { it * 480 + if (it % 2 == 1) 11 else 0 }
    check(MixTempo.create(regular, jitter) == null)
    val fitted = checkNotNull(MixTempo.fit(regular, jitter))
    check(fitted.sourceSeconds(true) == 8.0 && fitted.sourceSeconds(false) == 7.68)
    for (i in jitter.indices) {
        check(abs(fitted.playbackSeconds(regular[i] / 1000.0, true) -
            fitted.playbackSeconds(jitter[i] / 1000.0, false)) < 0.020)
    }
    check(MixTempo.create(regular, regular) == null)
    check(MixTempo.create(regular, (0..16).map { it * 450 }) == null)
    val reverse = checkNotNull(MixTempo.create((0..16).map { it * 480 }, regular))
    check(reverse.rateB(0.0) > 1.0 && reverse.rateA(1.0) < 1.0)
    println("PASS tempo clocks align all 16 beats in both directions and reject unstable grids")
}

private fun checkTempoWindowEdges(forward: Plan) {
    // 120 -> 125 BPM: the incoming track only needs 7.68 s for 7.83 s of playback.
    val fastEntry = forward.copy(cueA = 0.0, cueB = 0.0)
    check(fastEntry.window(8_000, 7_680)?.durationMs == 7_830L)
    check(fastEntry.window(8_000, 7_679) == null)
    check(fastEntry.window(7_999, 7_680) == null)

    // Force the four-bar candidate to end exactly on the last beat of the faster track.
    val (outgoing, featuresA) = fixture(125.0, "9B")
    val (incoming, featuresB) = fixture(120.0, "9B")
    val start = outgoing.beats[outgoing.beats.lastIndex - 16]
    val tail = outgoing.copy(duration = outgoing.beats.last(), downbeats = doubleArrayOf(start))
    val plan = SpotifyMixPlanning.transition(tail, incoming, featuresA, featuresB).plan
    check(plan.bars == 4 && plan.beatTempo != null && plan.cueA == start) { plan }
    check(plan.window(119_520, 120_000)?.durationMs == 7_850L)
    check(plan.window(119_519, 120_000) == null)

    // Moving the cue removes the map. Both directions must still leave 200 ms of overlap.
    for (mapped in listOf(forward, plan)) {
        val earliest = mapped.cueBounds(1, 180_000, 180_000).start
        val dragged = mapped.copy(cueB = earliest, tempo = null)
        check(dragged.window(180_000, 180_000)?.durationMs == Plan.MIN_OVERLAP_MS)
        check(dragged.copy(cueB = earliest - 0.001).window(180_000, 180_000) == null)
    }
    println("PASS tempo source limits and original-speed cue bounds in both directions")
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
    val local = SpotifyMixPlanning.transition(outgoing.copy(outroBpm = 100.0),
        outgoing.copy(introBpm = 100.0), features, features).plan
    check(local.bpmA == 120.0 && local.bpmB == 120.0 && local.duration == 8.0 && local.beatTempo == null)
    val accents = features.copy(drops = FloatArray(features.times.size) { if (it % 4 == 1) 0.9f else 0f })
    val drop = SpotifyMixPlanning.transition(outgoing, outgoing, features, accents).plan
    check(drop.volume == "dip-cut")
    val attack = drop.cueB + drop.duration * drop.pivot + 0.125 * 0.5
    check(abs(attack % 2 - 0.5) < 0.001 && drop.eqEnvelope(1)!!.attenuationAt((attack - drop.cueB) / drop.duration) < 0.01)
    checkSingleAccent()
    println("PASS one-bar beatmatch, half/double tempo, regular-beat search, and unaligned spectral handoff")
}

private fun checkSingleAccent() {
    fun drums(bpm: Double, lead: Double): Pair<DspProfile, DspMixFeatures> {
        val (profile, features) = fixture(bpm, "8A")
        val times = profile.beats.map { it + lead }.toDoubleArray()
        val downbeats = profile.downbeats.map { it + lead }.toDoubleArray()
        val descriptors = features.descriptors.copyOf()
        for (i in times.indices) descriptors[i * DspMixFeatures.WIDTH + DspMixFeatures.PERC] = 0.35f
        return profile.copy(beats = times, downbeats = downbeats) to features.copy(times = times,
            descriptors = descriptors, loudness100ms = FloatArray(1200) { -14f })
    }
    val (a, x) = drums(120.0, 0.13)
    val (b, y) = drums(90.0, 0.47)
    val plan = SpotifyMixPlanning.transition(a, b, x, y).plan
    val handover = plan.duration * plan.pivot
    check(!plan.snap && plan.beatTempo == null && plan.bars == 1)
    check(a.downbeats.any { abs(it - plan.cueA - handover) < 0.001 }) { plan }
    check(b.downbeats.any { abs(it - plan.cueB - handover) < 0.001 }) { plan }
    val unreliable = SpotifyMixPlanning.transition(a, b.copy(bpmConfidence = 0.1), x, y)
    check("对齐一次强拍" !in unreliable.reasons.first())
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

private fun checkDataLifecycle(root: Path, audio: Path, plan: Plan) {
    val library = PlanLibrary(root.resolve("library.sqlite3"))
    val key = pairKey("old-a", "old-b")
    val pair = SavedPairTracks(SavedTrack("a", "A", "artist"), SavedTrack("b", "B", "artist"))
    val upcoming = UpcomingTransition(PlaybackTrack("old-a", "a"), PlaybackTrack("old-b", "b"))
    val active = mapOf(key to plan)
    val sources = mapOf(key to pair)
    fun media(id: String, path: String) =
        MediaItem(id, "test", "", "", path, id, 0, "", 0, 120000L, false, true)
    val paths = QueueTrackIndex(listOf(media("old-a", "a"), media("old-b", "b")))
    val verified = PlaybackPlans(active, sources, paths)
    check(verified.find(upcoming) == plan)
    check(PlaybackPlans(emptyMap(), sources, paths).find(upcoming) == null)
    check(PlaybackPlans(active, emptyMap(), paths).find(upcoming) == null)
    check(verified.forPlayback(null).isEmpty())
    check(verified.forPlayback(upcoming.copy(to = PlaybackTrack("old-b", "replacement"))).isEmpty())
    check(verified.forPlayback(UpcomingTransition(upcoming.to, upcoming.from)).isEmpty())
    val rescanned = listOf(media("new-a", "A"), media("new-b", "b"))
    val newKey = pairKey("new-a", "new-b")
    val index = SavedPairLibrary(rescanned)
    check(index.resolve(key, pair)?.first?.id == "new-a")
    val relinked = PlaybackPlans(mapOf(newKey to plan), mapOf(newKey to pair), index.paths)
    check(relinked.savedKey(upcoming) == newKey)
    check(relinked.forPlayback(upcoming) == mapOf(key to plan))
    val queued = SongQueue(listOf(upcoming.from, PlaybackTrack("other", "c"), upcoming.to), 0)
    val selected = runBlocking {
        queued.savedNext(queued.remaining(rescanned), relinked::savedKey) { error("Single candidate") }
    }
    check(selected?.id == "new-b")
    val ambiguous = QueueTrackIndex(rescanned + media("duplicate", "b"))
    check(PlaybackPlans(relinked.active, relinked.sources, ambiguous).find(upcoming) == null)
    check(ambiguous.resolve("new-b", "b")?.id == "new-b")
    check(pairEditKey(key, "A", "b") == pairEditKey(key, "a", "b"))
    check(pairEditKey(key, "a", "b") != pairEditKey(key, "a", "other"))
    println("PASS saved transitions and edits across rescans, ambiguous paths and missing queue")
    val original = mapOf(key to SavedTransition(plan, pair))
    val loaded = library.load { original }
    PluginDatabase.open(root.resolve("library.sqlite3")).use { db ->
        db.execute("INSERT INTO transitions VALUES ('1:XY','{'), ('1:YZ','{}')")
    }
    var invalid = 0
    check(library.load(onInvalid = { invalid = it }) { error("Repeated legacy import") } == loaded)
    check(invalid == 2)
    PluginDatabase.open(root.resolve("library.sqlite3")).use { db ->
        check(db.number("SELECT count(*) FROM invalid_transitions WHERE data IN ('{','{}')") == 2L)
    }
    val backup = root.resolve("plans.json")
    PlanLibrary.export(backup, loaded)
    check(PlanLibrary.readExport(backup) == loaded)
    check(runCatching { PlanLibrary.export(backup, emptyMap()) }.isFailure)
    val cacheRoot = root.resolve("storage")
    val legacy = Files.createDirectories(cacheRoot.resolve("analysis"))
    val orphan = Files.writeString(legacy.resolve("a".repeat(64) + ".json"), "{}")
    val unrelated = Files.writeString(legacy.resolve("notes.json"), "{}")
    val database = cacheRoot.resolve("cache/analysis.sqlite3")
    DspTrackCache(database.parent, legacyCache = legacy).use { cache ->
        val profile = cache.profile(audio.toString())
        PluginDatabase.open(database).use { db ->
            check(db.number("SELECT count(*) FROM mix_features") == 0L)
        }
        check(cache.mix(audio.toString()).first === profile)
        cache.pruneAnalysisCache()
        check(Files.notExists(orphan) && Files.exists(unrelated))
        val wal = database.resolveSibling("analysis.sqlite3-wal")
        check(Files.notExists(wal) || Files.size(wal) == 0L)
    }
    val archive = database.resolveSibling("legacy.sqlite3")
    LegacyAnalysisArchive(legacy, archive).use { history ->
        val name = orphan.fileName.toString()
        check(history.read(name, 1024)?.decodeToString() == "{}")
        Files.writeString(orphan, "conflicting copy")
        history.archive()
        check(Files.readString(orphan) == "conflicting copy")
        Files.writeString(orphan, "{}")
        history.archive()
        check(Files.notExists(orphan) && history.read(name, 1024)?.decodeToString() == "{}")
    }
    DspTrackCache(database.parent, legacyCache = legacy).use { cache ->
        cache.clearAnalysis()
        check(cache.trackCount() == 0L && cache.cachedProfile(audio.toString()) == null)
        check(Files.notExists(orphan) && Files.exists(unrelated))
        PluginDatabase.open(database).use { db ->
            for (table in listOf("beat_analysis", "waveforms", "audio_features", "mix_features")) {
                check(db.number("SELECT count(*) FROM $table") == 0L)
            }
        }
    }
    LegacyAnalysisArchive(legacy, archive).use { check(it.isEmpty()) }
    check(library.load { error("Repeated legacy import") } == loaded)
    library.update(emptyMap(), setOf(key))
    check(library.load { error("Deleted pair resurrected") }.isEmpty())
    println("PASS isolated plan persistence, cache clearing, orphan retention and lazy descriptors")
}

private fun checkBinaryAnalysis(source: DspProfile) {
    val profile = source.copy(
        beats = doubleArrayOf(0.0, 0.521, 0.999842, 1.507, 90.123, 90.624),
        downbeats = doubleArrayOf(0.0, 90.123),
        lowRatio1s = doubleArrayOf(0.123456789, 0.0, 1.0)
    )
    val audio = AnalysisProfileCodec.audio(profile)
    val timing = AnalysisProfileCodec.beats(profile)
    val fields = LegacyAnalysisJson.restore(profile, null, scope = true, analyzer = true)
    val commonKeys = setOf("duration", "lufs", "lufs_2s", "key", "intro_key", "outro_key")
    val common = kotlinx.serialization.json.JsonObject(fields.filterKeys { it in commonKeys }).toString().encodeToByteArray()
    val beats = kotlinx.serialization.json.JsonObject(fields.filterKeys { it !in commonKeys }).toString().encodeToByteArray()
    for ((a, b) in listOf(audio to beats, common to timing)) {
        val mixed = checkNotNull(AnalysisProfileCodec.decode(a, b))
        check(LegacyAnalysisJson.restore(mixed, null, scope = true, analyzer = true) == fields)
    }
    val decoded = checkNotNull(AnalysisProfileCodec.decode(audio, timing))
    check(profile.beats.contentEquals(decoded.beats) && profile.downbeats.contentEquals(decoded.downbeats))
    check(profile.lowRatio1s.contentEquals(decoded.lowRatio1s) && profile.lufs2s.contentEquals(decoded.lufs2s))
    check(profile == decoded.copy(beats = profile.beats, downbeats = profile.downbeats,
        lowRatio1s = profile.lowRatio1s, lufs2s = profile.lufs2s))
    val wave = ByteArray(4096) { it.toByte() }
    val packed = AnalysisBlock.WAVE.pack(wave)
    check(packed.size < wave.size && wave.contentEquals(AnalysisBlock.WAVE.unpack(packed)))
    check(AnalysisBlock.MIX.unpack(packed) == null)
    check(AnalysisBlock.WAVE.unpack(packed.copyOf(packed.size - 1)) == null)
    packed[10] = (packed[10].toInt() xor 1).toByte()
    check(AnalysisBlock.WAVE.unpack(packed) == null)
    println("PASS exact beat deltas, long gaps, floating point arrays and corrupted block rejection")
}

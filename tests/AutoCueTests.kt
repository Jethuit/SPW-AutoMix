@file:OptIn(com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class)

package automix

import com.xuncorp.spw.workshop.api.config.ConfigHelper
import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint.MediaItem
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonPrimitive
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.pow

fun main() {
    val tests = listOf(
        ::libraryMatchesAreDirectionalAndCached,
        ::pairAdviceUsesIndependentRatings,
        ::structurePlansRespectVocalAndBeatBoundaries,
        ::sectionSearchAlignsLateDrumEntryWithOutgoingTail,
        ::sectionLimitsApplyToCueStarts,
        ::fusionComparesBothSpeedsBeforeDeduplication,
        ::adaptiveSearchRespondsToAudioAndRescoresOnlyFinalists,
        ::handoffPositionsAndAlternates,
        ::phraseSurvivesConsecutiveBeats,
        ::localBeatSpacingRequiresContinuousCoverage,
        ::introUsesSustainedSectionAfterEarlyLift,
        ::fullIntensityAtStartKeepsOpeningEligible,
        ::partialFinalLoudnessWindowUsesOnlyItsSamples,
        ::beatThisPreservesTempoChangesAndSnapsToKick,
        ::tonalityKeepsDistinctIntroAndOutro,
        ::shortOverlapCanAlignWhenFourBarsWouldDrift,
        ::noncentralDownbeatTakesPriorityOverAnOrdinaryBeat,
        ::ordinaryBeatsCanAlignWithoutDownbeats,
        ::delayedIncomingCueKeepsAnAudibleWindowWhenEdited,
        ::transitionPresetsRoundTripAndKeepAuditionOnlyEffectsExplicit,
        ::reverbOptionsShareCurvesAndKeepSavedEcho,
        ::fastOutKeepsTheOutgoingTrackUpLonger,
        ::swapUsagePivotDecouplingAndPresetMatching,
        ::allCurvesStayBoundedMonotonicAndFiniteAcrossParameterSweep,
        ::transitionHistoryRestoresSelectionsAndGroupsDrag,
        ::manualPresetEditAndDeletionCanBeUndone,
        ::draftRevertedDuringSaveSurvivesTheWrite,
        ::playlistDragScrollsAboveThePlaybackBar,
        ::updateRedirectsStayOnGitHub,
        ::automaticUpdateFailuresRetryBeforeTomorrow
    )
    for (test in tests) {
        test()
        println("PASS ${test.name}")
    }
}

private fun libraryMatchesAreDirectionalAndCached() {
    val root = Files.createTempDirectory("automix-library-test")
    val library = listOf("A", "B", "C").map { id ->
        val path = Files.createFile(root.resolve("$id.wav"))
        MediaItem(id, "test", "", "", path.toString(), id, 0, "", 0, 120000L, false, true)
    }
    val worker = Worker(root)
    val db = GeminiCache(root.resolve("gemini.sqlite3"))
    fun index() = runBlocking { worker.libraryIndex(library.first(), library) }
    fun vector(x: Float, y: Float, z: Float): FloatArray {
        val v = FloatArray(3072)
        v[0] = x
        v[1] = y
        v[900] = z
        return v
    }
    try {
        val blank = index()
        check(blank.pending(2).size == 4)
        val one = vector(1f, 0f, 0f)
        val different = vector(0f, 1f, 0f)
        val values = listOf(different, one, vector(.6f, 0f, .8f), one, vector(.8f, .6f, 0f), different)
        for ((clip, value) in blank.pending(3).zip(values)) {
            val blob = EmbeddingIndex.pack(value)
            check(blob.size == 12288)
            db.writeBinary(GeminiCache.Store.Vector, clip.id, blob)
        }
        val cached = index()
        check(cached.pending(3).isEmpty())
        val localOnly = SongSettings.read("0")
        check(SongSettings.read("off") == null && localOnly?.uploadLimit == 0)
        check(SongSettings.read("-1") == null && SongSettings.read("20")?.uploadLimit == 20)
        val anchor = library.first()
        val history = SongQueue(listOf(library.last(), anchor).map { PlaybackTrack(it.id, it.path) }, 1)
        val options = history.remaining(library)
        check(options.single().id == "B")
        check(runBlocking { worker.nextSong(anchor, options) {} }?.b?.id == "B")
        val pages = List(512) { library[1] } + library.last()
        check(runBlocking { worker.nextSong(anchor, pages) {} }?.b?.id == "C")
        check(worker.embeddingUsage() == 0)
        check(db.reserveAutomatic(1, budget = GeminiCache.Budget.Embedding))
        check(!db.reserveAutomatic(1, budget = GeminiCache.Budget.Embedding))
        check(worker.automaticUsage() == 0 && worker.embeddingUsage() == 1)
        check(db.reserveAutomatic(1) && worker.automaticUsage() == 1)
        println("PASS Embedding automatic next track, history, paged ranking and separate quota")
        check(cached.rank(false, 3072).first().b.id == "C")
        check(cached.rank(false, 768).first().b.id == "B")
        check(cached.rank(true, 3072).first().let { it.a.id == "C" && it.b.id == "A" })
        check(EmbeddingIndex.unpack(ByteArray(12288)) == null)
        Files.write(root.resolve("B.wav"), byteArrayOf(1))
        check(index().pending(3).size == 2)
        db.clear()
        check(index().pending(3).size == 6)
        check(worker.embeddingUsage() == 1)
        val initial = index()
        val limited = runCatching { runBlocking { worker.completePlayingSong(initial, 2) {} } }.exceptionOrNull()
        check(limited is GeminiFailure && limited.message == "今日补建额度不足" && worker.embeddingUsage() == 1)
    } finally {
        worker.stop()
        for (item in library) Files.deleteIfExists(Path.of(item.path))
        Files.deleteIfExists(root.resolve("gemini.sqlite3"))
        Files.deleteIfExists(root)
    }
}

private fun pairAdviceUsesIndependentRatings() {
    val song = track(DoubleArray(30) { -10.0 }, 120.0)
    val a = GeminiStructure(song, MixLoudness(song, null), 60000, true)
    val b = GeminiStructure(song, MixLoudness(song, null), 60000, false)
    val pair = GeminiPair(a, b)
    check("A_voice_0" in pair.questions(true, false) && "B_voice_0" !in pair.questions(true, false))
    val questions = pair.questions(false, false)
    val answers = questions.keys.associateWith { key ->
        val value = when (key) {
            "leads", "bass", "voices" -> """{"type":"noul","noul":0.9}"""
            "Short" -> """{"type":"score","score":4,"confidence":1,"probabilities":{"0":0,"1":0,"2":0,"3":0,"4":1}}"""
            else -> """{"type":"score","score":2,"confidence":1,"probabilities":{"0":0,"1":0,"2":1,"3":0,"4":0}}"""
        }
        Json.parseToJsonElement(value)
    }
    fun cell(clip: GeminiStructure) = listOf(MusicCell(clip.start, clip.end, .0, .0, .0, .9, .0, .0))
    val response = JsonObject(mapOf("answers" to JsonObject(answers)))
    val result = pair.decode(response, cell(a), cell(b))
    check(pair.unpack(result.pack()) == result)
    check(runCatching { pair.unpack(result.pack().dropLast(1).toByteArray()) }.isFailure)
    check(runCatching { pair.decode(JsonObject(emptyMap()), cell(a), cell(b)) }.isFailure)
    val advice = result.advice
    check(advice.timingCost(StructurePlanning.Style.Short, 2) < advice.timingCost(StructurePlanning.Style.Natural, 8))
    val plans = StructurePlanning.generateAcrossSections(song, song, null, null, result.out, result.into,
        60000, 60000, finalScorer = FinalMixScorer { plan, _, _ -> if (plan.bars == 2) 0.0 else 5.0 },
        joint = mapOf((a.start to b.start) to advice))
    check(plans.any { it.label == "干净切换" && it.advice == advice })
}

private fun structurePlansRespectVocalAndBeatBoundaries() {
    val profile = track(DoubleArray(30) { -10.0 }, 120.0).copy(
        beats = DoubleArray(121) { it * .5 }, downbeats = DoubleArray(31) { it * 2.0 }
    )
    val tail = GeminiStructure(profile, MixLoudness(profile, null), 60000, true)
    val head = GeminiStructure(profile, MixLoudness(profile, null), 60000, false)
    check(tail.version != head.version && tail.start == 32.0 && head.start == 0.0)
    check("end_6" !in tail.questions() && "change_1" in tail.questions())
    fun cells(start: Double, outgoing: Boolean) = List(7) { i ->
        val singing = if (outgoing) i < 6 else i > 0
        val voice = if (singing) .95 else .05
        MusicCell(start + i * 4, start + (i + 1) * 4, voice, .95, .2, .8, .1, .0)
    }
    val out = cells(tail.start, true)
    val into = cells(head.start, false)
    fun plans(b: DspProfile) = StructurePlanning.generate(profile, b, null, null, out, into, 60000, 60000)
    val candidates = plans(profile)
    check(candidates.any { it.label == "人声接力" })
    check(candidates.any { it.label == "节奏衔接" && it.plan.snap })
    for ((_, plan) in candidates) {
        check(plan.fits(60000, 60000) && plan.cueB <= 4 && plan.cueA + plan.duration >= 56)
        check(Plan.read(plan.json()) == plan)
    }
    // Same metadata tempo, but missing beats must not qualify for a locked handoff.
    check(plans(profile.copy(beats = doubleArrayOf())).none { it.plan.snap })
    val clashes = StructurePlanning.generate(profile, profile, null, null,
        out.map { it.copy(voice = .95) }, into.map { it.copy(voice = .95) }, 60000, 60000)
    check(clashes.single().label == "干净切换")
}

// Synthetic timing from the Wake Me Up → After Hours recording. No song audio
// or Gemini responses are needed to verify clip selection and clock alignment.
private fun sectionSearchAlignsLateDrumEntryWithOutgoingTail() {
    fun grid(bpm: Double, anchor: Double, seconds: Int): DspProfile {
        val beats = (-900..900).map { anchor + it * 60 / bpm }.filter { it in .0..seconds.toDouble() }
        val origin = beats.indexOf(anchor)
        return track(DoubleArray(seconds / 2) { -12.0 }, bpm).copy(
            duration = seconds.toDouble(), beats = beats.toDoubleArray(),
            downbeats = beats.filterIndexed { i, _ -> (i - origin) % 4 == 0 }.toDoubleArray()
        )
    }
    fun features(track: DspProfile, change: Double, outgoing: Boolean): DspMixFeatures {
        val times = track.beats
        val bands = FloatArray(times.size * DspMixFeatures.WIDTH)
        val markers = FloatArray(times.size)
        for (i in times.indices) {
            val active = (times[i] >= change) != outgoing
            val offset = i * DspMixFeatures.WIDTH
            bands[offset + DspMixFeatures.LEVEL] = if (active) .95f else .45f
            bands[offset + DspMixFeatures.BASS] = if (active) .45f else .05f
            bands[offset + DspMixFeatures.PERC] = if (active) .9f else .1f
            if (times[i] == change) markers[i] = 1f
        }
        return DspMixFeatures(times, bands, markers, FloatArray(times.size), .0, track.duration)
    }
    val a = grid(111.0, 306.9, 309)
    val b = grid(109.0, 132.1, 361)
    val x = features(a, a.downbeats[115], true)
    val y = features(b, 132.1, false)
    val levelsA = MixLoudness(a, x)
    val levelsB = MixLoudness(b, y)
    val tail = GeminiStructure(a, levelsA, 309000, true)
    val head = GeminiStructure(b, levelsB, 361000, false)
    val exit = checkNotNull(SectionSearch.find(a, x, tail, true))
    val entry = checkNotNull(SectionSearch.find(b, y, head, false))
    check(exit.time == a.downbeats[115] && entry.time == 132.1)
    // Out-of-range changes must not consume either extra Gemini request.
    check(SectionSearch.find(a, features(a, a.downbeats[13], true), tail, true) == null)
    check(SectionSearch.find(b, features(b, b.downbeats[140], false), head, false) == null)
    check(SectionSearch.find(b, features(b, 500.0, false), head, false) == null)
    val midA = GeminiStructure(a, levelsA, 309000, true, exit.time)
    val midB = GeminiStructure(b, levelsB, 361000, false, entry.time)
    check(midA.version != tail.version && midB.version != head.version)
    check(midB.start < 119.1 && midB.end - midB.start <= 28.0)
    fun cells(clip: GeminiStructure) = List(7) { i ->
        val drums = if (clip === midB && i >= 3) .95 else .0
        MusicCell(clip.start + i * 4, clip.start + (i + 1) * 4, .0, drums, .0, .0, .0, .0)
    }
    val seen = mutableListOf<Plan>()
    val scorer = FinalMixScorer { plan, window, _ ->
        seen.add(plan)
        if (plan.volume == "full-overlap" && plan.bars == 12 && plan.cueA > 280) {
            check(window.durationMs < window.nominalMs && window.phaseEnd > plan.pivot)
            .0
        } else 10.0
    }
    val passageB = SectionSearch.Passage(entry, cells(midB))
    val choices = StructurePlanning.generateAcrossSections(a, b, x, y, cells(tail), cells(head), 309000, 361000,
        finalScorer = scorer, middleB = passageB)
    val best = choices.first()
    check(best.label == "跨段衔接" && best.plan.bars == 12 && best.plan.volume == "full-overlap") { choices }
    check(abs(best.plan.cueA - 293.9) < .05 && abs(best.plan.cueB - 119.1) < .05)
    check("1:59.1" in best.buttonLabel && Plan.read(best.plan.json()) == best.plan)
    check(choices.any { it.plan.cueB < 8 } && seen.size <= 25)
    seen.clear()
    StructurePlanning.generateAcrossSections(a, b, x, y, cells(tail), cells(head), 309000, 361000,
        finalScorer = scorer, middleA = SectionSearch.Passage(exit, cells(midA)), middleB = passageB)
    check(seen.any { it.cueA < 260 && it.cueB > 100 } && seen.size <= 25)
    check(seen.all { it.cueA >= 216.3 && it.cueB <= 144.4 })
}

private fun sectionLimitsApplyToCueStarts() {
    fun cost(ms: Long, outgoing: Boolean) = SectionSearch.positionCost(ms, 200000, outgoing)
    check(cost(139999, true) == null && cost(80001, false) == null)
    check(checkNotNull(cost(180000, true)) < checkNotNull(cost(140000, true)))
    check(checkNotNull(cost(20000, false)) < checkNotNull(cost(80000, false)))

    val profile = track(DoubleArray(100) { -12.0 }, 120.0).copy(
        beats = DoubleArray(401) { it * .5 }, downbeats = DoubleArray(101) { it * 2.0 }
    )
    // Equal musical evidence should favor the later A exit and earlier B entry.
    val times = profile.beats
    val markers = FloatArray(times.size) { if (times[it] in listOf(32.0, 64.0, 146.0, 168.0)) 1f else .0f }
    val features = DspMixFeatures(times, FloatArray(times.size * DspMixFeatures.WIDTH),
        markers, FloatArray(times.size), .0, 200.0)
    val levels = MixLoudness(profile, features)
    val tail = GeminiStructure(profile, levels, 200000, true)
    val head = GeminiStructure(profile, levels, 200000, false)
    check(SectionSearch.find(profile, features, tail, true)?.time == 168.0)
    check(SectionSearch.find(profile, features, head, false)?.time == 32.0)

    fun cell(start: Double) = MusicCell(start, start + 28, .0, .0, .0, .0, .0, .0)
    fun passage(hit: Double) = SectionSearch.Passage(SectionSearch.Event(hit, .9), listOf(cell(hit - 14)))
    val seen = mutableListOf<Plan>()
    val scorer = FinalMixScorer { plan, _, _ ->
        seen.add(plan)
        .0
    }
    // At 120 BPM, only the 4-bar A cue starts late enough and only the
    // 12-bar B cue starts early enough. Check both against their edge partners.
    StructurePlanning.generateAcrossSections(profile, profile, null, null, listOf(cell(172.0)), listOf(cell(.0)),
        200000, 200000, finalScorer = scorer, middleA = passage(144.0), middleB = passage(92.0))
    check(seen.any { it.cueA == 140.0 } && seen.any { it.cueB == 80.0 }) { seen }
    check(seen.all { it.cueA >= 140.0 && it.cueB <= 80.0 })
}

private fun fusionComparesBothSpeedsBeforeDeduplication() {
    val a = track(DoubleArray(30) { -12.0 }, 120.0).copy(
        beats = DoubleArray(121) { it * .5 }, downbeats = DoubleArray(31) { it * 2.0 }
    )
    val b = a.copy(bpm = 125.0, beats = DoubleArray(125) { .12 + it * .48 },
        downbeats = DoubleArray(32) { .12 + it * 1.92 })
    val tail = MusicCell(32.0, 60.0, .0, .0, .0, .0, .0, .0)
    val head = tail.copy(start = .0, end = 28.0)
    fun generate(incoming: DspProfile, scorer: FinalMixScorer?) =
        StructurePlanning.generate(a, incoming, null, null, listOf(tail), listOf(head),
            60000, 60000, finalScorer = scorer)

    for (preferTempo in listOf(true, false)) {
        val clocks = mutableSetOf<Boolean>()
        val choices = generate(b, FinalMixScorer { plan, window, _ ->
            val mapped = plan.beatTempo != null
            check(window.tempo == plan.beatTempo)
            if (plan.bars == 4) clocks.add(mapped)
            if (mapped == preferTempo) 0.0 else 10.0
        })
        check(clocks == setOf(true, false))
        val best = choices.first()
        check(("变速" in best.buttonLabel) == preferTempo)
        check((best.plan.beatTempo != null) == preferTempo)
        check(Plan.read(best.plan.json()) == best.plan)
        if (preferTempo) {
            val map = checkNotNull(best.plan.beatTempo)
            val window = checkNotNull(best.plan.window(60000, 60000))
            check(window.sourceDurationMs(true) == best.plan.bars * 2000L)
            check(window.sourceDurationMs(false) == best.plan.bars * 1920L)
            val position = MixPosition.at(window, map.beatPhase(4))
            check(abs(position.a - best.plan.cueA - 2.0) < 1e-6)
            check(abs(position.b - best.plan.cueB - 1.92) < 1e-6)
        }
    }
    for (unreliable in listOf(b.copy(bpmConfidence = .2), b.copy(beats = doubleArrayOf()))) {
        val choices = generate(unreliable, null)
        check(choices.isNotEmpty() && choices.all { it.plan.beatTempo == null })
    }
}

private fun adaptiveSearchRespondsToAudioAndRescoresOnlyFinalists() {
    val track = track(DoubleArray(30) { -12.0 }, 120.0).copy(
        lowRatioHead = 0.0, lowRatioTail = 0.0,
        beats = DoubleArray(121) { it * .5 }, downbeats = DoubleArray(31) { it * 2.0 }
    )
    val tail = MusicCell(32.0, 60.0, .0, .0, .0, .0, .0, .0)
    val head = tail.copy(start = 0.0, end = 28.0)
    fun generate(
        a: MusicCell = tail, b: MusicCell = head, profile: DspProfile = track,
        gains: PreviewGains = PreviewGains(), scorer: FinalMixScorer? = null
    ) = StructurePlanning.generate(profile, profile, null, null, listOf(a), listOf(b), 60000, 60000, gains, scorer)

    val clear = generate().single().plan
    check(clear.eq == "none" && clear.filter == "none" && clear.pivot == .5)
    val singing = generate(a = tail.copy(voice = .95)).single().plan
    check(singing.pivot > clear.pivot) { singing }
    val leads = generate(tail.copy(melody = .52), head.copy(melody = .52)).single().plan
    check(leads.volume != clear.volume) { leads }
    val drums = generate(tail.copy(drums = .95), head.copy(drums = .95),
        track.copy(lowRatioHead = .55, lowRatioTail = .55))
    check(drums.any { it.plan.bass && it.plan.eq != "none" }) { drums }
    val loud = generate(gains = PreviewGains(0f, 12f)).single().plan
    check(loud != clear) { "Ignored preview gain difference" }

    // Hold cues and pivot fixed. A bright surge late in A should make a low-pass
    // worthwhile even though the steady reference did not need any filtering.
    val times = DoubleArray(120) { it * .5 }
    val bands = FloatArray(times.size * DspMixFeatures.WIDTH)
    for (i in times.indices) {
        bands[i * DspMixFeatures.WIDTH + 10] = 1f
        bands[i * DspMixFeatures.WIDTH + DspMixFeatures.LEVEL] = 1f
    }
    val bright = DspMixFeatures(times, bands, FloatArray(120), FloatArray(120), 0.0, 60.0,
        loudness100ms = FloatArray(600) { if (it >= 560) -2f else -12f })
    val search = AdaptiveMixSearch(StructurePlanning.Deck(track, bright, listOf(tail)),
        StructurePlanning.Deck(track, null, listOf(head)), PreviewGains())
    search.evaluate(StructurePlanning.Timing(StructurePlanning.Style.Natural, clear,
        checkNotNull(clear.window(60000, 60000)), 0.0))
    val filtered = search.finish(null).single().plan
    check(filtered.filterSweep(0) != null) { filtered }

    val seen = mutableSetOf<Plan>()
    val rescored = generate(scorer = FinalMixScorer { plan, window, gains ->
        check(seen.add(plan) && window == plan.window(60000, 60000))
        check(gains == PreviewGains() && !plan.hasPreviewOnlyEffects())
        if (plan == clear) 100.0 else 0.0
    })
    check(seen.size in 2..5 && clear in seen && rescored.single().plan != clear)
    println("Adaptive choices: ${leads.volume}, ${drums.map { it.plan.eq }}, ${filtered.filter}, pivot=${singing.pivot}")
}

private fun handoffPositionsAndAlternates() {
    val profile = track(DoubleArray(30) { -12.0 }, 120.0).copy(lowRatioHead = .0, lowRatioTail = .0)
    val cell = MusicCell(0.0, 60.0, .0, .0, .0, 1.0, .0, .0)
    val deck = StructurePlanning.Deck(profile, null, listOf(cell))
    val missing = StructurePlanning.Deck(profile.copy(bpm = 180.0, beats = doubleArrayOf()), null, listOf(cell))
    check(missing.beatLength(false) == .5)
    val base = Plan(50.0, .0, 120.0, 120.0, 4, "mix-power", false, .5)
    fun position(plan: Plan): MixPosition {
        val window = checkNotNull(plan.window(60000, 60000))
        return MixPosition.measure(window, plan.pivot, window.gains(plan))
    }
    val center = position(base)
    check(center.closeTo(position(base.copy(cueA = 51.0, cueB = 1.0, swap = .375)), .5, .5))
    check(!center.closeTo(position(base.copy(cueB = .5)), .5, .5))
    check(!center.closeTo(position(base.copy(cueA = 51.0)), .5, .5))
    check(center.overlap - position(base.copy(volume = "mix-handoff")).overlap > 1.0)

    fun timing(plan: Plan, style: StructurePlanning.Style, cost: Double) =
        StructurePlanning.Timing(style, plan, checkNotNull(plan.window(60000, 60000)), cost)
    val natural = StructurePlanning.Style.Natural
    val vocal = StructurePlanning.Style.Vocal
    fun alternates(extra: Double, secondCurve: String = "mix-power"): List<Plan> {
        val search = AdaptiveMixSearch(deck, deck, PreviewGains())
        search.evaluate(timing(base, natural, .0))
        search.evaluate(timing(base.copy(cueB = .1), vocal, .01))
        search.evaluate(timing(base.copy(cueB = 2.0), vocal, extra))
        val seen = mutableSetOf<Plan>()
        return search.finish(FinalMixScorer { plan, _, _ ->
            check(seen.add(plan))
            val desired = if (plan.cueB == .1) secondCurve else "mix-power"
            if (plan.volume == desired) .0 else 2.0
        }).map { it.plan }
    }
    val backup = alternates(.08)
    check(backup.map { it.cueB } == listOf(.0, 2.0) && backup == alternates(.08))
    check(alternates(.4).single().cueB == .0)
    check(alternates(.4, "mix-handoff").map { it.cueB } == listOf(.0, .1))

    val search = AdaptiveMixSearch(deck, deck, PreviewGains())
    search.evaluateGroup(listOf(.0, .05, .10, .15, 2.0).map { entry ->
        timing(base.copy(cueB = entry), natural, .09 * entry)
    })
    val rendered = mutableSetOf<Plan>()
    val result = search.finish(FinalMixScorer { plan, _, _ ->
        check(rendered.add(plan))
        if (plan.cueB == 2.0) .0 else 1.0
    })
    check(rendered.size == 5 && rendered.any { it.cueB == .0 } && result.single().plan.cueB == 2.0)
}

private fun phraseSurvivesConsecutiveBeats() {
    val track = track(DoubleArray(14) { -12.0 }, 120.0).copy(
        beats = DoubleArray(56) { it * .5 }, downbeats = doubleArrayOf(),
        lowRatioHead = .0, lowRatioTail = .0
    )
    val cell = MusicCell(.0, 28.0, .0, .0, .0, 1.0, .0, .0)
    val out = StructurePlanning.Deck(track, null, listOf(cell))
    val times = doubleArrayOf(.0, .5, 1.0, 1.5, 4.0)
    val features = DspMixFeatures(times, FloatArray(times.size * DspMixFeatures.WIDTH),
        FloatArray(times.size), FloatArray(times.size), .0, 28.0, phraseBoundaries = floatArrayOf(.9f, .6f, .6f, .6f, .95f))
    val into = StructurePlanning.Deck(track, features, listOf(cell))
    check(into.phraseStarts(.5).contentEquals(doubleArrayOf(.0, 4.0)))
    val entries = into.cues(8.0, outgoing = false)
    check(entries == times.toList())
    val timings = entries.map { entry ->
        val plan = Plan(20.0, entry, 120.0, 120.0, 4, "smooth", false, .5)
        StructurePlanning.Timing(StructurePlanning.Style.Melody, plan, checkNotNull(plan.window(28000, 28000)), .09 * entry)
    }
    // Exercise both stages together, then bypass the first to test the render shortlist alone.
    for (useGroup in listOf(true, false)) {
        val search = AdaptiveMixSearch(out, into, PreviewGains())
        if (useGroup) search.evaluateGroup(timings) else timings.forEach(search::evaluate)
        val rendered = mutableListOf<Plan>()
        val result = search.finish(FinalMixScorer { plan, _, _ ->
            rendered.add(plan)
            if (plan.cueB == 4.0) .0 else 1.0
        })
        check(rendered.size == 5 && rendered.first().cueB == .0 && rendered.any { it.cueB == 4.0 })
        check(result.single().plan.cueB == 4.0)
    }
}

private fun localBeatSpacingRequiresContinuousCoverage() {
    val profile = track(DoubleArray(14) { -12.0 }, 180.0)
    val cell = MusicCell(.0, 28.0, .0, .0, .0, 1.0, .0, .0)
    fun spacing(beats: DoubleArray) =
        StructurePlanning.Deck(profile.copy(beats = beats), null, listOf(cell)).beatLength(false)
    val sparse = spacing(doubleArrayOf(.0, 20.0))
    check(sparse == .5)
    check(spacing(DoubleArray(8) { it / 3.0 }) == .5) // Short regular burst inside a long gap.
    check(spacing(DoubleArray(84) { it / 3.0 + if (it % 2 == 0) .0 else .12 }) == .5)
    check(spacing(DoubleArray(56) { it * .5 }) == .5) // Stable but inconsistent with 180 BPM.
    val regular = spacing(DoubleArray(84) { it / 3.0 + if (it % 2 == 0) .0 else .01 })
    check(abs(regular - 1.0 / 3) < 1e-6)
    val first = MixPosition(12.0, 2.0)
    check(first.closeTo(MixPosition(12.0, 2.4), regular, sparse))
    check(!first.closeTo(MixPosition(12.4, 2.0), regular, sparse))
}

private fun partialFinalLoudnessWindowUsesOnlyItsSamples() {
    val rate = 22_050
    val section = 2 * rate
    val samples = FloatArray(section + rate / 5) { index ->
        if (index < section) 0f else (0.25 * sin(2 * PI * 1000 * (index - section) / rate)).toFloat()
    }
    val levels = DspAnalysis.profile(samples).lufs2s
    check(levels.size == 2 && levels.first() < -70.0 && levels.last() > -16.0) { levels.toList() }
    check(DspAnalysis.profile(samples.copyOf(section)).lufs2s.size == 1)
}

private fun beatThisPreservesTempoChangesAndSnapsToKick() {
    val beat = FloatArray(1000) { -5f }
    val downbeat = beat.copyOf()
    val half = (50..450 step 50).toList()
    val double = (475..975 step 25).toList()
    (half + double).forEach { beat[it] = 5f }
    (half.filterIndexed { i, _ -> i % 4 == 0 } + double.filterIndexed { i, _ -> i % 4 == 0 })
        .forEach { downbeat[it] = 5f }
    val refined = DspBeatPostprocessor.decode(beat, downbeat, 20.0)
    check(refined.beats.size == half.size + double.size)
    check(refined.introBpm == 60.0 && refined.outroBpm == 120.0)
    check(refined.downbeats.all { refined.beats.binarySearch(it) >= 0 })

    val rate = DspLogMel.SAMPLE_RATE
    val onset = 0.988
    val pcm = FloatArray(rate * 2) { i ->
        val time = i.toDouble() / rate - onset
        if (time < 0) 0f else (0.8 * sin(2 * PI * 78 * time) * kotlin.math.exp(-22 * time)).toFloat()
    }
    val at = DspBeatPostprocessor.KickFlux(pcm, rate).snap(1.0)
    check(abs(at - onset) < abs(1.0 - onset) && abs(at - 1.0) <= 0.020) { at }
}

private fun tonalityKeepsDistinctIntroAndOutro() {
    val rate = DspLogMel.SAMPLE_RATE
    val pcm = FloatArray(36 * rate) { sample ->
        val time = sample.toDouble() / rate
        val root = if (time < 18) 130.81278265 else 184.99721136
        val chord = sin(2 * PI * root * time) + 0.4 * sin(2 * PI * root * 2.0.pow(4.0 / 12) * time) +
            0.4 * sin(2 * PI * root * 2.0.pow(7.0 / 12) * time)
        (0.22 * chord).toFloat()
    }
    val key = DspTonality.estimateSections(pcm, rate)
    check(key.intro?.camelot == "8B" && key.outro?.camelot == "2B") { key }
}

private fun transitionHistoryRestoresSelectionsAndGroupsDrag() {
    val plan = Plan(20.0, 2.0, 120.0, 120.0, 4, "smooth", false, 0.5)
    val initial = TransitionEdit(plan, TransitionSelection())
    val custom = initial.copy(selection = TransitionSelection(custom = true))
    val firstDrag = custom.copy(plan = plan.copy(cueB = 2.2))
    val finalDrag = custom.copy(plan = plan.copy(cueB = 3.0))
    val history = TransitionEditHistory()

    history.record(initial, custom)
    history.beginGesture(custom)
    history.record(custom, firstDrag)
    history.record(firstDrag, finalDrag)
    check(!history.canUndo && !history.canRedo)
    history.finishGesture(finalDrag)
    check(history.undo(finalDrag) == custom)
    check(history.undo(custom) == initial && history.selection == initial.selection && !history.canUndo)
    check(history.redo(initial) == custom && history.selection == custom.selection)

    history.beginGesture(custom)
    history.finishGesture(custom)
    check(history.canRedo) { "An unchanged drag should preserve redo" }
    check(history.redo(custom) == finalDrag && !history.canRedo)
    check(history.undo(finalDrag) == custom)
    val otherEdit = custom.copy(plan = plan.copy(snap = true), selection = TransitionSelection(presetId = "fade"))
    history.record(custom, otherEdit)
    check(history.selection == otherEdit.selection && !history.canRedo)
    check(!TransitionEditHistory().canUndo)
}

private fun manualPresetEditAndDeletionCanBeUndone() {
    val plan = Plan(20.0, 2.0, 120.0, 120.0, 4, "smooth", false, 0.5)
    val preset = TransitionSelection(presetId = "fade")
    check(preset.afterManualChange(plan, plan) == preset)
    val edited = plan.copy(volume = "full-overlap")
    val selection = preset.afterManualChange(plan, edited)
    check(selection.custom && selection.presetId == null)

    val saved = TransitionEdit(plan, preset)
    val removed = TransitionEdit(null, TransitionSelection())
    val history = TransitionEditHistory()
    history.record(saved, removed)
    check(history.undo(removed) == saved)
    check(history.redo(saved) == removed)
}

private fun draftRevertedDuringSaveSurvivesTheWrite() {
    val oldPlan = Plan(20.0, 2.0, 120.0, 120.0, 4, "smooth", false, 0.5)
    val submitted = oldPlan.copy(bars = 8)
    val reverted = transitionDraft(oldPlan, oldPlan, saving = true)
    check(reverted == oldPlan)
    check(transitionDraft(reverted, submitted) == oldPlan)
    check(transitionDraft(reverted, oldPlan) == null)
    check(transitionDraft(submitted, submitted) == null)
}

private fun playlistDragScrollsAboveThePlaybackBar() {
    val fullHeight = 900
    val visibleHeight = playlistDragViewportHeight(fullHeight, playerBarHeight = 84)
    val pointerAtBottom = visibleHeight - 2f
    check(playlistDragScrollVelocity(pointerAtBottom, fullHeight.toFloat(), 56f, 720f) == 0f)
    check(playlistDragScrollVelocity(pointerAtBottom, visibleHeight.toFloat(), 56f, 720f) > 0f)
    check(playlistDragScrollVelocity(visibleHeight / 2f, visibleHeight.toFloat(), 56f, 720f) == 0f)
    check(playlistDragViewportHeight(40, playerBarHeight = 84) == 0)
}

private fun updateRedirectsStayOnGitHub() {
    val endpoint = URI("https://api.github.com/repos/a/b/releases/latest")
    check(AutoMixReleaseUpdate.redirectTarget(endpoint, "/repositories/123/releases/latest")?.host == endpoint.host)
    for (target in listOf("http://api.github.com/r", "https://api.github.com.example/r", "//elsewhere.test/r",
        "https://api.github.com:8443/r", "https://name@api.github.com/r", endpoint.toString())) {
        check(AutoMixReleaseUpdate.redirectTarget(endpoint, target) == null)
    }
}

private fun automaticUpdateFailuresRetryBeforeTomorrow() = runBlocking {
    val settings = object : ConfigHelper {
        private val values = mutableMapOf<String, Any>()
        @Suppress("UNCHECKED_CAST")
        override fun <T> get(key: String, defaultValue: T): T = (values[key] ?: defaultValue) as T
        override fun set(key: String, value: Any) { values[key] = value }
        override fun save() = true
        override fun reload() = true
        override fun getConfigPath(): Path = Path.of("updates.json")
    }
    var now = 10_000L
    var calls = 0
    val retry = 15 * 60 * 1_000L
    val updates = AutoMixUpdates("0.3.0", this, { settings }, {}, fetch = {
        when (++calls) {
            1 -> AutoMixReleaseCheck.Failed("offline")
            2 -> AutoMixReleaseCheck.Failed("rate limited", now + 2 * retry)
            else -> AutoMixReleaseCheck.Current("v0.3.0")
        }
    }, clock = { now })
    updates.check(manual = false)
    now += retry - 1
    updates.check(manual = false)
    check(calls == 1 && updates.notice.value.checkedAt == 0L && updates.notice.value.checkError == null)
    now++
    updates.check(manual = false)
    check(calls == 2)
    now += retry
    updates.check(manual = true)
    check(calls == 2)
    now += retry
    updates.check(manual = false)
    check(calls == 3 && updates.notice.value.checkedAt == now)
    now += retry
    updates.check(manual = false)
    check(calls == 3)
}

private fun track(loudness: DoubleArray, bpm: Double = 60.0): DspProfile {
    val duration = loudness.size * 2
    val bar = 240.0 / bpm
    val downbeats = DoubleArray((duration / bar).toInt()) { 1.0 + it * bar }
    return DspProfile(
        duration = duration.toDouble(),
        bpm = bpm,
        bpmConfidence = 0.95,
        beats = downbeats,
        downbeats = downbeats,
        keyName = null,
        camelot = null,
        lufs = -5.0,
        lufs2s = loudness,
        lowRatio1s = DoubleArray(duration) { 0.2 },
        lowRatioHead = 0.2,
        lowRatioTail = 0.2
    )
}

private fun introUsesSustainedSectionAfterEarlyLift() {
    val outgoing = track(DoubleArray(90) { -6.0 })
    val incoming = track(
        DoubleArray(4) { -16.0 } + DoubleArray(4) { -9.0 } + doubleArrayOf(-5.0, -12.0) +
            DoubleArray(5) { -9.0 } + DoubleArray(35) { -5.0 }
    )
    // The brief lift is at 16s. The sustained rise begins at 30s, near the 29s downbeat.
    val plan = DspPlanning.transition(outgoing, incoming).plan
    check(plan.snap && plan.cueB > 12.0) { "The cue followed the early lift: $plan" }
    check(plan.json()["sync"]?.jsonPrimitive?.boolean == false) { "The transition changed playback speed: $plan" }
    val matches = sharedOffsets(plan, outgoing.downbeats, incoming.downbeats)
    check(matches.any { abs(plan.cueB + it - 29.0) <= 4.0 }) { "No shared downbeat near the sustained rise: $plan" }
}

private fun fullIntensityAtStartKeepsOpeningEligible() {
    val incoming = track(DoubleArray(6) { -5.0 } + DoubleArray(6) { -16.0 } + DoubleArray(45) { -5.0 })
    val plan = DspPlanning.transition(track(DoubleArray(80) { -5.0 }), incoming).plan
    check(plan.cueB == 1.0) { "The full-intensity opening was skipped: $plan" }
}

private fun shortOverlapCanAlignWhenFourBarsWouldDrift() {
    val outgoing = track(DoubleArray(80) { -5.0 }, bpm = 126.0)
    val incoming = track(DoubleArray(80) { -6.0 }, bpm = 130.0)
    val plan = DspPlanning.transition(outgoing, incoming).plan
    check(plan.bars == 2 && plan.snap) { "Expected a two-bar aligned overlap: $plan" }
    check(plan.json()["sync"]?.jsonPrimitive?.boolean == false) { "The transition changed playback speed: $plan" }
    val tempoGap = abs(outgoing.bpm - incoming.bpm)
    val matches = sharedOffsets(plan, outgoing.downbeats, incoming.downbeats)
    check(matches.any { maxOf(it, plan.duration - it) * tempoGap / 60.0 <= 0.251 }) {
        "No shared downbeat meets the drift limit: $plan"
    }
}

private fun noncentralDownbeatTakesPriorityOverAnOrdinaryBeat() {
    val outgoing = track(DoubleArray(12) { -5.0 }, bpm = 120.0)
        .copy(beats = doubleArrayOf(15.0, 20.5), downbeats = doubleArrayOf(20.5))
    val incoming = track(DoubleArray(12) { -5.0 }, bpm = 120.0)
        .copy(beats = doubleArrayOf(0.0, 1.2), downbeats = doubleArrayOf(1.2))
    val plan = DspPlanning.transition(outgoing, incoming).plan
    val matches = sharedOffsets(plan, outgoing.downbeats, incoming.downbeats)
    check(plan.snap && matches.isNotEmpty()) { "Expected the downbeats to align: $plan" }
    check(matches.all { abs(it - plan.duration / 2.0) > 0.4 }) {
        "The alignment did not use the off-center downbeat: $matches, $plan"
    }
}

private fun ordinaryBeatsCanAlignWithoutDownbeats() {
    val profile = track(DoubleArray(12) { -5.0 }).copy(downbeats = doubleArrayOf())
    val plan = DspPlanning.transition(profile, profile).plan
    check(plan.snap && sharedOffsets(plan, profile.beats, profile.beats).isNotEmpty()) {
        "Expected ordinary beats to align when downbeats are unavailable: $plan"
    }
}

private fun delayedIncomingCueKeepsAnAudibleWindowWhenEdited() {
    val delayed = Plan(170.0, -6.0, 120.0, 120.0, 8, "smooth", false, 0.5)
    val short = delayed.withBars(2, 180_000, 180_000)
    check(short.cueA == delayed.cueA && short.cueB == -3.8 && short.window(180_000, 180_000) != null) {
        "Changing length lost the available overlap: $short"
    }
    val latestCue = delayed.cueBounds(0, 180_000, 180_000).endInclusive
    val nearEnd = delayed.copy(cueA = latestCue)
    check(latestCue == 173.8 && nearEnd.window(180_000, 180_000)?.durationMs == Plan.MIN_OVERLAP_MS) {
        "The outgoing drag bound did not leave room for the incoming lead: $nearEnd"
    }
}

private fun sharedOffsets(plan: Plan, gridA: DoubleArray, gridB: DoubleArray): List<Double> {
    val offsetsB = gridB.map { it - plan.cueB }
    return gridA.map { it - plan.cueA }.filter { offset ->
        offset in -0.001..(plan.duration + 0.001) && offsetsB.any { abs(it - offset) < 0.002 }
    }
}

private fun transitionPresetsRoundTripAndKeepAuditionOnlyEffectsExplicit() {
    val base = Plan(160.0, 2.0, 120.0, 120.0, 4, "smooth", false, 0.5)
    val presets = Plan.presets.map { preset ->
        val plan = preset.apply(base)
        check(plan.valid() && preset.matches(plan) && Plan.read(plan.json()) == plan) {
            "Preset cannot be saved and restored: ${preset.id}"
        }
        plan
    }
    check(presets.toSet().size == presets.size) { "Two preset buttons use identical settings" }
    val noMix = presets.single { it.noMix }
    check(!noMix.useHost && noMix.window(180_000, 180_000) == null)
    for (preset in Plan.presets) {
        check(!preset.apply(base).hasPreviewOnlyEffects(liveHighPass = true, liveThreeBand = true, liveReverb = true)) {
            "Preset ${preset.id} should be fully live-capable"
        }
    }

    val preview = base.copy(eq = "three-band", filter = "high-out-low-in", bass = true)
    check(preview.hasPreviewOnlyEffects() && preview.previewOnlyEq)
    check(preview.filterSweep(0)?.lowPass == false && preview.filterSweep(1)?.lowPass == true)
    check(Plan.read(preview.json()) == preview)
}

private fun fastOutKeepsTheOutgoingTrackUpLonger() {
    val plan = Plan(160.0, 2.0, 120.0, 120.0, 4, "fade-fast-out", false, 0.5)
    val powerPlan = plan.copy(volume = "mix-power")
    val window = checkNotNull(plan.window(180_000, 180_000))
    val knots = window.gains(plan)
    val powerKnots = window.gains(powerPlan)
    val duringHold = knots.single { it.first == 0.625 }
    val powerAtHold = powerKnots.minBy { abs(it.first - 0.625) }
    check(abs(duringHold.second * duringHold.second - 0.5) < 1e-9 && duringHold.third == duringHold.second) {
        "Both decks should share the available power during the hold: $duringHold"
    }
    check(duringHold.second > powerAtHold.second) { "The outgoing track faded too soon compared to mix-power" }
    check(knots.first() == Triple(0.0, 1.0, 0.0) && knots.last() == Triple(1.0, 0.0, 1.0))
}

private fun reverbOptionsShareCurvesAndKeepSavedEcho() {
    val plan = Plan(160.0, 2.0, 120.0, 120.0, 4, "smooth", false, 0.5)
    val window = checkNotNull(plan.window(180_000, 180_000))
    val mid = TransitionEffect.ReverbMidFade
    val cut = TransitionEffect.ReverbEndCut
    val fade = TransitionEffect.ReverbEndFade
    check(
        TransitionEffect.options.keys.toList() == listOf(
            TransitionEffect.None,
            TransitionEffect.LegacyEcho,
            TransitionEffect.EchoQuarter,
            mid,
            cut,
            fade
        )
    )
    for (effect in listOf(TransitionEffect.LegacyEcho, TransitionEffect.EchoQuarter)) {
        val edited = plan.copy(effect = effect)
        check(Plan.read(edited.json()) == edited && edited.echo && !edited.hasPreviewOnlyEffects())
        check(window.effectKnots(effect) == window.echoWetKnots())
    }
    check(abs(TransitionEffect.LegacyEcho.echoDelayMs(120.0) - 250.0) < 1e-6)
    check(abs(TransitionEffect.EchoQuarter.echoDelayMs(120.0) - 125.0) < 1e-6)
    for (effect in listOf(mid, cut, fade)) {
        val edited = plan.copy(effect = effect)
        check(Plan.read(edited.json()) == edited && edited.hasPreviewOnlyEffects() && !edited.echo)
    }
    check(window.reverbWet(mid, 0.25) == 0.5 && window.reverbWet(mid, 0.75) == 1.0)
    check(window.reverbWet(fade, 0.25) == 0.0 && window.reverbWet(fade, 0.75) == 0.5)
    check(window.effectKnots(cut).last().second == 0.0 && window.effectKnots(fade).last().second == 1.0)
    val legacy = JsonObject((plan.json() - "effect") + ("echo" to JsonPrimitive(true)))
    check(Plan.read(legacy).effect == TransitionEffect.LegacyEcho)
}

private fun swapUsagePivotDecouplingAndPresetMatching() {
    val plain = Plan(160.0, 2.0, 120.0, 120.0, 4, "linear", false, 0.5, filter = "none", eq = "none")
    check(!plain.usesSwap)
    check(!plain.copy(volume = "full-overlap").usesSwap)
    check(!plain.copy(eq = "bass-swap-start").usesSwap)
    check(!plain.copy(eq = "bass-swap-end").usesSwap)
    check(!plain.copy(eq = "bass-fade-out", filter = "low-out-full").usesSwap)
    check(!plain.copy(filter = "low-out-full").usesSwap)
    check(!plain.copy(eq = "bass-swap", volume = "overlap", filter = "low-out", useHost = true).usesSwap)
    check(!plain.copy(eq = "bass-swap", volume = "off", filter = "low-out").usesSwap)

    for (eq in listOf("bass-swap", "fast-bass-cut", "bass-cut-fast", "bass-cut-long", "bass-blend", "bass-gap", "three-band")) {
        check(plain.copy(eq = eq).usesSwap) { "Expected usesSwap for eq=$eq" }
    }
    for (volume in listOf("smooth", "overlap", "mid-cut", "fade-cut", "cut-fade", "fade-fast-out", "mix-power", "mix-handoff", "duck-bed", "dip-cut", "slow-melt")) {
        check(plain.copy(volume = volume).usesSwap) { "Expected usesSwap for volume=$volume" }
    }
    for (filter in listOf("low-out", "low-in", "high-out-half", "high-in-gentle")) {
        check(plain.copy(filter = filter).usesSwap) { "Expected usesSwap for filter=$filter" }
    }

    val startSwap = plain.copy(eq = "bass-swap-start", volume = "cut-fade", swap = 0.72)
    val endSwap = plain.copy(eq = "bass-swap-end", volume = "fade-cut", swap = 0.28)
    check(startSwap.pivot == 0.72 && startSwap.eqCenter == 0.02)
    check(endSwap.pivot == 0.28 && endSwap.eqCenter == 0.98)

    val earlyCut = checkNotNull(plain.copy(eq = "bass-cut-long", swap = 0.05).eqEnvelope(0))
    val lateCut = checkNotNull(plain.copy(eq = "bass-cut-long", swap = 0.95).eqEnvelope(0))
    check(earlyCut.start in 0.0..1.0 && earlyCut.end in 0.0..1.0 && earlyCut.start < earlyCut.end)
    check(lateCut.start in 0.0..1.0 && lateCut.end in 0.0..1.0 && lateCut.start < lateCut.end)

    val offPreset = Plan.presets.single { it.id == "off" }
    check(offPreset.matches(offPreset.apply(plain).copy(swap = 0.70)))
    val noSwapPreset = Plan.Preset("flat", "Flat", "linear", "bass-fade-out", "low-out-full")
    check(!noSwapPreset.apply(plain).usesSwap)
    check(noSwapPreset.matches(noSwapPreset.apply(plain).copy(swap = 0.70)))

    val fadePreset = Plan.presets.single { it.id == "fade" }
    check(fadePreset.matches(fadePreset.apply(plain)))
    check(!fadePreset.matches(fadePreset.apply(plain).copy(swap = 0.70)))

    val risePreset = Plan.presets.single { it.id == "rise" }
    check(risePreset.apply(plain).usesSwap)
    check(!risePreset.matches(risePreset.apply(plain).copy(swap = 0.70)))
}

private fun allCurvesStayBoundedMonotonicAndFiniteAcrossParameterSweep() {
    val swaps = listOf(0.05, 0.5, 0.95)
    val barLengths = listOf(1, 2, 4, 8, 12, 16)
    for (bars in barLengths) {
        for (swap in swaps) {
            val base = Plan(120.0, 2.0, 120.0, 120.0, bars, "smooth", false, swap)
            val window = checkNotNull(base.window(240_000, 240_000))
            for (volume in Plan.volumes.keys) {
                val plan = base.copy(volume = volume)
                val gains = window.gains(plan)
                check(gains.first() == Triple(0.0, 1.0, 0.0) && gains.last() == Triple(1.0, 0.0, 1.0)) {
                    "Bad endpoints for volume=$volume bars=$bars swap=$swap"
                }
                if (volume == "overlap") {
                    check(gains.size == 3 && gains[1] == Triple(swap, 1.0, 1.0)) {
                        "Linear overlap should reach full gain on both decks at the handoff: $gains"
                    }
                }
                for (i in gains.indices) {
                    val (u, a, b) = gains[i]
                    check(u.isFinite() && a.isFinite() && b.isFinite() && u in 0.0..1.0 && a in 0.0..1.0 && b in 0.0..1.0) {
                        "Out-of-bounds gain for volume=$volume bars=$bars swap=$swap: ${gains[i]}"
                    }
                    if (volume == "full-overlap") {
                        if (u in 0.08..0.92) check(a == 1.0 && b == 1.0) {
                            "Full overlap attenuated a deck: ${gains[i]}"
                        }
                    } else if (volume != "overlap") check(a * a + b * b <= 1.0 + 1e-9) {
                        "Excess overlap power for volume=$volume bars=$bars swap=$swap: ${gains[i]}"
                    }
                    if (i > 0) check(u > gains[i - 1].first) {
                        "Non-monotonic u for volume=$volume bars=$bars swap=$swap at index $i"
                    }
                }
            }
            for (eq in Plan.eqs.keys) {
                val plan = base.copy(eq = eq, bass = eq != "none")
                for (deck in 0..1) {
                    val knots = window.eqKnots(plan, deck)
                    for (i in knots.indices) {
                        val (u, db) = knots[i]
                        check(u.isFinite() && db.isFinite() && u in 0.0..1.0 && db in (Plan.HOST_BASS_CUT_DB - 1e-6)..1e-6) {
                            "Out-of-bounds EQ knot for eq=$eq deck=$deck bars=$bars swap=$swap: ${knots[i]}"
                        }
                        if (i > 0) check(u > knots[i - 1].first) {
                            "Non-monotonic EQ u for eq=$eq deck=$deck bars=$bars swap=$swap"
                        }
                    }
                }
                if (eq in listOf("bass-fade-start", "bass-fade-out", "bass-cut-fast", "bass-cut-long")) {
                    val incoming = checkNotNull(plan.eqEnvelope(1)) { "Missing deck B bass protection for eq=$eq" }
                    check(incoming.start == 0.0 && incoming.end > 0.0 && incoming.attenuationAt(0.0) == 1.0 && incoming.attenuationAt(1.0) == 0.0)
                }
            }
            for (filter in Plan.filters.keys) {
                val plan = base.copy(filter = filter)
                for (deck in 0..1) {
                    val knots = window.filterKnots(plan, deck)
                    for (i in knots.indices) {
                        val (u, hz) = knots[i]
                        check(u.isFinite() && hz.isFinite() && u in 0.0..1.0 && hz in Plan.AUDITION_HPF_MIN_HZ..Plan.HOST_LPF_MAX_HZ) {
                            "Out-of-bounds filter knot for filter=$filter deck=$deck bars=$bars swap=$swap: ${knots[i]}"
                        }
                        if (i > 0) check(u > knots[i - 1].first) {
                            "Non-monotonic filter u for filter=$filter deck=$deck bars=$bars swap=$swap"
                        }
                    }
                }
            }
            for (effect in TransitionEffect.entries) {
                val knots = window.effectKnots(effect)
                for (i in knots.indices) {
                    val (u, wet) = knots[i]
                    check(u.isFinite() && wet.isFinite() && u in 0.0..1.0 && wet in 0.0..1.0) {
                        "Out-of-bounds effect knot for effect=$effect bars=$bars swap=$swap: ${knots[i]}"
                    }
                    if (i > 0) check(u > knots[i - 1].first) {
                        "Non-monotonic effect u for effect=$effect bars=$bars swap=$swap"
                    }
                }
            }
        }
    }
    val fullSweep = FilterSweep.LowPassFullOut
    check(fullSweep.activeRange(0.5, outgoing = true) == 0.0..1.0)
    check(abs(fullSweep.cutoff(0.0, 0.5, outgoing = true) - Plan.HOST_LPF_MAX_HZ) < 1e-6)
    check(abs(fullSweep.cutoff(1.0, 0.5, outgoing = true) - Plan.HOST_LPF_FULL_MIN_HZ) < 1e-6)
    val gentleHp = FilterSweep.HighPassGentle
    val gentleMax = gentleHp.cutoff(0.0, 0.5, outgoing = false)
    check(gentleMax in 300.0..350.0 && HostHighPass.encode(gentleMax) > Plan.HOST_LPF_MAX_HZ)
    check(Plan.filterOptions(liveHighPass = true)["high-in-gentle"] == "轻度高通切入")
    check(Plan.filterOptions(liveHighPass = false)["high-in-gentle"] == "轻度高通切入（仅试听）")
    check(Plan.eqOptions(liveThreeBand = true)["three-band"] == "三频段淡入淡出")
    check(Plan.eqOptions(liveThreeBand = false)["three-band"] == "三频段淡入淡出（仅试听）")
    check(TransitionEffect.options(liveReverb = true)[TransitionEffect.ReverbMidFade] == "混响中段渐强淡出")
    check(TransitionEffect.options(liveReverb = false)[TransitionEffect.ReverbMidFade] == "混响中段渐强淡出（仅试听）")
    val liveCombo = Plan(120.0, 2.0, 120.0, 120.0, 4, "smooth", true, 0.5, filter = "high-in-gentle", effect = TransitionEffect.ReverbMidFade, eq = "three-band")
    check(liveCombo.hasPreviewOnlyEffects(liveHighPass = true, liveThreeBand = false, liveReverb = false))
    check(!liveCombo.hasPreviewOnlyEffects(liveHighPass = true, liveThreeBand = true, liveReverb = true))
    val legacyNoise = JsonObject((liveCombo.json() - "filter") + ("filter" to JsonPrimitive("noise-out")))
    check(Plan.read(legacyNoise).filter == "none")
}

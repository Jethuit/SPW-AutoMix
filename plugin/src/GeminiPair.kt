package automix

import automix.StructurePlanning.Style
import kotlinx.serialization.json.*
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import kotlin.math.abs

/** Signed, confidence-weighted evidence. Zero is neutral, never a reason to override a local veto. */
internal data class PairAdvice(
    val styles: Map<Style, Double>, val exchange: Double, val voices: Double,
    val leads: Double, val bass: Double
) {
    val separate get() = maxOf(voices, leads, styles.getValue(Style.Short))

    fun writeTo(data: DataOutputStream) {
        for (style in Style.entries) data.writeDouble(styles.getValue(style))
        data.writeDouble(exchange)
        data.writeDouble(voices)
        data.writeDouble(leads)
        data.writeDouble(bass)
    }

    companion object {
        fun read(data: DataInputStream): PairAdvice {
            fun evidence() = data.readDouble().also { require(it in -1.0..1.0) }
            return PairAdvice(Style.entries.associateWith { evidence() }, evidence(), evidence(), evidence(), evidence())
        }
    }

    fun timingCost(style: Style, bars: Int): Double {
        val preference = styles.getValue(style)
        val length = when {
            bars >= 8 -> .09 * separate.coerceAtLeast(0.0)
            bars == 2 -> -.05 * separate.coerceAtLeast(0.0)
            else -> 0.0
        }
        return length - .14 * preference
    }

    fun mixCost(position: MixPosition, plan: Plan): Double {
        val overlap = (position.overlap / 6).coerceIn(0.0, 1.0)
        val conflict = maxOf(voices, leads).coerceAtLeast(0.0)
        val low = if (plan.bass) -.04 * exchange else .07 * bass.coerceAtLeast(0.0)
        val blend = maxOf(styles.getValue(Style.Natural), styles.getValue(Style.Rhythm)).coerceAtLeast(0.0)
        return overlap * (.13 * conflict - .05 * blend + low)
    }

    fun summary(): String {
        val best = styles.maxBy { it.value }
        val strategy = when {
            best.value >= .20 -> "倾向${best.key.label}"
            best.value <= -.20 -> "各策略适配度偏低，建议换曲试听"
            else -> "Gemini 未给出明确偏好，主要依据本地混音评分"
        }
        val caution = when {
            voices >= .40 -> "避免主唱重叠"
            leads >= .40 -> "注意旋律冲突"
            bass >= .40 || exchange >= .35 -> "留意低频交接"
            else -> null
        }
        return listOfNotNull(strategy, caution).joinToString("\u2002")
    }
}

/** A result belongs to this ordered pair of source regions only. */
internal data class PairAssessment(val out: List<MusicCell>, val into: List<MusicCell>, val advice: PairAdvice) {
    fun pack(): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { data ->
            data.writeInt(1)
            for (cells in listOf(out, into)) {
                data.writeInt(cells.size)
                for (c in cells) {
                    data.writeDouble(c.start)
                    data.writeDouble(c.end)
                    data.writeDouble(c.voice)
                    data.writeDouble(c.drums)
                    data.writeDouble(c.melody)
                    data.writeDouble(c.space)
                    data.writeDouble(c.boundary)
                    data.writeDouble(c.vocalEnd)
                }
            }
            advice.writeTo(data)
        }
        return bytes.toByteArray()
    }
}

internal class GeminiPair(private val a: GeminiStructure, private val b: GeminiStructure) {
    fun key(sourceA: DspTrackCache.Source, sourceB: DspTrackCache.Source) =
        "pair-1/${sourceA.key(a.version)}/${sourceB.key(b.version)}"

    private val strategies = mapOf(
        Style.Natural to "A gentle, transparent crossfade carrying the texture and mood of A into B.",
        Style.Rhythm to "A longer beat blend sustaining a compatible drum groove across A and B.",
        Style.Melody to "A melodic handoff: the lead in A resolves and the next theme in B answers it.",
        Style.Vocal to "A vocal relay: A's last sung phrase clears before the first prominent voice in B.",
        Style.Short to "A brief two-bar exchange that preserves an intentional contrast without an abrupt interruption.",
        Style.Section to "A structural handoff: a build or release in A sets up a distinct arrival in B."
    )

    fun questions(includeA: Boolean, includeB: Boolean) = buildJsonObject {
        fun structure(clip: GeminiStructure, name: String) {
            for ((id, value) in clip.questions()) {
                val question = value.jsonObject
                val prompt = question.getValue("instructions").jsonPrimitive.content
                put("${name}_$id", buildJsonObject {
                    for ((k,v) in question) if (k != "instructions") put(k,v)
                    put("instructions", "Listen only to clip $name, timed from its own start. $prompt")
                })
            }
        }
        if (includeA) structure(a, "A")
        if (includeB) structure(b, "B")
        fun rate(key: String, strategy: String) {
            putJsonObject(key) {
                put("type", "score")
                put("instructions", "Rate this transition from A into B: $strategy Consider groove, timbre, " +
                    "arrangement, emotion and phrase development. Reward convincing contrasts as well as continuity. " +
                    "Use the middle level for insufficient evidence.")
                putJsonArray("criteria") {
                    add("Clear musical conflict or missing essential material.")
                    add("Awkward; major changes needed.")
                    add("Plausible but no clear advantage or uncertain.")
                    add("Natural fit with an audible opportunity.")
                    add("Exceptional fit: a distinct musical setup and payoff.")
                }
            }
        }
        for ((style, prompt) in strategies) rate(style.name, prompt)
        rate("exchange", "Exchange the bass lines around one strong beat to avoid a double kick or bass gap.")
        fun risk(key: String, prompt: String) {
            putJsonObject(key) {
                put("type", "noul")
                put("instructions", "If A gives way to B over several bars, $prompt")
            }
        }
        risk("voices", "are simultaneous foreground voices likely to mask one another?")
        risk("leads", "would two competing lead melodies pull attention in different directions?")
        risk("bass", "would overlapping low bass or kick patterns likely clash even with aligned beats?")
    }

    fun request(pathA: String, pathB: String, includeA: Boolean, includeB: Boolean): ByteArray {
        return buildJsonObject {
            put("model", GeminiClient.MODEL)
            putJsonArray("input") {
                addJsonObject {
                    put("type", "text")
                    put("text", "The two files are separate original music excerpts, not an existing mix. " +
                        "Judge the direction A to B. Treat lyrics as sound. Use each clip's own timeline. " +
                        "Clip A follows. This is the outgoing passage.")
                }
                add(DecisionAudio.input(pathA, a.start, a.end))
                addJsonObject {
                    put("type", "text")
                    put("text", "Clip B follows. This is the incoming passage.")
                }
                add(DecisionAudio.input(pathB, b.start, b.end))
            }
            put("questions", questions(includeA, includeB))
        }.toString().toByteArray()
    }

    fun decode(
        response: JsonObject, knownA: List<MusicCell>?, knownB: List<MusicCell>?
    ): PairAssessment {
        val answers = response.getValue("answers").jsonObject
        fun value(answer: JsonObject, key: String, high: Double = 1.0) =
            answer.getValue(key).jsonPrimitive.double.also { require(it in 0.0..high) }
        fun score(name: String): Double {
            val answer = answers.getValue(name).jsonObject
            require(answer.getValue("type").jsonPrimitive.content == "score")
            val level = value(answer, "score", 4.0)
            val probabilities = answer.getValue("probabilities").jsonObject
            val distribution = List(5) { value(probabilities, it.toString()) }
            require(probabilities.size == 5 && abs(distribution.sum() - 1) < .02)
            require(abs(distribution.indices.sumOf { it * distribution[it] } - level) < .05)
            return (level - 2) * .5 * value(answer, "confidence")
        }
        fun risk(name: String): Double {
            val answer = answers.getValue(name).jsonObject
            require(answer.getValue("type").jsonPrimitive.content == "noul")
            return 2 * value(answer, "noul") - 1
        }
        val advice = PairAdvice(Style.entries.associateWith { score(it.name) }, score("exchange"),
            risk("voices"), risk("leads"), risk("bass"))
        return PairAssessment(knownA ?: a.decodeAnswers(answers, "A_"), knownB ?: b.decodeAnswers(answers, "B_"), advice)
    }

    fun unpack(bytes: ByteArray): PairAssessment {
        val data = DataInputStream(ByteArrayInputStream(bytes))
        require(data.readInt() == 1)
        fun cells(clip: GeminiStructure): List<MusicCell> {
            val count = data.readInt()
            require(count in 1..7)
            var previous = clip.start
            fun probability() = data.readDouble().also { require(it in 0.0..1.0) }
            val cells = List(count) {
                val start = data.readDouble()
                val end = data.readDouble()
                require(start == previous && end > start)
                previous = end
                MusicCell(start, end, probability(), probability(), probability(), probability(), probability(), probability())
            }
            require(abs(previous - clip.end) < .0001)
            return cells
        }
        val out = cells(a)
        val into = cells(b)
        val advice = PairAdvice.read(data)
        require(data.available() == 0)
        return PairAssessment(out, into, advice)
    }
}

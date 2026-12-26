package automix

import kotlinx.serialization.json.*
import java.io.IOException
import java.util.Locale

internal data class GeminiChoice(val id: String, val confidence: Double, val margin: Double) {
    val clear get() = confidence >= 0.50 && margin >= 0.10
}

internal data class GeminiResult(
    val plan: Plan, val exit: GeminiChoice, val entry: GeminiChoice,
    val volume: GeminiChoice, val eq: GeminiChoice, val filter: GeminiChoice, val cached: Boolean
) {
    val cuesClear get() = exit.clear && entry.clear
    val mixClear get() = volume.clear && eq.clear && filter.clear
    val clear get() = cuesClear && mixClear
    val explanation get() = String.format(
        Locale.ROOT, "Gemini%s · A %.2fs（%.0f%%）→ B %.2fs（%.0f%%） · %d 小节%n%s（%.0f%%） · %s（%.0f%%） · %s（%.0f%%）",
        if (cached) " 缓存" else "", plan.cueA, exit.confidence * 100, plan.cueB, entry.confidence * 100, plan.bars,
        Plan.volumes.getValue(plan.volume), volume.confidence * 100, Plan.eqs.getValue(plan.eq), eq.confidence * 100,
        Plan.filters.getValue(plan.filter), filter.confidence * 100
    )
}

internal class GeminiFailure(message: String) : IOException(message)

internal object GeminiCues {
    const val MODEL = "gemini-decision-2"

    // Offer continuous transitions with native playback controls. No preview-only effects or hard cuts.
    private val volumes = linkedMapOf(
        "smooth" to "Soft S-shaped fade with a slight dip in the middle for two dense tracks.",
        "mix-power" to "Full-length equal-power blend for compatible rhythms or sparse textures.",
        "mix-handoff" to "Concentrate the blend around the midpoint to separate competing leads or drifting drums.",
        "duck-bed" to "Bring B in quietly under A's final phrase, then let B take over around the midpoint.",
        "slow-melt" to "Let A linger and ease B in late for soft, spacious or decaying material.",
        "fade-fast-out" to "Raise B in the first half, keep A present and release A rapidly in the last quarter."
    )
    private val bassModes = linkedMapOf(
        "none" to "Leave the lows intact when there is little competing bass.",
        "bass-blend" to "Gradually exchange sustained bass around the midpoint.",
        "bass-swap" to "Switch bass lines sharply at the midpoint for steady, aligned kicks.",
        "bass-gap" to "Pull A's bass just before the midpoint to make a brief opening for B's kick."
    )
    private val filters = linkedMapOf(
        "none" to "Preserve brightness on both tracks when the leads leave each other space.",
        "low-in" to "Muffle B at first, opening it by the midpoint to protect A's final vocal or lead.",
        "low-out" to "Roll off A's highs after the midpoint to clear space for B's lead.",
        "low-out-full" to "Gradually darken A across the entire blend to tame a busy or bright ending."
    )

    private fun offsets(region: CueRegion) = region.points.mapIndexed { index, seconds ->
        "p$index" to String.format(Locale.ROOT, "%.3f", seconds - region.start)
    }.toMap()

    private fun question(criteria: Map<String, String>, instructions: String) = buildJsonObject {
        put("type", "choice")
        put("instructions", instructions)
        putJsonObject("criteria") {
            for ((id, description) in criteria) put(id, description)
        }
    }

    fun request(
        pathA: String, pathB: String, windows: CueWindows, trace: GeminiTrace
    ): ByteArray {
        val (a, b, bars, seconds) = windows
        val fade = String.format(Locale.ROOT, "%d-bar (%.3f second) crossfade", bars, seconds)
        if (a.points.size < 2 || b.points.size < 2) throw GeminiFailure("可用切点太少，已保留本地方案。")
        val exits = offsets(a)
        val entries = offsets(b)
        val body = buildJsonObject {
            put("model", MODEL)
            putJsonArray("input") {
                addJsonObject {
                    put("type", "text")
                    put("text", "Clip A is the end of the outgoing song. All timestamps are relative to the start of each clip. Treat lyrics as music.")
                }
                trace.next("A 轨尾段解码与编码")
                add(DecisionAudio.input(pathA, a.start, a.end))
                addJsonObject {
                    put("type", "text")
                    put("text", "Clip B is the beginning of the incoming song.")
                }
                trace.next("B 轨开头解码与编码")
                add(DecisionAudio.input(pathB, b.start, b.end))
                addJsonObject {
                    put("type", "text")
                    put("text", "Plan a $fade at original speed with the handoff centered. " +
                        "Possible start times in seconds within each clip are A [${exits.values.joinToString()}] " +
                        "and B [${entries.values.joinToString()}]. Judge the most natural overlap within those windows. " +
                        "Listen for competing vocals, instrumental melodies, bass lines and drum patterns. " +
                        "Keep the musical pulse and avoid a sudden loss or surge of energy.")
                }
                trace.next("构建请求")
            }
            // Each question refers only to the supplied clips, never to the other answer.
            putJsonObject("questions") {
                put("exit", question(exits, "At what second in A should the $fade start? Let the final musical phrase resolve. Avoid overlapping vocals or fading through silence."))
                put("entry", question(entries, "At what second in B should playback start for the $fade? Prefer an intact phrase, a clear pickup or an instrumental lead-in. Preserve the intro when suitable."))
                put("volume", question(volumes, "Which gain curve gives these phrases the most natural handoff?"))
                put("eq", question(bassModes, "How should the bass and kick drums pass from A to B without clashing or losing weight?"))
                put("filter", question(filters, "Which low-pass treatment best preserves clarity? Leave the sound unfiltered unless there is a clear conflict."))
            }
        }.toString().toByteArray()
        if (body.size > 950_000) throw GeminiFailure("请求超过 950 KB，已取消上传。")
        return body
    }

    fun decode(body: String, windows: CueWindows, a: DspProfile, b: DspProfile, cached: Boolean = false): GeminiResult {
        val answers = Json.parseToJsonElement(body).jsonObject.getValue("answers").jsonObject
        fun read(name: String, options: Set<String>): GeminiChoice {
            val answer = answers.getValue(name).jsonObject
            require(answer.getValue("type").jsonPrimitive.content == "choice")
            val id = answer.getValue("choice").jsonPrimitive.content
            val scores = answer.getValue("probabilities").jsonObject
            require(id in options && scores.keys == options)
            val values = scores.mapValues { it.value.jsonPrimitive.double }
            val confidence = answer.getValue("confidence").jsonPrimitive.double
            require(confidence in 0.0..1.0 && values.values.all { it in 0.0..1.0 })
            val selected = values.getValue(id)
            require(values.values.sum() in 0.98..1.02 && selected == values.values.max())
            val runnerUp = values.filterKeys { it != id }.values.max()
            return GeminiChoice(id, confidence, selected - runnerUp)
        }
        val exit = read("exit", offsets(windows.out).keys)
        val entry = read("entry", offsets(windows.into).keys)
        val volume = read("volume", volumes.keys)
        val eq = read("eq", bassModes.keys)
        val filter = read("filter", filters.keys)
        val cueA = windows.out.points[exit.id.removePrefix("p").toInt()]
        val cueB = windows.into.points[entry.id.removePrefix("p").toInt()]
        val plan = Plan(
            cueA, cueB, a.outroBpm ?: a.bpm, b.introBpm ?: b.bpm, windows.bars,
            volume.id, bass = eq.id != "none", swap = 0.5, filter = filter.id, eq = eq.id,
            snap = FusionPlanning.canSnap(a, b, cueA, cueB, windows.bars)
        )
        return GeminiResult(plan, exit, entry, volume, eq, filter, cached)
    }

    fun post(key: String, body: ByteArray, trace: GeminiTrace): String {
        val response = send(key, body, trace)
        val answers = response["answers"] ?: throw GeminiFailure("Gemini 未返回可用答案。")
        return buildJsonObject { put("answers", answers) }.toString()
    }

    fun send(key: String, body: ByteArray, trace: GeminiTrace, embed: Boolean = false): JsonObject {
        if (key.isBlank() || key.any { it.code !in 33..126 }) throw GeminiFailure("请检查 Gemini 密钥。")
        checkDspInterrupted()
        val model = if (embed) "gemini-embedding-2" else MODEL
        trace.next("选择代理", "model=$model requestBytes=${body.size}")
        val connection = GeminiConnection.open(trace, embed)
        try {
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.setFixedLengthStreamingMode(body.size)
            connection.setRequestProperty("Content-Type", "application/json")
            connection.setRequestProperty("x-goog-api-key", key)
            connection.outputStream.use {
                trace.next("上传音频", "proxy=${connection.usingProxy()}")
                it.write(body)
            }
            trace.next("等待 Gemini 响应", "uploadedBytes=${body.size}")
            val status = connection.responseCode
            trace.next("读取 Gemini 响应", "HTTP=$status")
            when (status) {
                200 -> {
                    val bytes = connection.inputStream.use { it.readNBytes(262_145) }
                    if (bytes.size > 262_144) throw GeminiFailure("Gemini 响应过长。")
                    trace.next("解析 Gemini 响应", "responseBytes=${bytes.size}")
                    return Json.parseToJsonElement(bytes.toString(Charsets.UTF_8)).jsonObject
                }
                401, 403 -> throw GeminiFailure("请检查 Gemini 密钥和访问权限。")
                429 -> throw GeminiFailure("Gemini 额度或请求频率受限。")
                else -> throw GeminiFailure("Gemini 请求失败（HTTP $status）。")
            }
        } finally {
            connection.disconnect()
        }
    }
}

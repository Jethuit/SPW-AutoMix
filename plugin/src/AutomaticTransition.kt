package automix

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

internal enum class TransitionMode(val localAlgorithm: MixAlgorithm) {
    J(MixAlgorithm.Original),
    G(MixAlgorithm.Spotify),
    Gemini(MixAlgorithm.Spotify)
}

internal data class AutomaticSettings(val cacheOnly: Boolean = false, val sections: Boolean = true) {
    // Persist the opt-in with the selected algorithm in one settings write.
    val selection get() = if (cacheOnly) "Gemini/cache/$sections" else "Gemini/online/$sections"

    companion object {
        fun read(value: String): AutomaticSettings? {
            val parts = value.split('/')
            if (parts.size != 3 || parts[0] != "Gemini") return null
            val sections = parts[2].toBooleanStrictOrNull() ?: return null
            val cacheOnly = when (val mode = parts[1]) {
                "cache" -> true
                "online" -> false
                else -> {
                    // Older builds used a zero daily limit to prohibit automatic uploads.
                    val legacyLimit = mode.toIntOrNull()?.takeIf { it in 0..10000 } ?: return null
                    legacyLimit == 0
                }
            }
            return AutomaticSettings(cacheOnly, sections)
        }
    }
}

internal class AutomaticRequest(val settings: AutomaticSettings, val ensureCurrent: () -> Unit)

/** Generated presets are separate from drafts and explicitly saved transitions. */
internal object AutomaticTransition {
    // Older entries begin with a non-negative cue time and contain only the winner.
    private const val CANDIDATES_V1 = -1
    private const val PARTIAL_CANDIDATES_V1 = -2
    private val maxCandidates = StructurePlanning.Style.entries.size + 1 // Optional long overlay

    fun packCandidates(options: List<FusionCandidate>, incomplete: Boolean = false): ByteArray {
        require(options.size in 1..maxCandidates)
        val buffer = ByteArrayOutputStream()
        DataOutputStream(buffer).use { out ->
            out.writeInt(if (incomplete) PARTIAL_CANDIDATES_V1 else CANDIDATES_V1)
            out.writeInt(options.size)
            for (option in options) {
                out.writeUTF(option.label)
                val bytes = pack(option.plan)
                out.writeInt(bytes.size)
                out.write(bytes)
                out.writeBoolean(option.advice != null)
                option.advice?.writeTo(out)
            }
        }
        return buffer.toByteArray()
    }

    fun unpackCandidates(bytes: ByteArray): GeneratedTransitions = DataInputStream(bytes.inputStream()).use { input ->
        val format = input.readInt()
        if (format != CANDIDATES_V1 && format != PARTIAL_CANDIDATES_V1) {
            val legacy = FusionCandidate("Gemini", unpack(bytes))
            return GeneratedTransitions(listOf(legacy), 1, 0, 0, false)
        }
        val count = input.readInt()
        require(count in 1..maxCandidates)
        val options = List(count) {
            val label = input.readUTF()
            val size = input.readInt()
            require(size in 1..input.available())
            val plan = unpack(input.readNBytes(size))
            val advice = if (input.readBoolean()) PairAdvice.read(input) else null
            FusionCandidate(label, plan, advice)
        }
        require(input.available() == 0)
        GeneratedTransitions(options, 1, 0, 0, incomplete = format == PARTIAL_CANDIDATES_V1)
    }

    // A completed set follows the two audio files, in order, until explicitly regenerated.
    fun presetKey(a: DspTrackCache.Source, b: DspTrackCache.Source): String =
        a.key("presets-v1:${b.key("presets-v1")}")

    // Older automatic results were indexed by the scoring settings as well.
    fun key(a: DspTrackCache.Source, b: DspTrackCache.Source, mode: AnalysisAlgorithm,
            gains: PreviewGains, sections: Boolean): String {
        val version = "auto-v1:${DecisionAudio.CACHE_ID}:$mode:$sections:${gains.aDb}:${gains.bDb}"
        return a.key("$version:${b.key(version)}")
    }

    fun pack(plan: Plan): ByteArray {
        val buffer = ByteArrayOutputStream()
        DataOutputStream(buffer).use { out ->
            out.writeDouble(plan.cueA)
            out.writeDouble(plan.cueB)
            out.writeDouble(plan.bpmA)
            out.writeDouble(plan.bpmB)
            out.writeInt(plan.bars)
            out.writeUTF(plan.volume)
            out.writeBoolean(plan.bass)
            out.writeDouble(plan.swap)
            out.writeUTF(plan.filter)
            out.writeUTF(plan.effect.id)
            out.writeUTF(plan.eq)
            out.writeBoolean(plan.snap)
            val tempo = plan.beatTempo
            if (tempo == null) out.writeByte(0) else tempo.writeGrid(out)
        }
        return buffer.toByteArray()
    }

    fun unpack(bytes: ByteArray): Plan = DataInputStream(bytes.inputStream()).use { input ->
        val plan = Plan(
            cueA = input.readDouble(), cueB = input.readDouble(),
            bpmA = input.readDouble(), bpmB = input.readDouble(),
            bars = input.readInt(), volume = input.readUTF(), bass = input.readBoolean(),
            swap = input.readDouble(), filter = input.readUTF(),
            effect = input.readUTF().let { id -> TransitionEffect.entries.single { it.id == id } },
            eq = input.readUTF(), snap = input.readBoolean()
        )
        val count = input.readUnsignedByte()
        val tempo = if (count == 0) null else {
            require(count in listOf(9, 17, 33))
            val grid = MixTempo.create(List(count) { input.readInt() }, List(count) { input.readInt() })
            requireNotNull(grid).also { require(it.matches(plan)) }
        }
        require(input.available() == 0 && plan.valid() && !plan.noMix && plan.cueB >= 0)
        plan.copy(tempo = tempo)
    }
}

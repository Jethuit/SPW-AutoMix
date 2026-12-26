package automix

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

internal data class AutomaticSettings(val dailyLimit: Int = 200, val sections: Boolean = true) {
    init { require(dailyLimit in 0..10000) }

    // Persist the opt-in with the selected algorithm in one settings write.
    val selection get() = "Gemini/$dailyLimit/$sections"

    companion object {
        fun read(value: String): AutomaticSettings? {
            val parts = value.split('/')
            if (parts.size != 3 || parts[0] != "Gemini") return null
            val limit = parts[1].toIntOrNull()?.takeIf { it in 0..10000 } ?: return null
            return AutomaticSettings(limit, parts[2].toBooleanStrictOrNull() ?: return null)
        }
    }
}

internal class AutomaticRequest(val settings: AutomaticSettings, val ensureCurrent: () -> Unit)

/** Separate from manual edits. A cached choice also depends on the scoring inputs. */
internal object AutomaticTransition {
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

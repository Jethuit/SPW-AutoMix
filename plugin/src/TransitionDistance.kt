package automix

import automix.SpotifyMixPlanning.EdgeProfile
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log2
import kotlin.math.sin

/** Directed audio distance for picking the next song. Tempo and key use circular coordinates. */
internal object TransitionDistance {
    // A unit circle's chord grows by 2π per octave near zero. Preserve G's
    // local tempo weight while mapping half/double time to the same point.
    private const val TEMPO_SCALE = 2.4 / (2 * PI)
    private val fifths = DoubleArray(7) { sin(PI * it / 12) }

    class Point(val profile: EdgeProfile, reliable: Boolean) {
        val hasTempo = reliable && profile.bpm.isFinite() && profile.bpm > 0.0
        private val angle = if (hasTempo) 2 * PI * (log2(profile.bpm) % 1.0) else 0.0
        private val x = TEMPO_SCALE * cos(angle)
        private val y = TEMPO_SCALE * sin(angle)
        private val key = profile.key?.dropLast(1)?.toIntOrNull()?.takeIf { it in 1..12 }

        // The vertical separation of the two mode circles equals one fifth.
        private fun keyDistanceSquared(other: Point): Double {
            if (key == null || other.key == null) return 0.45 * 0.45
            val steps = abs(key - other.key)
            val circle = fifths[minOf(steps, 12 - steps)]
            val mode = if (profile.key?.last() == other.profile.key?.last()) 0.0 else fifths[1]
            return circle * circle + mode * mode
        }

        fun strong(other: Point): Boolean = hasTempo && other.hasTempo &&
            Plan.canAlignBeatMatch(profile.bpm, other.profile.bpm, 2) && keyDistanceSquared(other) <= 0.6 * 0.6

        fun costSquared(other: Point): Double {
            val tempo = if (hasTempo && other.hasTempo) {
                (x - other.x) * (x - other.x) + (y - other.y) * (y - other.y)
            } else 0.75 * 0.75
            val a = profile.timbre
            val b = other.profile.timbre
            val timbre = if (a != null && b != null) {
                a.indices.sumOf { (a[it] - b[it]) * (a[it] - b[it]) } * 0.5
            } else 0.12
            val energy = (abs(profile.energy - other.profile.energy) / 18.0).coerceAtMost(1.0)
            val clash = profile.voice * other.profile.voice
            return 0.50 * tempo + 0.30 * keyDistanceSquared(other) + 0.10 * timbre +
                0.10 * energy * energy + 0.08 * clash * clash
        }
    }
}

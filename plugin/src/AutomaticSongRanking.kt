@file:OptIn(com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class)

package automix

import kotlin.math.sqrt

/** One pass over the indexed, unplayed songs. Never retain a page of clip vectors. */
internal class AutomaticSongRanking {
    private data class Candidate(
        val match: EmbeddingIndex.Match,
        val signature: FloatArray,
        val similarity: Double
    )

    private val sum = DoubleArray(EmbeddingIndex.DIMENSIONS)
    private val shortlist = mutableListOf<Candidate>()
    private var current: FloatArray? = null
    private var count = 0

    private fun signature(song: EmbeddingIndex.Song): FloatArray? {
        val head = song.head.vector ?: return null
        val tail = song.tail.vector ?: return null
        val average = song.styleVector(head, tail) ?: return null
        for (i in average.indices) sum[i] += average[i]
        count++
        return average
    }

    fun addPage(index: EmbeddingIndex) {
        val anchor = index.songs.first()
        val tail = anchor.tail.vector ?: return
        if (current == null) current = signature(anchor)
        val source = current ?: return
        for (song in index.songs.drop(1)) {
            checkDspInterrupted()
            val head = song.head.vector ?: continue
            val target = signature(song) ?: continue
            val similarity = EmbeddingIndex.cosine(source, target)
            val match = EmbeddingIndex.Match(anchor.item, song.item, EmbeddingIndex.cosine(tail, head))
            shortlist.add(Candidate(match, target, similarity))
        }
        // Only the closest songs need their cached beat and timbre maps loaded.
        shortlist.sortByDescending { it.similarity }
        if (shortlist.size > 32) shortlist.subList(32, shortlist.size).clear()
    }

    private fun centered(vector: FloatArray): FloatArray? {
        // Subtract shared sound characteristics across the whole pool, never per page.
        val residual = FloatArray(vector.size) { (vector[it] - sum[it] / count).toFloat() }
        val length = sqrt(residual.sumOf { it.toDouble() * it })
        if (length < 1e-6) return null
        return FloatArray(vector.size) { (residual[it] / length).toFloat() }
    }

    fun best(load: (String) -> Audio?): EmbeddingIndex.Match? {
        val first = shortlist.firstOrNull() ?: return null
        if (shortlist.size == 1) return first.match
        // A very small pool cannot supply a stable reference sound.
        val reference = if (count >= 8) current?.let(::centered) else null
        val styles = shortlist.map { candidate ->
            val target = if (reference != null) centered(candidate.signature) else null
            if (reference != null && target != null) EmbeddingIndex.cosine(reference, target)
            else candidate.similarity
        }
        val floor = styles.max() - if (reference == null) 0.08 else 0.24
        val outgoing = load(first.match.a.path)
        var bestScore = Double.NEGATIVE_INFINITY
        var winner = first.match
        for ((i, candidate) in shortlist.withIndex()) {
            checkDspInterrupted()
            if (styles[i] < floor) continue
            val sound = 0.45 * candidate.similarity + 0.32 * styles[i] + 0.23 * candidate.match.similarity
            val penalty = if (outgoing == null) 0.0 else {
                val incoming = load(candidate.match.b.path)
                // Missing analysis is neither a perfect handoff nor a reason to discard a song.
                if (incoming == null) 0.10 else outgoing.penalty(incoming)
            }
            val score = sound - penalty
            if (score > bestScore) {
                bestScore = score
                winner = candidate.match
            }
        }
        return winner
    }

    class Audio(private val track: SpotifyMixPlanning.Track, private val timbre: DoubleArray?) {
        fun penalty(next: Audio): Double {
            val exit = TransitionDistance.Point(track.outro, track.reliable)
            val entry = TransitionDistance.Point(next.track.intro, next.track.reliable)
            val mismatch = when {
                !exit.hasTempo || !entry.hasTempo -> 0.0
                !Plan.canAlignBeatMatch(track.outro.bpm, next.track.intro.bpm, 2) -> 0.10
                !exit.strong(entry) -> 0.045
                else -> 0.0
            }
            val other = next.timbre
            val timbreDistance = if (timbre == null || other == null) 0.30 else {
                sqrt(timbre.indices.sumOf { i ->
                    val delta = timbre[i] - other[i]
                    delta * delta
                })
            }
            return 0.36 * exit.costSquared(entry) + mismatch + 0.10 * timbreDistance
        }
    }
}

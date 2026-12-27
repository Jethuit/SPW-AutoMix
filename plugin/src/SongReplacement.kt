package automix

import androidx.compose.runtime.mutableStateListOf

/** A single move (or an insertion when from == -1), identified by queue rows, not song titles. */
internal class SongReplacement(
    val after: Int,
    val from: Int,
    val anchor: PlayingSlot,
    val previous: PlayingSlot,
    val chosen: PlayingSlot
) {
    val inserted get() = from == -1

    fun restoreOrder(order: List<Int>): List<Int> {
        require(order.getOrNull(after) == anchor.queueId && order.getOrNull(after + 1) == chosen.queueId)
        return order.toMutableList().apply {
            val moved = removeAt(after + 1)
            if (!inserted) add(from, moved)
        }
    }
}

/** Retain one queue order plus one small inverse operation per click. */
internal class SongReplacementHistory {
    private val steps = mutableStateListOf<SongReplacement>()
    private var expected = emptyList<Int>()
    private var shuffled = false

    fun latest(order: List<Int>, random: Boolean, after: Int): SongReplacement? {
        val step = steps.lastOrNull() ?: return null
        return step.takeIf { it.after == after && random == shuffled && order == expected }
    }

    fun record(before: List<Int>, updated: List<Int>, random: Boolean, step: SongReplacement) {
        if (before != expected || random != shuffled) steps.clear()
        expected = updated
        shuffled = random
        steps.add(step)
    }

    fun restored(step: SongReplacement, order: List<Int>) {
        check(steps.last() === step)
        expected = order
        steps.removeAt(steps.lastIndex)
    }
}

package automix

internal data class QueueOrder(val ids: List<Int>, val currentIndex: Int, val shuffled: Boolean) {
    val fixedPrefix get() = if (currentIndex in ids.indices) currentIndex + 1 else 0
}

internal data class QueueReorderOutcome(val complete: Boolean, val moves: Int)

internal fun QueueOrder.requireUpcomingPermutation(target: List<Int>) {
    require(target.size == ids.size && target.toSet().size == target.size &&
        target.toSet() == ids.toSet() && target.take(fixedPrefix) == ids.take(fixedPrefix))
}

/** Compatibility path for hosts or playback sessions without a native batch update. */
internal suspend fun applyUpcomingQueueOrder(
    initial: QueueOrder,
    target: List<Int>,
    current: () -> QueueOrder?,
    move: suspend (QueueOrder, Int, Int) -> QueueOrder?
): QueueReorderOutcome {
    initial.requireUpcomingPermutation(target)
    val fixed = initial.fixedPrefix
    if (initial.shuffled || current() != initial) return QueueReorderOutcome(false, 0)

    var state = initial
    var moved = 0
    for (destination in fixed until target.size) {
        if (state.ids[destination] == target[destination]) continue
        if (current() != state) return QueueReorderOutcome(false, moved)
        val source = state.ids.indexOf(target[destination])
        val expected = state.copy(ids = state.ids.toMutableList().apply { add(destination, removeAt(source)) })
        val observed = move(state, source, destination)
        if (observed != expected) return QueueReorderOutcome(false, moved)
        state = expected
        moved++
    }
    return QueueReorderOutcome(current() == state, moved)
}

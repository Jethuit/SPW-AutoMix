package automix

import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import java.lang.reflect.Field
import java.lang.reflect.Method

/** Updates existing native queue entries and lets SPW publish its own immutable snapshot. */
internal class HostQueueBatch(
    symbols: HostSymbols, queue: HostType, private val itemId: Field, private val queueStates: Method
) {
    private val state = symbols.named("com.xuncorp.spc.core.queue.PlaybackQueueState")
    private val mode = symbols.named("com.xuncorp.spc.core.queue.PlaybackQueue\$Mode")
    private val list = "Ljava/util/List;"
    private val shape = listOf(mode.descriptor, list, "I", list, "I", "Z")
    private val publisher = queue.method("播放队列状态发布") { method ->
        !method.isStatic && method.symbol.descriptor == "()V" &&
            method.calls.any { it.owner == state.owner && it.name == "<init>" && it.arguments == shape } &&
            method.calls.any {
                it.owner == "kotlinx/coroutines/flow/MutableStateFlow" && it.name in setOf("setValue", "compareAndSet")
            }
    }
    private val fields = publisher.reads.filter {
        it.owner == queue.owner && it.descriptor != "Lkotlinx/coroutines/flow/MutableStateFlow;"
    }.also { check(it.map(HostSymbol::descriptor) == shape) { "播放队列原生布局已变化" } }
    private val nativeMode = symbols.field(fields[0])
    private val nativeOrder = symbols.field(fields[1])
    private val currentIndex = symbols.field(fields[2])
    private val queueLock = symbols.field(queue.field("原生队列锁") { field, _ ->
        field.descriptor == "Lkotlinx/coroutines/sync/Mutex;"
    })
    private val publish = symbols.method(publisher.symbol)
    private val publishedOrder = symbols.field(state.dataField("normalQueue", list))
    private val publishedIndex = symbols.field(state.dataField("normalIndex", "I"))
    private val publishedMode = symbols.field(state.dataField("mode", mode.descriptor))

    suspend fun reorder(
        nativeQueue: Any, initial: QueueOrder, target: List<Int>, isLocalPlayback: () -> Boolean
    ): QueueReorderOutcome? {
        initial.requireUpcomingPermutation(target)
        val mutex = queueLock.get(nativeQueue) as Mutex
        mutex.lock()
        try {
            if (!isLocalPlayback()) return null
            val states = queueStates.invoke(nativeQueue) as StateFlow<*>
            val before = states.value ?: return QueueReorderOutcome(false, 0)
            val native = nativeOrder.get(nativeQueue) as List<*>
            val ids = native.map(itemId::getInt)
            val sameSnapshot = ids == initial.ids && publishedIds(before) == ids &&
                publishedIndex.getInt(before) == initial.currentIndex && currentIndex.getInt(nativeQueue) == initial.currentIndex &&
                nativeMode.get(nativeQueue) == publishedMode.get(before)
            val shuffled = (publishedMode.get(before) as Enum<*>).name == "Random"
            if (!sameSnapshot || shuffled || initial.shuffled) return QueueReorderOutcome(false, 0)
            if (ids == target) return QueueReorderOutcome(true, 0)

            val byId = ids.zip(native).toMap()
            val reordered = target.mapTo(ArrayList(target.size), byId::getValue)
            try {
                // The current item and its index are fixed, so the shuffle index stays valid.
                nativeOrder.set(nativeQueue, reordered)
                publish.invoke(nativeQueue)
            } catch (failure: ReflectiveOperationException) {
                if (states.value === before) {
                    if (nativeOrder.get(nativeQueue) === reordered) nativeOrder.set(nativeQueue, native)
                    return null
                }
                throw failure
            }
            val after = states.value
            val committed = after != null && publishedIds(after) == target &&
                publishedIndex.getInt(after) == initial.currentIndex
            return QueueReorderOutcome(committed, if (committed) 1 else 0)
        } finally {
            mutex.unlock()
        }
    }

    private fun publishedIds(state: Any): List<Int> = (publishedOrder.get(state) as List<*>).map(itemId::getInt)
}

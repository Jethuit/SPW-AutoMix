package automix

import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException

internal enum class AnalysisPriority { Playback, Editor, Background }

internal class TrackAnalysisScheduler<K, V> : AutoCloseable {
    private class Flight<K, V>(
        val key: K, var priority: AnalysisPriority, val analyze: (AnalysisPriority) -> V
    ) {
        val result = CompletableFuture<V>()
        var waiters = 0
        var runner: Thread? = null
        var abandoned = false
        var idleWork = false
    }

    private val monitor = Object()
    private val flights = mutableMapOf<K, Flight<K, V>>()
    private val pending = LinkedHashSet<Flight<K, V>>()
    private var closed = false

    // Each lane can help higher priorities while reserving its own capacity from lower priorities.
    init {
        for (lane in AnalysisPriority.entries) {
            Thread({ work(lane) }, "AutoMix analysis ${lane.name}").apply { isDaemon = true; start() }
        }
    }

    fun await(key: K, priority: AnalysisPriority, analyze: (AnalysisPriority) -> V): V {
        while (true) {
            checkDspInterrupted()
            val flight = synchronized(monitor) {
                check(!closed) { "插件已停用" }
                flights.getOrPut(key) {
                    Flight(key, priority, analyze).also(pending::add)
                }.also {
                    it.waiters++
                    if (priority < it.priority) it.priority = priority
                    monitor.notifyAll()
                }
            }
            try {
                return flight.result.get()
            } catch (failure: ExecutionException) {
                // A new waiter can arrive while a previous, abandoned decode is unwinding.
                if (!synchronized(monitor) { flight.abandoned && !closed }) throw failure.cause ?: failure
            } finally {
                synchronized(monitor) {
                    flight.waiters--
                    if (flight.waiters == 0 && !flight.result.isDone && !flight.idleWork) {
                        flight.abandoned = true
                        if (pending.remove(flight)) flights.remove(key, flight)
                        flight.runner?.interrupt()
                    }
                }
            }
        }
    }

    fun offerIdle(key: K, analyze: (AnalysisPriority) -> V): CompletableFuture<V> = synchronized(monitor) {
        if (closed) return@synchronized CompletableFuture.failedFuture(InterruptedException("插件已停用"))
        val flight = flights.getOrPut(key) { Flight(key, AnalysisPriority.Background, analyze).also(pending::add) }
        if (flight.abandoned) {
            // The runner removes this flight before completing its result.
            return@synchronized flight.result.exceptionallyCompose { failure ->
                if (flight.abandoned) offerIdle(key, analyze) else CompletableFuture.failedFuture(failure)
            }
        }
        flight.idleWork = true
        monitor.notifyAll()
        flight.result
    }

    private fun take(lane: AnalysisPriority): Flight<K, V>? = synchronized(monitor) {
        while (!closed) {
            val ready = pending.asSequence().filter { it.priority <= lane && (!it.idleWork || it.waiters > 0) }
                .minByOrNull { it.priority }
            val idle = lane == AnalysisPriority.Background &&
                flights.values.none { it.runner != null && it.priority < AnalysisPriority.Background }
            val flight = ready ?: if (idle) pending.firstOrNull { it.idleWork } else null
            if (flight != null) {
                pending.remove(flight)
                flight.runner = Thread.currentThread()
                return@synchronized flight
            }
            monitor.wait()
        }
        null
    }

    private fun work(lane: AnalysisPriority) {
        while (true) {
            val flight = take(lane) ?: return
            val result = runCatching { flight.analyze(lane) }
            synchronized(monitor) {
                flights.remove(flight.key, flight)
                flight.runner = null
                Thread.interrupted()
                result.fold(flight.result::complete, flight.result::completeExceptionally)
                monitor.notifyAll()
            }
        }
    }

    fun cancelAll() = synchronized(monitor) {
        val cancelled = flights.values.toList()
        flights.clear()
        pending.clear()
        for (flight in cancelled) {
            flight.abandoned = false
            flight.runner?.interrupt()
            flight.result.completeExceptionally(InterruptedException(if (closed) "插件已停用" else "正在清空分析缓存"))
        }
        monitor.notifyAll()
    }

    override fun close() = synchronized(monitor) {
        closed = true
        cancelAll()
    }
}

package automix

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.CancellationException

/** Stage times share the click timestamp so a deferred leave guard is visible separately. */
internal class EditorOpenTiming(private val requestedAt: Long, private val ticket: Long) {
    private var firstDraw = false
    private var wavesDrawn = false

    init { mark("导航通过") }

    fun pageDrawn() {
        if (firstDraw) return
        firstDraw = true
        mark("首帧绘制")
    }

    fun waveformDrawn() {
        if (wavesDrawn) return
        wavesDrawn = true
        mark("双轨绘制")
    }

    fun entered() = mark("入场结束")

    private fun mark(stage: String) {
        val elapsedMs = (System.nanoTime() - requestedAt) / 1_000_000
        AutoMixLog.info("编辑器打开 #$ticket $stage elapsedMs=$elapsedMs")
    }
}

/** Only pass fixed event names and non-sensitive counters. Never serialize exception messages. */
internal object AutoMixLog {
    private const val MAX_BYTES = 512 * 1024
    private val timestamp = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss.SSSXXX")
    @Volatile private var entries: Channel<String>? = null
    private var writer: Job? = null

    @Synchronized fun start(directory: Path, version: String, hostVersion: String) {
        val previous = stop()
        val queue = Channel<String>(256, BufferOverflow.DROP_OLDEST)
        entries = queue
        writer = CoroutineScope(Dispatchers.IO).launch {
            previous?.join()
            val active = directory.resolve("automix.log")
            val backup = directory.resolve("automix.1.log")
            var reported = false
            for (entry in queue) {
                try {
                    Files.createDirectories(directory)
                    val bytes = entry.toByteArray()
                    if (Files.exists(active) && Files.size(active) + bytes.size > MAX_BYTES) {
                        Files.move(active, backup, StandardCopyOption.REPLACE_EXISTING)
                    }
                    Files.write(active, bytes, StandardOpenOption.CREATE, StandardOpenOption.APPEND)
                    reported = false
                } catch (failure: Exception) {
                    if (!reported) System.err.println("AutoMix 诊断日志写入失败 · ${failure.javaClass.simpleName}")
                    reported = true
                }
            }
        }
        info("启动 AutoMix=$version SPW=$hostVersion Java=${Runtime.version().feature()}")
    }

    @Synchronized fun stop(): Job? {
        entries?.close()
        entries = null
        return writer
    }

    fun info(event: String) = write("INFO", event, null)

    fun failure(event: String, error: Throwable) {
        if (error is CancellationException || error is InterruptedException) return
        write("ERROR", event, error)
    }

    private fun write(level: String, event: String, error: Throwable?) {
        val queue = entries ?: return
        val entry = buildString {
            append(OffsetDateTime.now().format(timestamp)).append(" ").append(level).append(" ")
            appendLine(event.replace('\n', ' ').replace('\r', ' ').take(512))
            // File paths, response bodies and keys can all occur in Throwable.message.
            if (error != null) for (cause in generateSequence(error) { it.cause }.take(5)) {
                append(if (cause === error) "  " else "  caused by ").appendLine(cause.javaClass.name)
                for (frame in cause.stackTrace.take(16)) {
                    append("    at ").append(frame.className).append('.').append(frame.methodName)
                        .append(':').appendLine(frame.lineNumber)
                }
            }
        }
        queue.trySend(entry.take(16_384))
    }
}

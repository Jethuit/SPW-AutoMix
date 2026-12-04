package automix

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Manages the out-of-process Beat This! ONNX Runtime worker (automix-beat.exe).
 * Starts lazily on first track analysis, stays resident across batch playlist scans to eliminate
 * model cold-start overhead, auto-exits after IDLE_TIMEOUT_SECONDS to return 100% of RAM, and
 * forcibly terminates on thread interruption or plugin shutdown so SPW is never blocked or destabilized.
 */
internal class BeatModelWorker(private val runtimeDir: () -> Path?) {
    data class Logits(val beat: FloatArray, val downbeat: FloatArray)

    private val lock = Any()
    private val idleTimer = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "automix-beat-idle").apply { isDaemon = true }
    }

    @Volatile private var process: Process? = null
    private var stdin: BufferedOutputStream? = null
    private var stdout: BufferedInputStream? = null
    private var idleShutdown: ScheduledFuture<*>? = null
    @Volatile private var closed = false
    private var cpuOnly = false
    private val transfer = ByteBuffer.allocate(64 * 1024).order(ByteOrder.LITTLE_ENDIAN)
    private val resources by lazy {
        val loader = BeatModelWorker::class.java.classLoader
        val directory = System.getProperty("compose.application.resources.dir")?.let(Path::of)
            ?: HostSymbols.source(loader).resolveSibling("resources")
        directory.toRealPath()
    }

    fun predict(spectrogram: DspLogMel.Spectrogram): Logits? {
        if (spectrogram.frames <= 0) return null
        checkDspInterrupted()
        val dir = try {
            runtimeDir()
        } catch (e: InterruptedException) {
            throw e
        } catch (_: Exception) {
            return null
        } ?: return null

        val exe = dir.resolve(EXECUTABLE)
        val model = dir.resolve(MODEL_FILE)
        if (!Files.isRegularFile(exe) || !Files.isRegularFile(model)) return null

        synchronized(lock) {
            if (closed) return null
            cancelIdleShutdownLocked()
            while (true) {
                try {
                    val proc = ensureStartedLocked(exe, model)
                    val result = inferLocked(proc, spectrogram)
                    if (result != null) {
                        scheduleIdleShutdownLocked()
                        return result
                    }
                } catch (failure: InterruptedException) {
                    killProcessLocked()
                    throw failure
                } catch (failure: Exception) {
                    killProcessLocked()
                    if (Thread.interrupted() || closed) {
                        throw InterruptedException("Beat model inference interrupted").apply { initCause(failure) }
                    }
                }
                killProcessLocked()
                if (cpuOnly) return null
                // A driver can terminate or hang the helper before it can retry on CPU itself.
                cpuOnly = true
            }
        }
    }

    private fun inferLocked(proc: Process, spectrogram: DspLogMel.Spectrogram): Logits? {
        val owner = Thread.currentThread()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20L + spectrogram.frames / 500L)
        val watcher = Thread.ofVirtual().name("automix-beat-cancel").start {
            while (!Thread.currentThread().isInterrupted) {
                if (owner.isInterrupted || System.nanoTime() >= deadline) {
                    killProcess(proc)
                    return@start
                }
                try {
                    Thread.sleep(50)
                } catch (_: InterruptedException) {
                    return@start
                }
            }
        }
        return try {
            exchangeLocked(spectrogram)
        } finally {
            watcher.interrupt()
        }
    }

    fun close() {
        closed = true
        // Release any pipe I/O before waiting for the request that owns the lock.
        process?.let(::killProcess)
        synchronized(lock) {
            cancelIdleShutdownLocked()
            killProcessLocked()
        }
        idleTimer.shutdownNow()
    }

    private fun ensureStartedLocked(exe: Path, model: Path): Process {
        val existing = process
        if (existing != null && existing.isAlive && stdin != null && stdout != null) {
            return existing
        }
        killProcessLocked()
        val threads = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(2, 4)
        val command = mutableListOf(exe.toString(), model.toString(), resources.toString(), threads.toString())
        if (cpuOnly) command += "--cpu"
        val proc = ProcessBuilder(command).directory(exe.parent.toFile()).start()
        process = proc
        if (closed) throw InterruptedException("Beat worker closed during startup")
        checkDspInterrupted()
        Thread.ofVirtual().name("automix-beat-stderr").start {
            runCatching { proc.errorStream.use { it.transferTo(OutputStream.nullOutputStream()) } }
        }
        val out = BufferedInputStream(proc.inputStream, 64 * 1024)
        stdin = BufferedOutputStream(proc.outputStream, 64 * 1024)
        stdout = out
        val handshake = FutureTask {
            ByteArray(5).also { readExact(out, it, it.size) }
        }
        Thread.ofVirtual().name("automix-beat-handshake").start(handshake)
        try {
            val magic = handshake.get(START_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            when (magic.decodeToString()) {
                "ABT2C" -> cpuOnly = true
                "ABT2G" -> Unit
                else -> throw IOException("Unexpected beat worker handshake")
            }
        } catch (e: TimeoutException) {
            throw IOException("Beat worker startup timed out", e)
        } catch (e: ExecutionException) {
            throw IOException("Could not read beat worker handshake", e.cause)
        } finally {
            handshake.cancel(true)
        }
        if (closed) throw InterruptedException("Beat worker closed during startup")
        return proc
    }

    private fun exchangeLocked(spectrogram: DspLogMel.Spectrogram): Logits? {
        val inp = stdin ?: throw IOException("Beat worker stdin closed")
        val out = stdout ?: throw IOException("Beat worker stdout closed")

        transfer.clear()
        transfer.putInt(spectrogram.frames).putInt(CHUNK_SIZE).putInt(BORDER_SIZE)
        inp.write(transfer.array(), 0, 12)

        val chunkFloats = transfer.capacity() / Float.SIZE_BYTES
        val data = spectrogram.data
        var offset = 0
        while (offset < data.size) {
            if (Thread.currentThread().isInterrupted) throw IOException("Interrupted during send")
            val count = minOf(chunkFloats, data.size - offset)
            transfer.clear()
            transfer.asFloatBuffer().put(data, offset, count)
            inp.write(transfer.array(), 0, count * Float.SIZE_BYTES)
            offset += count
        }
        inp.flush()

        readExact(out, transfer.array(), 8)
        transfer.rewind()
        val status = transfer.int
        val outFrames = transfer.int
        if (status != 0 || outFrames != spectrogram.frames) return null
        return Logits(readFloatArray(out, outFrames), readFloatArray(out, outFrames))
    }

    private fun readFloatArray(input: InputStream, count: Int): FloatArray {
        val result = FloatArray(count)
        var offset = 0
        while (offset < count) {
            val length = minOf(count - offset, transfer.capacity() / Float.SIZE_BYTES)
            readExact(input, transfer.array(), length * Float.SIZE_BYTES)
            transfer.rewind()
            transfer.asFloatBuffer().get(result, offset, length)
            offset += length
        }
        return result
    }

    private fun readExact(input: InputStream, dest: ByteArray, size: Int) {
        var offset = 0
        while (offset < size) {
            val read = input.read(dest, offset, size - offset)
            if (read < 0) throw EOFException("Beat worker exited unexpectedly")
            offset += read
        }
    }

    private fun scheduleIdleShutdownLocked() {
        cancelIdleShutdownLocked()
        if (closed) return
        idleShutdown = idleTimer.schedule({
            synchronized(lock) {
                stopGracefullyOrKillLocked()
            }
        }, IDLE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
    }

    private fun cancelIdleShutdownLocked() {
        idleShutdown?.cancel(false)
        idleShutdown = null
    }

    private fun stopGracefullyOrKillLocked() {
        val proc = process ?: return
        try {
            stdin?.let { inp ->
                inp.write(ByteArray(12)) // frames = 0 -> graceful exit
                inp.flush()
                inp.close()
            }
            if (!proc.waitFor(2, TimeUnit.SECONDS)) {
                killProcess(proc)
            }
        } catch (_: Exception) {
            killProcess(proc)
        } finally {
            runCatching { stdin?.close() }
            runCatching { stdout?.close() }
            process = null
            stdin = null
            stdout = null
        }
    }

    private fun killProcessLocked() {
        process?.takeIf { it.isAlive }?.let(::killProcess)
        runCatching { stdin?.close() }
        runCatching { stdout?.close() }
        process = null
        stdin = null
        stdout = null
    }

    private fun killProcess(proc: Process) {
        runCatching { proc.descendants().use { children -> children.forEach { it.destroyForcibly() } } }
        runCatching { proc.destroyForcibly() }
        runCatching { proc.waitFor(1, TimeUnit.SECONDS) }
    }

    companion object {
        const val EXECUTABLE = "automix-beat.exe"
        const val MODEL_FILE = "beat_this_small0.onnx"
        private const val CHUNK_SIZE = 750
        private const val BORDER_SIZE = 100
        private const val START_TIMEOUT_SECONDS = 30L
        private const val IDLE_TIMEOUT_SECONDS = 20L
    }
}

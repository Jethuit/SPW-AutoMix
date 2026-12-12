package automix

import java.io.OutputStream
import java.nio.channels.FileChannel
import java.nio.channels.FileLockInterruptionException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.BasicFileAttributes
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.locks.ReentrantLock
import java.util.zip.ZipInputStream

internal object PortableRuntime {
    private val prepareLock = ReentrantLock()
    private val bundleName = Regex("[0-9a-f]{64}")
    private const val RETIRED_PREFIX = "retired-"
    private val bundleId by lazy {
        val id = resource("automix-runtime.sha256").bufferedReader().use { it.readText().trim() }
        check(bundleName.matches(id)) { "内置音频运行环境缺少有效的校验值" }
        id
    }

    fun start(directory: Path, launch: (Path) -> Process): Process = locked(directory) { root, runtime ->
        if (!ready(runtime)) install(root, runtime)
        checkDspInterrupted()
        launch(runtime)
    }

    fun pruneIdle(directory: Path) {
        if (!Files.isDirectory(directory, NOFOLLOW_LINKS)) return
        locked(directory) { root, runtime -> prune(root, runtime) }
    }

    private fun <T> locked(directory: Path, operation: (Path, Path) -> T): T {
        val root = directory.toAbsolutePath().normalize()
        prepareLock.lockInterruptibly()
        try {
            Files.createDirectories(root)
            FileChannel.open(root.resolve("install.lock"), CREATE, WRITE).use { channel ->
                channel.lock().use {
                    checkDspInterrupted()
                    return operation(root, root.resolve(bundleId))
                }
            }
        } catch (e: FileLockInterruptionException) {
            throw InterruptedException("节拍分析运行环境操作已取消").apply { initCause(e) }
        } finally {
            prepareLock.unlock()
        }
    }

    private fun install(root: Path, runtime: Path) {
        val staging = Files.createTempDirectory(root, "install-")
        try {
            unpack(staging)
            checkDspInterrupted()
            check(hasBeatRuntime(staging)) { "内置节拍分析运行环境不完整" }
            Files.createFile(staging.resolve(".ready"))
            deleteDirectory(runtime)
            try {
                Files.move(staging, runtime, ATOMIC_MOVE)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(staging, runtime)
            }
        } finally {
            deleteDirectory(staging)
        }
    }

    private fun prune(root: Path, runtime: Path) {
        val candidates = Files.newDirectoryStream(root).use { entries ->
            entries.filter { path ->
                path != runtime && bundleName.matches(path.fileName.toString().removePrefix(RETIRED_PREFIX)) &&
                    Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS).let {
                        it.isDirectory && !it.isOther
                    }
            }
        }
        val (retired, previous) = candidates.partition { it.fileName.toString().startsWith(RETIRED_PREFIX) }
        val obsolete = previous.filter { Files.isRegularFile(it.resolve(".ready"), NOFOLLOW_LINKS) }
        if (obsolete.isEmpty() && retired.isEmpty()) return

        val running = ProcessHandle.allProcesses().use { processes ->
            processes.map { it.info().command().orElse(null) }
                .toList().filterNotNull().mapTo(mutableSetOf()) { Path.of(it).normalize().parent }
        }
        for (path in retired + obsolete) {
            checkDspInterrupted()
            if (path in running) continue
            // Detach the whole copy before deleting files. Windows can reject a move while it is in use.
            runCatching {
                val retiredPath = if (path in retired) path else
                    Files.move(path, path.resolveSibling(RETIRED_PREFIX + path.fileName), ATOMIC_MOVE)
                deleteDirectory(retiredPath)
            }.onFailure { System.err.println("AutoMix 旧运行环境暂未回收 · ${it.message}") }
        }
    }

    private fun ready(directory: Path): Boolean =
        Files.isDirectory(directory, NOFOLLOW_LINKS) && Files.isRegularFile(directory.resolve(".ready")) &&
            hasBeatRuntime(directory)

    private fun hasBeatRuntime(directory: Path): Boolean =
        Files.isRegularFile(directory.resolve(BeatModelWorker.EXECUTABLE)) &&
            Files.isRegularFile(directory.resolve(BeatModelWorker.MODEL_FILE))

    private fun resource(name: String) = checkNotNull(PortableRuntime::class.java.getResourceAsStream("/$name")) {
        "安装包缺少内置运行环境资源 · $name"
    }

    private fun unpack(directory: Path) {
        val digest = MessageDigest.getInstance("SHA-256")
        DigestInputStream(resource("automix-runtime.zip").buffered(), digest).use { input ->
            ZipInputStream(input).use { archive ->
                while (true) {
                    val entry = archive.nextEntry ?: break
                    if (Thread.currentThread().isInterrupted) throw InterruptedException()
                    val target = directory.resolve(entry.name).normalize()
                    check(target != directory && target.startsWith(directory)) { "内置运行环境包含无效的文件路径" }
                    if (entry.isDirectory) {
                        Files.createDirectories(target)
                    } else {
                        Files.createDirectories(target.parent)
                        Files.copy(archive, target)
                    }
                    archive.closeEntry()
                }
                input.transferTo(OutputStream.nullOutputStream())
            }
        }
        check(HexFormat.of().formatHex(digest.digest()) == bundleId) { "内置音频运行环境校验失败，请重新导入安装包" }
    }

    private fun deleteDirectory(directory: Path) {
        val attributes = try {
            Files.readAttributes(directory, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        } catch (_: NoSuchFileException) {
            return
        }
        if (attributes.isDirectory && !attributes.isOther) {
            Files.newDirectoryStream(directory).use { paths -> paths.forEach(::deleteDirectory) }
        }
        Files.deleteIfExists(directory)
    }
}

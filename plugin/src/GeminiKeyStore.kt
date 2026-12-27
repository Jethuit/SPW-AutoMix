package automix

import com.sun.jna.Function
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.NativeLibrary
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.attribute.BasicFileAttributes
import java.time.Instant

internal typealias GeminiKeySource = (tried: Set<Int>) -> GeminiRequestKey

internal data class GeminiKeyEntry(val value: String, val note: String = "") {
    override fun toString() = "GeminiKeyEntry(••••)"
}

// Capture the slot at selection time. Concurrent requests can advance the cursor before a failure.
internal class GeminiRequestKey(
    val value: String,
    val number: Int? = null,
    note: String = "",
    val pauseUntil: ((Instant) -> Unit)? = null
) {
    val label = when {
        number == null -> "临时密钥"
        note.isBlank() -> "密钥$number"
        else -> "密钥$number（$note）"
    }
}

/** Windows DPAPI, scoped to the current user. Only protected bytes reach disk. */
internal class GeminiKeyStore(private val file: Path) {
    private var revision = 0L
    private var nextIndex = 0
    private val pausedTransitions = mutableMapOf<Int, Instant>()

    @Synchronized fun exists(): Boolean {
        val attributes = try {
            Files.readAttributes(file, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        } catch (_: NoSuchFileException) {
            return false
        }
        if (!attributes.isRegularFile) throw IOException("Gemini 密钥文件路径无效。")
        return true
    }

    @Synchronized fun readKeys(): List<GeminiKeyEntry> {
        if (!exists()) return emptyList()
        val encrypted = try {
            Files.newInputStream(file, NOFOLLOW_LINKS).use { it.readNBytes(MAX_BLOB_BYTES + 1) }
        } catch (_: NoSuchFileException) {
            return emptyList()
        }
        if (encrypted.size !in 1..MAX_BLOB_BYTES) throw IOException("Gemini 密钥文件大小异常。")
        val plain = dpapi(encrypted, protect = false)
        try {
            // Older files contain one printable ASCII key per line. Neither field permits tabs.
            val keys = String(plain, Charsets.UTF_8).split('\n').map { line ->
                GeminiKeyEntry(line.substringBefore('\t'), line.substringAfter('\t', ""))
            }
            if (!validEntries(keys)) {
                throw IOException("Gemini 密钥内容无效。")
            }
            return keys
        } finally {
            plain.fill(0)
        }
    }

    // A batch may span several requests. All batches share the same cursor, including
    // embedding and transition jobs that can run concurrently on different threads.
    @Synchronized fun forRequests(automaticTransition: Boolean = false): GeminiKeySource? {
        val keys = readKeys()
        if (keys.isEmpty()) return null
        val version = revision
        return { tried ->
            synchronized(this) {
                if (version != revision) throw GeminiFailure("Gemini 密钥已修改，请重新开始任务。")
                val now = Instant.now()
                for (offset in keys.indices) {
                    val index = (nextIndex + offset) % keys.size
                    if (index + 1 in tried) continue
                    if (automaticTransition && pausedTransitions[index]?.isAfter(now) == true) continue
                    nextIndex = (index + 1) % keys.size
                    val key = keys[index]
                    val pause = if (automaticTransition) {
                        { until: Instant -> pauseTransition(version, index, until) }
                    } else null
                    return@synchronized GeminiRequestKey(key.value, index + 1, key.note, pause)
                }
                throw GeminiFailure("Gemini 密钥均受限，请稍后再试。", rateLimited = true)
            }
        }
    }

    @Synchronized private fun pauseTransition(version: Long, index: Int, until: Instant) {
        // An old response must never pause a replacement key in the same slot.
        if (version != revision) return
        val current = pausedTransitions[index]
        if (current == null || until > current) pausedTransitions[index] = until
    }

    @Synchronized fun save(keys: List<GeminiKeyEntry>) {
        require(validEntries(keys)) { "请检查 Gemini 密钥和备注。" }
        val plain = keys.joinToString("\n") {
            if (it.note.isEmpty()) it.value else it.value + "\t" + it.note
        }.toByteArray(Charsets.UTF_8)
        val encrypted = try {
            require(plain.size <= MAX_BLOB_BYTES) { "密钥列表过长。" }
            dpapi(plain, protect = true)
        } finally {
            plain.fill(0)
        }
        val directory = Files.createDirectories(file.toAbsolutePath().parent)
        val temp = Files.createTempFile(directory, "gemini-key-", ".tmp")
        try {
            Files.write(temp, encrypted)
            Files.move(temp, file, ATOMIC_MOVE, REPLACE_EXISTING)
            resetRotation()
        } catch (failure: Exception) {
            try {
                Files.deleteIfExists(temp)
            } catch (cleanup: IOException) {
                failure.addSuppressed(cleanup)
            }
            throw failure
        }
    }

    @Synchronized fun clear() {
        if (exists()) Files.deleteIfExists(file)
        resetRotation()
    }

    private fun resetRotation() {
        nextIndex = 0
        pausedTransitions.clear()
        revision++
    }

    private fun dpapi(bytes: ByteArray, protect: Boolean): ByteArray = try {
        transform(bytes, protect)
    } catch (failure: LinkageError) {
        throw IOException("Windows DPAPI 接口不可用。", failure)
    }

    private fun transform(bytes: ByteArray, protect: Boolean): ByteArray {
        val windows = System.getenv("SystemRoot") ?: throw IOException("找不到 Windows 系统目录。")
        val crypt32 = NativeLibrary.getInstance(Path.of(windows, "System32", "crypt32.dll").toString())
        val name = if (protect) "CryptProtectData" else "CryptUnprotectData"
        val transform = crypt32.getFunction(name, Function.ALT_CONVENTION)
        val free = NativeLibrary.getInstance("kernel32").getFunction("LocalFree", Function.ALT_CONVENTION)
        // DATA_BLOB contains a DWORD byte count followed by a pointer aligned to its native width.
        val stride = Native.POINTER_SIZE.toLong()
        val blobSize = 2 * stride
        // Keep both descriptors and the input bytes in one allocation so every exit wipes them.
        Memory(2 * blobSize + bytes.size).use { buffer ->
            try {
                buffer.clear()
                val input = buffer.share(0, blobSize)
                val output = buffer.share(blobSize, blobSize)
                val data = buffer.share(2 * blobSize)
                data.write(0, bytes, 0, bytes.size)
                input.setInt(0, bytes.size)
                input.setPointer(stride, data)
                val args = arrayOf(input, null, null, null, null, CRYPTPROTECT_UI_FORBIDDEN, output)
                if (transform.invokeInt(args) == 0) {
                    val error = Native.getLastError()
                    throw IOException("Windows $name 失败（错误码 $error）。")
                }
                val size = output.getInt(0)
                val result = output.getPointer(stride) ?: throw IOException("Windows DPAPI 返回空数据。")
                try {
                    if (size !in 1..MAX_BLOB_BYTES) throw IOException("Windows DPAPI 返回数据大小异常。")
                    return result.getByteArray(0, size)
                } finally {
                    try {
                        if (size > 0) result.clear(size.toLong())
                    } finally {
                        free.invokePointer(arrayOf(result))
                    }
                }
            } finally {
                buffer.clear()
            }
        }
    }

    companion object {
        private const val MAX_KEY_BYTES = 4096
        private const val MAX_BLOB_BYTES = 65536
        private const val CRYPTPROTECT_UI_FORBIDDEN = 1

        private fun validEntries(keys: List<GeminiKeyEntry>): Boolean {
            val values = keys.map { it.value }.toSet()
            if (values.isEmpty() || values.size != keys.size || !values.all(::validKey)) return false
            return keys.all { key ->
                validNote(key.note) && (key.note.isEmpty() || values.none { it in key.note })
            }
        }

        private val keyLikeText = Regex("""(?:AIza|AQ\.)[A-Za-z0-9_-]{12,}""")

        fun validNote(note: String): Boolean = note.length <= 32 &&
            note.none { it.isISOControl() || it == '\u2028' || it == '\u2029' } &&
            !keyLikeText.containsMatchIn(note)

        fun validKey(value: String): Boolean =
            value.length in 1..MAX_KEY_BYTES && value.all { it.code in 33..126 }
    }
}

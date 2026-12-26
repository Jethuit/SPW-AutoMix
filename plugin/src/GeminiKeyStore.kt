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

/** Windows DPAPI, scoped to the current user. Only protected bytes reach disk. */
internal class GeminiKeyStore(private val file: Path) {
    @Synchronized fun exists(): Boolean {
        val attributes = try {
            Files.readAttributes(file, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        } catch (_: NoSuchFileException) {
            return false
        }
        if (!attributes.isRegularFile) throw IOException("Gemini 密钥文件路径无效。")
        return true
    }

    @Synchronized fun read(): String? {
        if (!exists()) return null
        val encrypted = try {
            Files.newInputStream(file, NOFOLLOW_LINKS).use { it.readNBytes(MAX_BLOB_BYTES + 1) }
        } catch (_: NoSuchFileException) {
            return null
        }
        if (encrypted.size !in 1..MAX_BLOB_BYTES) throw IOException("Gemini 密钥文件大小异常。")
        val plain = dpapi(encrypted, protect = false)
        try {
            if (plain.any { it.toInt() !in 33..126 }) throw IOException("Gemini 密钥内容无效。")
            return String(plain, Charsets.US_ASCII)
        } finally {
            plain.fill(0)
        }
    }

    @Synchronized fun save(key: String) {
        require(key.length in 1..MAX_KEY_BYTES && key.all { it.code in 33..126 }) { "请检查 Gemini 密钥。" }
        val plain = key.toByteArray(Charsets.US_ASCII)
        val encrypted = try {
            dpapi(plain, protect = true)
        } finally {
            plain.fill(0)
        }
        val directory = Files.createDirectories(file.toAbsolutePath().parent)
        val temp = Files.createTempFile(directory, "gemini-key-", ".tmp")
        try {
            Files.write(temp, encrypted)
            Files.move(temp, file, ATOMIC_MOVE, REPLACE_EXISTING)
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
                    val limit = if (protect) MAX_BLOB_BYTES else MAX_KEY_BYTES
                    if (size !in 1..limit) throw IOException("Windows DPAPI 返回数据大小异常。")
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

    private companion object {
        const val MAX_KEY_BYTES = 4096
        const val MAX_BLOB_BYTES = 65536
        const val CRYPTPROTECT_UI_FORBIDDEN = 1
    }
}

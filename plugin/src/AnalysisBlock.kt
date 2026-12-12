package automix

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import java.util.zip.InflaterInputStream

/** Independent, bounded blocks. The analysis algorithm version is separate from the storage format. */
internal enum class AnalysisBlock(private val tag: Int, val maxBytes: Int) {
    AUDIO(1, 512 * 1024),
    BEATS(2, 1024 * 1024),
    WAVE(3, 2 * 1024 * 1024),
    MIX(4, 2 * 1024 * 1024);

    fun pack(data: ByteArray): ByteArray {
        require(data.size <= maxBytes)
        val compressed = if (data.size >= 512) deflate(data) else null
        val useCompression = compressed != null && compressed.size < data.size
        val payload = if (useCompression) checkNotNull(compressed) else data
        return ByteBuffer.allocate(HEADER + payload.size)
            .putInt(MAGIC).put(tag.toByte()).put(if (useCompression) 1.toByte() else 0.toByte())
            .putInt(data.size).putInt(checksum(data)).put(payload).array()
    }

    private fun deflate(data: ByteArray): ByteArray {
        // Adjacent samples in a band vary less than their absolute magnitudes.
        val input = if (this == WAVE) {
            ByteArray(data.size) { i ->
                if (i == 0) data[0] else (data[i] - data[i - 1]).toByte()
            }
        } else data
        val buffer = ByteArrayOutputStream()
        val deflater = Deflater(Deflater.BEST_SPEED)
        try {
            DeflaterOutputStream(buffer, deflater, 8192).use { it.write(input) }
        } finally {
            deflater.end()
        }
        return buffer.toByteArray()
    }

    fun unpack(block: ByteArray): ByteArray? {
        if (block.size !in HEADER..(maxBytes + HEADER)) return null
        val header = ByteBuffer.wrap(block)
        if (header.int != MAGIC || header.get().toInt() != tag) return null
        val format = header.get().toInt()
        val length = header.int
        if (length !in 0..maxBytes) return null
        val crc = header.int
        val data = when (format) {
            0 -> block.copyOfRange(HEADER, block.size)
            1 -> {
                val bytes = try {
                    InflaterInputStream(block.inputStream(HEADER, block.size - HEADER)).use { it.readNBytes(length + 1) }
                } catch (_: IOException) {
                    return null
                }
                if (this == WAVE) {
                    for (i in 1 until bytes.size) bytes[i] = (bytes[i] + bytes[i - 1]).toByte()
                }
                bytes
            }
            else -> return null
        }
        return data.takeIf { it.size == length && checksum(it) == crc }
    }

    private fun checksum(bytes: ByteArray) = CRC32().apply { update(bytes) }.value.toInt()

    private companion object {
        const val MAGIC = 0x414D5801 // AMX, binary format 1
        const val HEADER = 14
    }
}

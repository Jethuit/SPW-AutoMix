package automix

import de.sciss.jump3r.lowlevel.LameEncoder
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.sound.sampled.AudioFormat
import kotlin.math.roundToInt

internal object EmbeddingAudio {
    const val CACHE_ID = "gemini-embedding-2:mp3-48k-stereo-cbr128-v1"
    private const val RATE = 48_000
    private const val CHANNELS = 2
    private val pcm = AudioFormat(RATE.toFloat(), 16, CHANNELS, true, false)
    private val mp3 = AudioFormat(
        LameEncoder.MPEG1L3, RATE.toFloat(), -1, CHANNELS, -1, -1f, false,
        mapOf(
            LameEncoder.P_BITRATE to 128,
            LameEncoder.P_VBR to false,
            LameEncoder.P_CHMODE to "jointstereo",
            LameEncoder.P_QUALITY to LameEncoder.QUALITY_HIGHEST
        )
    )

    fun encode(path: String, start: Double, end: Double): ByteArray {
        val samples = readGeminiClip(path, start, end, RATE, CHANNELS)
        try {
            val encoder = LameEncoder(pcm, mp3)
            try {
                val input = ByteBuffer.allocate(encoder.getPCMBufferSize()).order(ByteOrder.LITTLE_ENDIAN)
                val buffer = ByteArray(encoder.getMP3BufferSize())
                val output = ByteArrayOutputStream()
                var index = 0
                while (index < samples.size) {
                    checkDspInterrupted()
                    input.clear()
                    while (input.hasRemaining() && index < samples.size) {
                        val sample = samples[index++].coerceIn(-1f, 1f)
                        input.putShort((sample * 32767).roundToInt().toShort())
                    }
                    val count = encoder.encodeBuffer(input.array(), 0, input.position(), buffer)
                    output.write(buffer, 0, count)
                }
                val finalBytes = encoder.encodeFinish(buffer)
                check(finalBytes >= 0)
                output.write(buffer, 0, finalBytes)
                check(output.size() > 0)
                return output.toByteArray()
            } finally {
                encoder.close()
            }
        } catch (e: RuntimeException) {
            throw GeminiFailure("建库片段 MP3 编码失败，已停止上传。")
        }
    }
}

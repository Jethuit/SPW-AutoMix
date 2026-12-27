package automix

import com.sun.jna.Callback
import com.sun.jna.NativeLibrary
import com.sun.jna.Pointer
import java.io.ByteArrayOutputStream
import java.lang.ref.Reference
import java.util.Base64
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal fun readGeminiClip(path: String, start: Double, end: Double, rate: Int, channels: Int): FloatArray {
    val frames = ((end - start) * rate).roundToInt()
    require(frames in 1..28 * rate)
    val samples = DspPcm.read(path, rate, channels, (start * rate).roundToLong(), frames)
    if (samples.isEmpty() || samples.size / channels < frames - rate / 10) {
        throw GeminiFailure("音频切片不完整，请重新分析。")
    }
    return samples
}

/** Decisions consumes Ogg Opus. Embedding uses its own MP3 encoder. */
internal object DecisionAudio {
    const val RATE = 48_000
    const val CACHE_ID = "${GeminiClient.MODEL}:opus-48k-stereo-cbr64-v1"
    private const val CHANNELS = 2
    private const val OPTIONS = "--bitrate 64 --hard-cbr --framesize 20 --comp 10"
    private const val DECODE_FLOAT = 0x200000 or 0x100

    fun input(path: String, start: Double, end: Double): JsonObject {
        // Reading the slice first also initializes BASS on the worker's current device.
        val samples = readGeminiClip(path, start, end, RATE, CHANNELS)
        val bytes = encoder.encode(samples)
        checkDspInterrupted()
        return buildJsonObject {
            put("type", "audio")
            put("mime_type", "audio/opus")
            put("data", Base64.getEncoder().encodeToString(bytes))
        }
    }

    private val encoder by lazy {
        try {
            Encoder()
        } catch (e: LinkageError) {
            throw GeminiFailure("无法加载 SPW 的 Opus 编码器，请检查播放器版本。")
        } catch (e: Exception) {
            throw GeminiFailure("找不到 SPW 的 bassenc.dll 或 bassenc_opus.dll，请检查播放器安装。")
        }
    }

    fun interface EncodeProc : Callback {
        fun invoke(encoder: Int, channel: Int, buffer: Pointer, length: Int, user: Pointer?)
    }

    private class Encoder {
        private fun library(name: String) =
            NativeLibrary.getInstance(DspPcm.resources.resolve(name).toRealPath().toString())

        private val bass = library("bass.dll")
        private val bassEnc = library("bassenc.dll")
        private val opus = library("bassenc_opus.dll")
        private val create = bass.getFunction("BASS_StreamCreate")
        private val free = bass.getFunction("BASS_StreamFree")
        private val error = bass.getFunction("BASS_ErrorGetCode")
        private val start = opus.getFunction("BASS_Encode_OPUS_Start")
        private val write = bassEnc.getFunction("BASS_Encode_Write")
        private val stop = bassEnc.getFunction("BASS_Encode_Stop")

        private fun fail(): Nothing =
            throw GeminiFailure("Opus 音频编码失败（BASS ${error.invokeInt(emptyArray())}）。")

        fun encode(samples: FloatArray): ByteArray {
            checkDspInterrupted()
            val output = ByteArrayOutputStream()
            val callback = EncodeProc { _, _, buffer, length, _ ->
                output.write(buffer.getByteArray(0, length))
            }
            // A decode-only dummy stream supplies the PCM format without touching playback.
            val stream = create.invokeInt(arrayOf(RATE, CHANNELS, DECODE_FLOAT, null, null))
            if (stream == 0) fail()
            try {
                val handle = start.invokeInt(arrayOf(stream, OPTIONS, 0, callback, null))
                if (handle == 0) fail()
                try {
                    // No encoder queue: Stop flushes the final Ogg page synchronously.
                    if (write.invokeInt(arrayOf(handle, samples, samples.size * Float.SIZE_BYTES)) == 0) fail()
                } finally {
                    if (stop.invokeInt(arrayOf(handle)) == 0) fail()
                }
            } finally {
                free.invokeInt(arrayOf(stream))
                Reference.reachabilityFence(callback)
            }
            if (output.size() == 0) throw GeminiFailure("Opus 编码没有输出音频。")
            return output.toByteArray()
        }
    }
}

package automix

import com.sun.jna.Function
import com.sun.jna.Memory
import com.sun.jna.NativeLibrary
import com.sun.jna.WString
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

internal class AudioRuntimeException(message: String, cause: Throwable? = null) : IOException(message, cause)

internal object DspPcm {
    const val TRACK_LIMIT_SECONDS = 15 * 60
    private const val MAX_SAMPLES = TRACK_LIMIT_SECONDS * 22_050
    private const val BLOCK_BYTES = 64 * 1024L
    private const val DECODE_FLOAT = 0x200000 or 0x100
    private const val UNICODE = Int.MIN_VALUE
    private const val PRESCAN = 0x20000
    private const val NO_DEVICE = 0x20000
    private const val MIXER_END = 0x10000
    private const val MIXER_DOWNMIX = 0x400000
    private const val MIXER_NO_RAMP = 0x800000
    private const val SRC_QUALITY = 8
    private const val ERROR_POSITION = 7
    private const val ERROR_INIT = 8
    private const val ERROR_ALREADY = 14
    private const val ERROR_ENDED = 45

    private val decoder by lazy {
        try {
            val loader = DspPcm::class.java.classLoader
            val resources = System.getProperty("compose.application.resources.dir")?.let(Path::of)
                ?: HostSymbols.source(loader).resolveSibling("resources")
            BassDecoder(resources)
        } catch (e: LinkageError) {
            throw AudioRuntimeException("无法加载 SPW 的 BASS 解码库", e)
        } catch (e: Exception) {
            throw AudioRuntimeException("无法定位 SPW 的 BASS 解码库", e)
        }
    }

    fun read(path: String, rate: Int, channels: Int, startFrame: Long = 0, frames: Int? = null): FloatArray {
        require(rate > 0 && channels in 1..2 && startFrame >= 0 && (frames == null || frames >= 0))
        val limit = minOf(rate.toLong() * TRACK_LIMIT_SECONDS, (MAX_SAMPLES / channels).toLong()).toInt()
        require(frames == null || frames <= MAX_SAMPLES / channels) { "PCM 解码范围超出内存上限" }
        if (frames == 0) return FloatArray(0)
        checkDspInterrupted()
        return decoder.read(path, rate, channels, startFrame, frames, limit)
    }

    private class BassDecoder(resources: Path) {
        private val bass = NativeLibrary.getInstance(resources.resolve("bass.dll").toRealPath().toString())
        private val mixer = NativeLibrary.getInstance(resources.resolve("bassmix.dll").toRealPath().toString())
        private val error = bass.getFunction("BASS_ErrorGetCode")
        private val init = bass.getFunction("BASS_Init")
        private val setDevice = bass.getFunction("BASS_SetDevice")
        private val create = bass.getFunction("BASS_StreamCreateFile")
        private val free = bass.getFunction("BASS_StreamFree")
        private val info = bass.getFunction("BASS_ChannelGetInfo")
        private val length = bass.getFunction("BASS_ChannelGetLength")
        private val seek = bass.getFunction("BASS_ChannelSetPosition")
        private val detach = bass.getFunction("BASS_ChannelSetDevice")
        private val attribute = bass.getFunction("BASS_ChannelSetAttribute")
        private val data = bass.getFunction("BASS_ChannelGetData")
        private val createMixer = mixer.getFunction("BASS_Mixer_StreamCreate")
        private val addChannel = mixer.getFunction("BASS_Mixer_StreamAddChannel")

        init {
            // Register the same add-ons when the editor opens before Pisces initializes playback.
            val load = bass.getFunction("BASS_PluginLoad")
            for (name in listOf("bassflac", "bassalac", "bassape", "bassdsd", "bassopus", "bass_dts")) {
                val file = resources.resolve("$name.dll")
                if (Files.isRegularFile(file)) load.int(WString(file.toAbsolutePath().toString()), UNICODE)
            }
        }

        fun read(path: String, rate: Int, channels: Int, startFrame: Long, frames: Int?, limit: Int): FloatArray {
            val flags = DECODE_FLOAT or UNICODE or (if (startFrame > 0) PRESCAN else 0)
            var source = create.int(0, WString(path), 0L, 0L, flags)
            if (source == 0 && error.int() == ERROR_INIT) {
                // Standalone analysis and SPW before first playback need only BASS's no-sound device.
                if (init.int(0, 48_000, 0, null, null) == 0 && error.int() != ERROR_ALREADY ||
                    setDevice.int(0) == 0) {
                    throw AudioRuntimeException("SPW BASS 无声解码设备初始化失败（${error.int()}）")
                }
                source = create.int(0, WString(path), 0L, 0L, flags)
            }
            if (source == 0) fail("打开音频")

            var output = source
            try {
                val (sourceRate, sourceChannels) = Memory(40).use { channelInfo ->
                    if (info.int(source, channelInfo) == 0) fail("读取音频格式")
                    channelInfo.getInt(0) to channelInfo.getInt(4)
                }
                if (sourceRate <= 0 || sourceChannels <= 0) throw IOException("BASS 返回无效音频格式")
                val sourceFrameBytes = sourceChannels.toLong() * Float.SIZE_BYTES
                val sourceFrames = (length.invokeLong(arrayOf(source, 0)) / sourceFrameBytes).takeIf { it > 0 }
                val resample = sourceRate != rate || sourceChannels != channels
                val seekFrame = if (resample && sourceRate != rate) {
                    // Start on a shared sample boundary and leave enough input for the sinc filter.
                    val alignment = rate / gcd(sourceRate, rate)
                    (startFrame - rate / 20).coerceAtLeast(0) / alignment * alignment
                } else startFrame
                val sourceStart = Math.multiplyExact(seekFrame, sourceRate.toLong()) / rate
                if (sourceStart > 0 && seek.int(source, Math.multiplyExact(sourceStart, sourceFrameBytes), 0) == 0) {
                    if (error.int() == ERROR_POSITION && sourceFrames != null && sourceStart >= sourceFrames) return FloatArray(0)
                    fail("定位音频")
                }

                if (resample) {
                    val handle = createMixer.int(rate, channels, DECODE_FLOAT or MIXER_END)
                    if (handle == 0) fail("创建解码混音流")
                    output = handle
                    if (sourceRate != rate && attribute.int(source, SRC_QUALITY, 4f) == 0) fail("设置音频重采样")
                    if (addChannel.int(output, source, MIXER_DOWNMIX or MIXER_NO_RAMP) == 0) fail("连接解码流")
                }
                // Detach only AutoMix-owned decode channels from device resets and output changes.
                if (detach.int(source, NO_DEVICE) == 0) fail("分离音频解码流")
                if (output != source && detach.int(output, NO_DEVICE) == 0) fail("分离解码混音流")

                val estimate = sourceFrames?.let { (it.toDouble() * rate / sourceRate - startFrame).toLong() }
                return pull(output, channels, startFrame - seekFrame, frames, limit, estimate)
            } finally {
                if (output != source) free.int(output)
                free.int(source)
            }
        }

        private fun pull(
            handle: Int, channels: Int, skipFrames: Long, frames: Int?, trackLimit: Int, estimate: Long?
        ): FloatArray {
            val limit = frames ?: trackLimit
            val frameBytes = channels * Float.SIZE_BYTES
            val blockFrames = (BLOCK_BYTES / frameBytes).toInt()
            Memory(BLOCK_BYTES).use { buffer ->
                fun readBlock(wanted: Int): Int {
                    checkDspInterrupted()
                    val bytes = data.int(handle, buffer, wanted * frameBytes)
                    if (bytes < 0) {
                        if (error.int() == ERROR_ENDED) return 0
                        fail("读取 PCM")
                    }
                    if (bytes % frameBytes != 0 || bytes > wanted * frameBytes) throw IOException("BASS 返回无效 PCM 帧")
                    return bytes / frameBytes
                }

                var skip = skipFrames
                while (skip > 0) {
                    val count = readBlock(minOf(skip, blockFrames.toLong()).toInt())
                    if (count == 0) return FloatArray(0)
                    skip -= count
                }

                val firstSize = frames ?: (estimate ?: blockFrames.toLong()).coerceIn(0, limit.toLong()).toInt()
                val first = FloatArray(firstSize * channels)
                var count = 0
                while (count < firstSize) {
                    val actual = readBlock(minOf(blockFrames, firstSize - count))
                    if (actual == 0) return first.copyOf(count * channels)
                    buffer.read(0, first, count * channels, actual * channels)
                    count += actual
                }
                if (frames != null) return first

                // BASS may estimate compressed lengths. Keep extra blocks only when the estimate was short.
                val extra = mutableListOf<FloatArray>()
                while (count < limit) {
                    val actual = readBlock(minOf(blockFrames, limit - count))
                    if (actual == 0) break
                    extra += buffer.getFloatArray(0, actual * channels)
                    count += actual
                }
                if (count == limit && readBlock(1) != 0) {
                    throw IOException("音频超过完整分析上限（${TRACK_LIMIT_SECONDS / 60} 分钟）")
                }
                if (extra.isEmpty()) return first
                val result = first.copyOf(count * channels)
                var offset = first.size
                for (block in extra) {
                    block.copyInto(result, offset)
                    offset += block.size
                }
                return result
            }
        }

        private fun fail(operation: String): Nothing = throw IOException("BASS $operation 失败（${error.int()}）")
        private fun Function.int(vararg args: Any?) = invokeInt(args)
        private tailrec fun gcd(a: Int, b: Int): Int = if (b == 0) a else gcd(b, a % b)
    }
}

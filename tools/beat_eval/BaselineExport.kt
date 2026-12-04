package automix

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale

/**
 * Standalone CLI runner executing AutoMix's exact production DspAnalysis / DspTempo code
 * on a 22,050 Hz mono f32le PCM file or on audio decoded by the SPW BASS libraries.
 *
 * Usage:
 *   BaselineExportKt --pcm <path.f32le> [--out <result.json>]
 *   BaselineExportKt --audio <path> [--out <result.json> | --emit-pcm | --decode-only]
 */
fun main(args: Array<String>) {
    var pcmPath: String? = null
    var audioPath: String? = null
    var emitPcm = false
    var decodeOnly = false
    var outPath: String? = null
    var i = 0
    while (i < args.size) {
        when (args[i]) {
            "--pcm" -> pcmPath = args[++i]
            "--audio" -> audioPath = args[++i]
            "--emit-pcm" -> emitPcm = true
            "--decode-only" -> decodeOnly = true
            "--out" -> outPath = args[++i]
            else -> error("Unknown argument: ${args[i]}")
        }
        i++
    }

    val decodeStart = System.nanoTime()
    val samples: FloatArray = when {
        pcmPath != null -> {
            val bytes = Files.readAllBytes(Path.of(pcmPath))
            require(bytes.size % Float.SIZE_BYTES == 0) { "Invalid f32le PCM size: ${bytes.size}" }
            val count = bytes.size / Float.SIZE_BYTES
            val out = FloatArray(count)
            ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(out)
            out
        }
        audioPath != null -> DspPcm.read(audioPath, DspLogMel.SAMPLE_RATE, 1)
        else -> error("Provide --pcm <file> or --audio <file>")
    }
    val decodeMs = (System.nanoTime() - decodeStart) / 1_000_000.0

    if (emitPcm || decodeOnly) {
        val buffer = ByteBuffer.allocate(64 * 1024).order(ByteOrder.LITTLE_ENDIAN)
        for (sample in samples) {
            if (!buffer.hasRemaining()) {
                System.out.write(buffer.array(), 0, buffer.position())
                buffer.clear()
            }
            buffer.putFloat(sample)
        }
        System.out.write(buffer.array(), 0, buffer.position())
        System.out.flush()
        if (decodeOnly) return
    }

    val analyzeStart = System.nanoTime()
    val profile = DspAnalysis.profile(samples)
    val analyzeMs = (System.nanoTime() - analyzeStart) / 1_000_000.0

    val json = buildString {
        append("{\n")
        append(String.format(Locale.ROOT, "  \"samples\": %d,\n", samples.size))
        append(String.format(Locale.ROOT, "  \"duration\": %.4f,\n", profile.duration))
        append(String.format(Locale.ROOT, "  \"bpm\": %.3f,\n", profile.bpm))
        append(String.format(Locale.ROOT, "  \"bpmConfidence\": %.4f,\n", profile.bpmConfidence))
        append("  \"keyName\": ").append(profile.keyName?.let { "\"${escapeJson(it)}\"" } ?: "null").append(",\n")
        append("  \"camelot\": ").append(profile.camelot?.let { "\"${escapeJson(it)}\"" } ?: "null").append(",\n")
        append(String.format(Locale.ROOT, "  \"lufs\": %.3f,\n", profile.lufs))
        append(String.format(Locale.ROOT, "  \"decodeMs\": %.2f,\n", decodeMs))
        append(String.format(Locale.ROOT, "  \"analyzeMs\": %.2f,\n", analyzeMs))
        append("  \"beats\": [").append(profile.beats.joinToString(", ") { String.format(Locale.ROOT, "%.4f", it) }).append("],\n")
        append("  \"downbeats\": [").append(profile.downbeats.joinToString(", ") { String.format(Locale.ROOT, "%.4f", it) }).append("]\n")
        append("}\n")
    }

    if (emitPcm) {
        System.err.print("AUTOMIX_BASELINE $json")
    } else if (outPath != null) {
        val target = File(outPath)
        target.parentFile?.mkdirs()
        target.writeText(json, Charsets.UTF_8)
    } else {
        print(json)
    }
}

private fun escapeJson(s: String): String = buildString {
    for (c in s) {
        when (c) {
            '\\' -> append("\\\\")
            '"' -> append("\\\"")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> append(c)
        }
    }
}

package automix

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayInputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import java.net.URLStreamHandler
import java.nio.file.Files
import java.nio.file.Path
import javax.sound.sampled.AudioFileFormat
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioInputStream
import javax.sound.sampled.AudioSystem

// Run in a dedicated JVM. No HTTPS connection can leave this process.
private class EmbeddingResponses : URLStreamHandler() {
    var requests = 0
    var status = 200
    lateinit var onResponse: () -> Unit

    override fun openConnection(url: URL, proxy: Proxy) = openConnection(url)
    override fun openConnection(url: URL) = object : HttpURLConnection(url) {
        override fun connect() = Unit
        override fun disconnect() = Unit
        override fun usingProxy() = false
        override fun getOutputStream(): OutputStream = OutputStream.nullOutputStream()
        override fun getResponseCode(): Int {
            requests++
            onResponse()
            return status
        }
        override fun getInputStream(): ByteArrayInputStream {
            val values = List(EmbeddingIndex.DIMENSIONS) { if (it == 0) 1 else 0 }
            return """{"embedding":{"values":$values}}""".byteInputStream()
        }
    }
}

fun main(args: Array<String>) = runBlocking {
    val responses = EmbeddingResponses()
    URL.setURLStreamHandlerFactory { if (it == "https") responses else null }
    val root = Files.createTempDirectory(Path.of(args.single()), "embedding-response-")
    val path = root.resolve("silence.wav")
    val format = AudioFormat(48000f, 16, 2, true, false)
    AudioInputStream(ByteArray(96000 * 4).inputStream(), format, 96000L).use {
        AudioSystem.write(it, AudioFileFormat.Type.WAVE, path.toFile())
    }
    val source = DspTrackCache(root).use { it.source(path.toString()) }
    val cancelled = Worker(Files.createDirectories(root.resolve("before-upload")))
    try {
        val clips = listOf(EmbeddingIndex.Clip(source, 0, 1000))
        val failure = runCatching {
            cancelled.indexClips(0, clips, "fixture", SongSettings(1), {
                if (cancelled.usageRevision.value > 0) throw CancellationException("queue advanced before upload")
            }) {}
        }.exceptionOrNull()
        check(failure is CancellationException)
        check(responses.requests == 0 && cancelled.embeddingUsage() == 0)
        println("PASS automatic analysis cancelled before upload returns its reservation")
    } finally {
        cancelled.stop()
    }
    for (status in listOf(429, 200)) {
        val cache = Files.createDirectories(root.resolve(status.toString()))
        val worker = Worker(cache)
        val clips = listOf(EmbeddingIndex.Clip(source, 0, 1000), EmbeddingIndex.Clip(source, 1000, 2000))
        val before = responses.requests
        responses.status = status
        var paused = false
        try {
            launch {
                val window = coroutineContext.job
                responses.onResponse = { window.cancel() }
                try {
                    worker.indexClips(0, clips, "fixture", SongSettings(10), {
                        if (!window.isActive) throw CancellationException("queue advanced")
                    }) {}
                } catch (failure: Worker.EmbeddingRequestFailure) {
                    check(failure.failure.rateLimited)
                    paused = true
                }
            }.join()
            check(responses.requests == before + 1 && worker.embeddingUsage() == 1)
            check(paused == (status == 429))
            var cached = false
            GeminiCache(cache.resolve("gemini.sqlite3")).readBinary(
                GeminiCache.Store.Vector, clips.map { it.id }
            ) { id, data ->
                check(id == clips.first().id && EmbeddingIndex.unpack(data) != null)
                cached = true
            }
            check(cached == (status == 200))
            println("PASS queue change during embedding HTTP $status, no subsequent upload")
        } finally {
            worker.stop()
        }
    }
}

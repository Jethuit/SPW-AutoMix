@file:OptIn(com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class)

package automix

import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint.MediaItem
import kotlinx.serialization.json.*
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import kotlin.math.sqrt

/** A snapshot of the files approved for an explicit indexing run. No API key or PCM is retained. */
internal class EmbeddingIndex private constructor(
    val songs: List<Song>, val skipped: Int, val revision: Int
) {
    class Clip(val source: DspTrackCache.Source, val startMs: Long, val endMs: Long) {
        val id = source.key("${EmbeddingAudio.CACHE_ID}:$DIMENSIONS:$startMs:$endMs")
        @Volatile var vector: FloatArray? = null

        fun request(): ByteArray {
            val mp3 = EmbeddingAudio.encode(source.path.toString(), startMs / 1000.0, endMs / 1000.0)
            return buildJsonObject {
                put("outputDimensionality", DIMENSIONS)
                putJsonObject("content") {
                    putJsonArray("parts") {
                        addJsonObject {
                            putJsonObject("inline_data") {
                                put("mime_type", "audio/mpeg")
                                put("data", Base64.getEncoder().encodeToString(mp3))
                            }
                        }
                    }
                }
            }.toString().toByteArray()
        }
    }

    class Song(val item: MediaItem, val head: Clip, val tail: Clip) {
        val ready get() = head.vector != null && tail.vector != null
    }
    data class Match(val a: MediaItem, val b: MediaItem, val similarity: Double)

    fun pending(limit: Int): List<Clip> = songs.asSequence().filterNot { it.ready }.take(limit)
        .flatMap { sequenceOf(it.head, it.tail) }.filter { it.vector == null }.distinctBy { it.id }.toList()

    /** Rank tail → head. For discovery keep the best successor for each source before sorting. */
    fun rank(all: Boolean, size: Int, limit: Int = 12): List<Match> {
        require(size in sizes)
        val heads = songs.mapNotNull { song ->
            if (!song.ready) return@mapNotNull null
            val vector = song.head.vector ?: return@mapNotNull null
            val head = normalized(vector, size) ?: return@mapNotNull null
            song to head
        }
        val matches = mutableListOf<Match>()
        for (a in if (all) songs else songs.take(1)) {
            checkDspInterrupted()
            if (!a.ready) continue
            val tail = a.tail.vector?.let { normalized(it, size) } ?: continue
            var best: Match? = null
            for ((b, head) in heads) {
                if (a.item.id == b.item.id || a.head.source == b.head.source) continue
                val score = cosine(tail, head)
                if (!all) matches.add(Match(a.item, b.item, score))
                else if (best == null || score > best.similarity) best = Match(a.item, b.item, score)
            }
            if (best != null) matches.add(best)
        }
        return matches.sortedByDescending { it.similarity }.take(limit)
    }

    companion object {
        const val DIMENSIONS = 3072
        val sizes = listOf(768, 1536, DIMENSIONS)
        private const val CLIP_MS = 20_000L

        fun load(
            anchor: MediaItem, library: List<MediaItem>, tracks: DspTrackCache,
            cache: GeminiCache, revision: Int
        ): EmbeddingIndex {
            val songs = mutableListOf<Song>()
            val clips = mutableMapOf<String, Clip>()
            val seen = mutableSetOf<DspTrackCache.Source>()
            var skipped = 0
            for (item in (sequenceOf(anchor) + library.asSequence()).distinctBy { it.id }) {
                checkDspInterrupted()
                val source = try {
                    tracks.source(item.path)
                } catch (_: IOException) {
                    null
                } catch (_: IllegalArgumentException) {
                    null
                }
                if (source == null || item.duration < 1000L) {
                    if (item === anchor) throw GeminiFailure("无法读取起始歌曲或时长。可以手选下一首。")
                    skipped++
                    continue
                }
                if (!seen.add(source)) continue
                // Stay slightly inside the file boundary to tolerate approximate container durations.
                val end = item.duration - minOf(500L, (item.duration - 1000L) / 2)
                val size = minOf(CLIP_MS, end / 2)
                val head = Clip(source, 0, size)
                val tail = Clip(source, end - size, end)
                clips[head.id] = head
                clips[tail.id] = tail
                songs.add(Song(item, head, tail))
            }
            cache.readBinary(GeminiCache.Store.Vector, clips.keys) { id, blob ->
                clips.getValue(id).vector = unpack(blob)
            }
            return EmbeddingIndex(songs, skipped, revision)
        }

        fun normalized(values: FloatArray, size: Int): FloatArray? {
            require(size in 1..values.size)
            if (size == DIMENSIONS && values.size == size) return values
            var power = 0.0
            for (i in 0 until size) power += values[i].toDouble() * values[i]
            if (!power.isFinite() || power <= 0) return null
            val length = sqrt(power)
            return FloatArray(size) { (values[it] / length).toFloat() }
        }

        fun cosine(a: FloatArray, b: FloatArray): Double {
            require(a.size == b.size)
            var sum = 0.0
            for (i in a.indices) sum += a[i].toDouble() * b[i]
            return sum.coerceIn(-1.0, 1.0)
        }

        fun decode(response: JsonObject): FloatArray {
            val values = response.getValue("embedding").jsonObject.getValue("values").jsonArray
            require(values.size == DIMENSIONS)
            val result = FloatArray(DIMENSIONS) { values[it].jsonPrimitive.float }
            val length = sqrt(result.sumOf { it.toDouble() * it })
            require(length.isFinite() && length > 0)
            return FloatArray(DIMENSIONS) { (result[it] / length).toFloat() }
        }

        fun pack(vector: FloatArray): ByteArray {
            require(vector.size == DIMENSIONS)
            val bytes = ByteBuffer.allocate(DIMENSIONS * 4).order(ByteOrder.LITTLE_ENDIAN)
            bytes.asFloatBuffer().put(vector)
            return bytes.array()
        }

        fun unpack(blob: ByteArray): FloatArray? {
            if (blob.size != DIMENSIONS * 4) return null
            val values = FloatArray(DIMENSIONS)
            ByteBuffer.wrap(blob).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(values)
            return values.takeIf { it.sumOf { v -> v.toDouble() * v } in .9999..1.0001 }
        }
    }
}

@file:OptIn(com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class)

package automix

import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint.MediaItem
import kotlinx.serialization.json.*
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import kotlin.math.sqrt

internal enum class RecommendationMode { Combined, Edges }

/** A snapshot of the files approved for an explicit indexing run. No API key or PCM is retained. */
internal class EmbeddingIndex private constructor(
    val songs: List<Song>, val skipped: Int, val revision: Int
) {
    enum class Part(val label: String) {
        Head("开头"), Early("主体前段"), Late("主体后段"), Middle("主体"), Tail("结尾")
    }

    class Clip(val source: DspTrackCache.Source, val startMs: Long, val endMs: Long, val part: Part = Part.Head) {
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

    class Song(val item: MediaItem, val head: Clip, val tail: Clip, val body: List<Clip>) {
        // Finish the two directional clips first so an interrupted batch is still usable.
        val clips = listOf(head, tail) + body
        val ready get() = head.vector != null && tail.vector != null
        val complete get() = ready && body.all { it.vector != null }

        // Each available clip contributes equally, including at reduced dimensions.
        fun styleVector(intro: FloatArray, outro: FloatArray): FloatArray? {
            val sum = FloatArray(intro.size) { intro[it] + outro[it] }
            for (clip in body) {
                val values = clip.vector ?: continue
                val middle = normalized(values, sum.size) ?: continue
                for (i in sum.indices) sum[i] += middle[i]
            }
            val length = sqrt(sum.sumOf { it.toDouble() * it })
            if (length < 1e-6) return null
            for (i in sum.indices) sum[i] = (sum[i] / length).toFloat()
            return sum
        }
    }
    val byPath = songs.associateBy { normPathStr(it.item.path) }
    data class Match(val a: MediaItem, val b: MediaItem, val similarity: Double)

    fun pending(limit: Int): List<Clip> = songs.asSequence().filterNot { it.complete }.take(limit)
        .flatMap { it.clips }.filter { it.vector == null }.distinctBy { it.id }.toList()

    private class RankedSong(val song: Song, size: Int, mode: RecommendationMode) {
        val head = song.head.vector?.let { normalized(it, size) }
        val tail = song.tail.vector?.let { normalized(it, size) }
        val style = if (mode == RecommendationMode.Combined && head != null && tail != null) {
            song.styleVector(head, tail)
        } else null
        var best: Match? = null
    }

    /** For discovery keep the best successor for each source before sorting. */
    fun rank(
        all: Boolean, size: Int = DIMENSIONS, limit: Int = 12, mode: RecommendationMode = RecommendationMode.Edges
    ): List<Match> {
        require(size in sizes)
        if (!all && songs.firstOrNull()?.ready != true) return emptyList()
        val tracks = songs.mapNotNull { song ->
            checkDspInterrupted()
            if (song.ready) RankedSong(song, size, mode) else null
        }
        val matches = mutableListOf<Match>()
        fun consider(a: RankedSong, b: RankedSong, style: Double?) {
            val edge = cosine(a.tail ?: return, b.head ?: return)
            val score = if (style == null) edge else (style + edge) / 2
            if (!all) {
                matches.add(Match(a.song.item, b.song.item, score))
            } else if (score > (a.best?.similarity ?: Double.NEGATIVE_INFINITY)) {
                a.best = Match(a.song.item, b.song.item, score)
            }
        }
        for (i in tracks.indices) {
            checkDspInterrupted()
            val a = tracks[i]
            for (j in i + 1 until tracks.size) {
                val b = tracks[j]
                if (a.song.item.id == b.song.item.id || a.song.head.source == b.song.head.source) continue
                // Style is symmetric. The handoff depends on playback direction.
                val style = if (a.style != null && b.style != null) cosine(a.style, b.style) else null
                consider(a, b, style)
                if (all) consider(b, a, style)
            }
            if (!all) break
            a.best?.let { matches.add(it) }
        }
        return matches.sortedByDescending { it.similarity }.take(limit)
    }

    companion object {
        const val DIMENSIONS = 3072
        val sizes = listOf(768, 1536, DIMENSIONS)
        private const val CLIP_MS = 20_000L
        private const val MIN_BODY_MS = 5_000L

        // Keep the original edge boundaries (and cache IDs). Choose independent windows
        // around 1/3 and 2/3, shortening them to fit either side of the midpoint.
        fun song(item: MediaItem, source: DspTrackCache.Source): Song {
            val end = item.duration - minOf(500L, (item.duration - 1000L) / 2)
            val size = minOf(CLIP_MS, end / 2)
            val head = Clip(source, 0, size, Part.Head)
            val tail = Clip(source, end - size, end, Part.Tail)
            val gap = tail.startMs - head.endMs
            val body = when {
                gap < MIN_BODY_MS -> emptyList()
                gap < 2 * MIN_BODY_MS -> listOf(Clip(source, head.endMs, tail.startMs, Part.Middle))
                else -> {
                    val length = minOf(CLIP_MS, gap / 2)
                    val start = (end / 3 - length / 2).coerceIn(head.endMs, end / 2 - length)
                    listOf(
                        Clip(source, start, start + length, Part.Early),
                        Clip(source, end - start - length, end - start, Part.Late)
                    )
                }
            }
            return Song(item, head, tail, body)
        }

        fun load(
            anchor: MediaItem?, library: List<MediaItem>, tracks: DspTrackCache,
            cache: GeminiCache, revision: Int
        ): EmbeddingIndex {
            val songs = mutableListOf<Song>()
            val clips = mutableMapOf<String, Clip>()
            val seen = mutableSetOf<DspTrackCache.Source>()
            var skipped = 0
            val items = if (anchor == null) library.asSequence() else sequenceOf(anchor) + library.asSequence()
            for (item in items.distinctBy { it.id }) {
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
                val song = song(item, source)
                for (clip in song.clips) clips[clip.id] = clip
                songs.add(song)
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

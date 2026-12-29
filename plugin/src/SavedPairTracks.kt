@file:OptIn(com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class)
package automix

import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint.MediaItem
import kotlinx.serialization.json.*

import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import kotlin.math.abs

internal data class SavedTrack(
    val path: String, val title: String, val artist: String,
    val duration: Long = 0, val fingerprint: String? = null
) {
    constructor(track: MediaItem) : this(track.path, track.title, track.artist, track.duration, sampleHash(track.path))

    fun json() = buildJsonObject {
        put("path", path)
        put("title", title)
        put("artist", artist)
        put("duration", duration)
        fingerprint?.let { put("fingerprint", it) }
    }

    fun matchesDuration(item: MediaItem) = matchesDuration(item.duration)

    private fun matchesDuration(other: Long) =
        duration <= 0 || other <= 0 || abs(duration - other) <= 1500

    fun matches(other: SavedTrack) = normPathStr(path) == normPathStr(other.path) &&
        matchesDuration(other.duration) && (fingerprint == null || fingerprint == other.fingerprint)

    companion object {
        // Sample the middle of the file to avoid most mutable tags. Never open a path from imported JSON.
        fun sampleHash(path: String): String? = runCatching {
            FileChannel.open(Path.of(path)).use { channel ->
                val size = channel.size()
                if (size <= 0) return null
                val digest = MessageDigest.getInstance("SHA-256")
                val buffer = ByteBuffer.allocate(minOf(size, 8192L).toInt())
                for (part in 1..3) {
                    channel.position((size - buffer.capacity()) / 4 * part)
                    buffer.clear()
                    while (buffer.hasRemaining()) if (channel.read(buffer) <= 0) return null
                    digest.update(buffer.array())
                }
                HexFormat.of().formatHex(digest.digest())
            }
        }.getOrNull()

        fun read(value: JsonElement?): SavedTrack? {
            val track = value as? JsonObject ?: return null
            fun field(name: String) = (track[name] as? JsonPrimitive)?.contentOrNull.orEmpty()
            return SavedTrack(field("path"), field("title"), field("artist"),
                field("duration").toLongOrNull() ?: 0L, field("fingerprint").ifBlank { null })
        }
    }
}

internal data class SavedPairTracks(val outgoing: SavedTrack, val incoming: SavedTrack) {
    fun matchesPaths(from: String, to: String) = normPathStr(from) == normPathStr(outgoing.path) &&
        normPathStr(to) == normPathStr(incoming.path)

    fun matches(other: SavedPairTracks) = outgoing.matches(other.outgoing) && incoming.matches(other.incoming)

    constructor(outgoing: MediaItem, incoming: MediaItem) : this(SavedTrack(outgoing), SavedTrack(incoming))

    fun json() = buildJsonObject {
        put("outgoing", outgoing.json())
        put("incoming", incoming.json())
    }

    companion object {
        fun read(value: JsonElement?): SavedPairTracks? {
            val pair = value as? JsonObject ?: return null
            return SavedPairTracks(SavedTrack.read(pair["outgoing"]) ?: return null,
                SavedTrack.read(pair["incoming"]) ?: return null)
        }
    }
}

internal fun splitPairKey(key: String): Pair<String, String>? {
    val separator = key.indexOf(':')
    if (separator <= 0) return null
    val length = key.substring(0, separator).toIntOrNull() ?: return null
    val start = separator + 1
    if (length !in 1 until (key.length - start)) return null
    val outgoing = key.substring(start, start + length)
    val incoming = key.substring(start + length)
    return (outgoing to incoming).takeIf { pairKey(outgoing, incoming) == key }
}

// SPW can keep old media IDs in the queue after a rescan. Never guess between
// multiple library entries for one file, or accept an ID pointing at another file.
internal class QueueTrackIndex(tracks: List<MediaItem>) {
    private val byPath = tracks.groupBy { normPathStr(it.path) }

    fun resolve(id: String?, path: String): MediaItem? {
        val matches = byPath[normPathStr(path)] ?: return null
        return matches.singleOrNull() ?: matches.singleOrNull { it.id == id }
    }

    fun candidates(path: String) = byPath[normPathStr(path)].orEmpty()
}

internal class SavedPairLibrary(tracks: List<MediaItem>) {
    private val library = tracks.filter { it.id.isNotBlank() && it.path.isNotBlank() }.distinctBy { it.id }
    private val byId by lazy { library.associateBy { it.id } }
    val paths = QueueTrackIndex(library)
    private val byTitleArtist by lazy { library.groupBy { titleArtist(it.title, it.artist) } }

    private val fingerprints = mutableMapOf<String, String?>()

    fun snapshot(item: MediaItem): SavedTrack {
        if (item.path !in fingerprints) fingerprints[item.path] = SavedTrack.sampleHash(item.path)
        return SavedTrack(item.path, item.title, item.artist, item.duration, fingerprints[item.path])
    }

    fun resolve(key: String, tracks: SavedPairTracks?): Pair<MediaItem, MediaItem>? {
        val (outgoing, incoming) = splitPairKey(key) ?: return null
        val first = resolve(outgoing, tracks?.outgoing) ?: return null
        val second = resolve(incoming, tracks?.incoming) ?: return null
        if (outgoing != incoming && first.id == second.id) return null
        return first to second
    }

    private fun resolve(id: String, track: SavedTrack?): MediaItem? {
        if (track == null) return byId[id]
        val candidate = paths.resolve(id, track.path) ?: return null
        if (!track.matchesDuration(candidate)) return null
        if (track.fingerprint != null && snapshot(candidate).fingerprint != track.fingerprint) return null
        return candidate
    }

    fun candidates(id: String, track: SavedTrack?): List<MediaItem> {
        val direct = listOfNotNull(byId[id])
        if (track == null) return direct
        val samePath = paths.candidates(track.path)
        val sameTitle = if (track.title.isBlank() || track.artist.isBlank()) emptyList()
            else byTitleArtist[titleArtist(track.title, track.artist)].orEmpty()
        return (samePath + sameTitle + direct).distinctBy { it.id }.sortedByDescending(track::matchesDuration)
    }

    private fun titleArtist(title: String, artist: String) = title.trim().lowercase() to artist.trim().lowercase()
}

package automix

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import java.io.IOException
import java.nio.file.DirectoryNotEmptyException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

/** The original hashed names are also the lookup keys for tracks on disconnected drives. */
internal class LegacyAnalysisArchive(private val directory: Path, private val file: Path) : AutoCloseable {
    private val loose = mutableSetOf<String>()
    private val archived = mutableSetOf<String>()
    private var connection: SQLiteConnection? = null
    private var initialized = false
    private var closed = false

    private fun database(): SQLiteConnection {
        check(!closed)
        connection?.let { return it }
        // Rare batch writes and a single reader need no persistent WAL for the archive.
        val db = PluginDatabase.open(file, wal = false)
        try {
            db.transaction {
                when (db.number("PRAGMA user_version")) {
                    0L -> {
                        db.execute("CREATE TABLE IF NOT EXISTS entries(name TEXT PRIMARY KEY NOT NULL, data BLOB NOT NULL)")
                        db.execute("ALTER TABLE entries ADD COLUMN encoding INTEGER NOT NULL DEFAULT -1")
                        db.execute("ALTER TABLE entries ADD COLUMN original_size INTEGER")
                        db.execute("ALTER TABLE entries ADD COLUMN timing BLOB")
                        db.execute("ALTER TABLE entries ADD COLUMN waveform BLOB")
                        db.execute("PRAGMA user_version=1")
                    }
                    1L -> Unit
                    else -> error("历史缓存版本过高，请更新 AutoMix")
                }
            }
            connection = db
            return db
        } catch (failure: Throwable) {
            db.close()
            throw failure
        }
    }

    private fun initialize() {
        check(!closed)
        if (initialized) return
        if (Files.isRegularFile(file, NOFOLLOW_LINKS)) {
            database().prepare("SELECT name FROM entries").use { rows ->
                while (rows.step()) archived.add(rows.getText(0))
            }
        }
        scanDirectory()
        initialized = true
    }

    private fun scanDirectory() {
        loose.clear()
        if (!Files.isDirectory(directory, NOFOLLOW_LINKS)) return
        Files.newDirectoryStream(directory).use { paths ->
            for (path in paths) {
                val name = path.fileName.toString()
                if (FILE_NAME.matches(name) && Files.isRegularFile(path, NOFOLLOW_LINKS)) loose.add(name)
            }
        }
    }

    @Synchronized fun isEmpty(): Boolean {
        initialize()
        return loose.isEmpty() && archived.isEmpty()
    }

    private fun looseBytes(name: String, limit: Int): ByteArray? {
        val path = directory.resolve(name)
        if (!Files.isRegularFile(path, NOFOLLOW_LINKS) || Files.size(path) > limit) return null
        return Files.newInputStream(path, NOFOLLOW_LINKS).use { it.readNBytes(limit + 1) }
            .takeIf { it.size <= limit }
    }

    private fun archivedRecord(name: String, limit: Int, withWave: Boolean = true): LegacyRecord? {
        val wave = if (withWave) "waveform" else "NULL"
        return database().prepare("""
            SELECT encoding,data,timing,$wave FROM entries
            WHERE name=? AND coalesce(original_size,length(data))<=?
        """.trimIndent()).use {
            it.bindText(1, name)
            it.bindLong(2, limit.toLong())
            if (!it.step()) return null
            val format = it.getLong(0).toInt()
            LegacyRecord(if (format == -1) LegacyRecord.RAW else format, it.getBlob(1), it.blob(2), it.blob(3))
        }
    }

    @Synchronized private fun record(name: String, limit: Int, withWave: Boolean = true): LegacyRecord? {
        initialize()
        if (name in loose) looseBytes(name, limit)?.let { return LegacyRecord(LegacyRecord.RAW, it) }
        return if (name in archived) archivedRecord(name, limit, withWave) else null
    }

    fun read(name: String, limit: Int) = record(name, limit)?.original()

    fun profile(name: String, limit: Int): DspProfile? = try {
        record(name, limit, withWave = false)?.profile()
    } catch (_: IOException) {
        checkDspInterrupted()
        null
    }

    fun waveform(name: String, limit: Int): DspWaveform? = try {
        record(name, limit)?.wave()
    } catch (_: IOException) {
        checkDspInterrupted()
        null
    }

    private fun SQLiteStatement.bindRecord(name: String, raw: ByteArray) {
        val record = LegacyRecord.convert(name, raw)
        bindText(1, name)
        bindBlob(2, record.data)
        bindLong(3, record.encoding.toLong())
        bindLong(4, raw.size.toLong())
        if (record.timing == null) bindNull(5) else bindBlob(5, record.timing)
        if (record.waveform == null) bindNull(6) else bindBlob(6, record.waveform)
    }

    // The -1 marker only exists on rows from dev.4. Each batch is independently restartable.
    private fun upgradeBatch(names: List<String>) {
        val db = database()
        db.transaction {
            db.prepare("""
                UPDATE entries SET data=?2,encoding=?3,original_size=?4,timing=?5,waveform=?6
                WHERE name=?1 AND encoding=-1
            """.trimIndent()).use { update ->
                for (name in names) {
                    checkDspInterrupted()
                    val raw = archivedRecord(name, MAX_BYTES)?.data ?: continue
                    update.bindRecord(name, raw)
                    update.step()
                    update.reset()
                }
            }
        }
    }

    fun archive(): Boolean {
        val names = synchronized(this) {
            if (initialized) scanDirectory() else initialize()
            loose.toList()
        }
        val previous = synchronized(this) {
            connection?.prepare("SELECT name FROM entries WHERE encoding=-1").use { rows ->
                buildList {
                    if (rows != null) {
                        while (rows.step()) add(rows.getText(0))
                    }
                }
            }
        }
        for (batch in previous.chunked(16)) {
            checkDspInterrupted()
            synchronized(this) { upgradeBatch(batch) }
        }
        for (batch in names.chunked(16)) {
            checkDspInterrupted()
            synchronized(this) { archiveBatch(batch) }
        }
        synchronized(this) { removeEmptyDirectory() }
        return names.isNotEmpty()
    }

    private fun archiveBatch(batch: List<String>) {
        val pending = batch.filter { it in loose }
        if (pending.isEmpty()) return
        val db = database()
        db.transaction {
            db.prepare("""
                INSERT OR IGNORE INTO entries(name,data,encoding,original_size,timing,waveform)
                VALUES(?,?,?,?,?,?)
            """.trimIndent()).use { insert ->
                for (name in pending) {
                    checkDspInterrupted()
                    val bytes = looseBytes(name, MAX_BYTES) ?: continue
                    insert.bindRecord(name, bytes)
                    insert.step()
                    insert.reset()
                }
            }
        }
        // A crash after commit leaves a duplicate. Verify both copies before retiring the loose one.
        for (name in pending) {
            checkDspInterrupted()
            val saved = archivedRecord(name, MAX_BYTES)?.original() ?: continue
            archived.add(name)
            val current = looseBytes(name, MAX_BYTES) ?: continue
            if (!saved.contentEquals(current)) continue
            Files.deleteIfExists(directory.resolve(name))
            loose.remove(name)
        }
    }

    @Synchronized fun remove(names: Collection<String>) {
        initialize()
        val matches = names.filter { it in archived }
        if (matches.isNotEmpty()) {
            val db = database()
            db.transaction {
                db.prepare("DELETE FROM entries WHERE name=?").use { delete ->
                    for (name in matches) {
                        delete.bindText(1, name)
                        delete.step()
                        delete.reset()
                    }
                }
            }
            archived.removeAll(matches.toSet())
        }
        for (name in names) {
            if (name !in loose) continue
            Files.deleteIfExists(directory.resolve(name))
            loose.remove(name)
        }
    }

    @Synchronized fun compact() {
        val db = connection ?: return
        val free = db.number("PRAGMA freelist_count")
        if (free > 0 && (archived.isEmpty() || free * 5 >= db.number("PRAGMA page_count"))) {
            db.execute("VACUUM")
        }
    }

    @Synchronized fun clear() {
        check(!closed)
        connection?.close()
        connection = null
        initialized = false
        archived.clear()
        PluginDatabase.resetCache(file, 1, listOf("entries"))
        scanDirectory()
        for (name in loose) Files.deleteIfExists(directory.resolve(name))
        loose.clear()
        removeEmptyDirectory()
    }

    private fun removeEmptyDirectory() {
        if (directory == file.parent || !Files.isDirectory(directory, NOFOLLOW_LINKS)) return
        if (Files.newDirectoryStream(directory).use { it.iterator().hasNext() }) return
        try {
            Files.deleteIfExists(directory)
        } catch (_: DirectoryNotEmptyException) {
            // Leave unrelated files, unrecognized cache formats and conflicting copies in place.
        }
    }

    @Synchronized fun looseSize(): Long {
        initialize()
        return loose.sumOf { name ->
            val path = directory.resolve(name)
            if (Files.isRegularFile(path, NOFOLLOW_LINKS)) Files.size(path) else 0L
        }
    }

    @Synchronized override fun close() {
        closed = true
        connection?.close()
        connection = null
    }

    private companion object {
        val FILE_NAME = Regex("[0-9a-f]{64}\\.(?:json|profile\\.json|mix)")
        const val MAX_BYTES = 2 * 1024 * 1024
    }
}

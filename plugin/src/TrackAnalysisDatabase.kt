package automix

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.SQLiteStatement
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarFile

internal class TrackAnalysisDatabase(private val path: Path) {
    private val driver by lazy {
        val loader = SQLiteDriver::class.java.classLoader
        val prefix = "androidx/sqlite/driver/bundled/"
        val host = HostSymbols.source(loader)
        val classes = if (Files.isDirectory(host)) {
            Files.list(host.resolve(prefix)).use { files -> files.map { prefix + it.fileName }.toList() }
        } else JarFile(host.toFile()).use { jar ->
            jar.stream().filter { it.name.startsWith(prefix) }.map { it.name }.toList()
        }
        val type = classes.asSequence().filter { it.endsWith(".class") && '$' !in it }
            .map { Class.forName(it.removeSuffix(".class").replace('/', '.'), false, loader) }
            .filter { SQLiteDriver::class.java.isAssignableFrom(it) }
            .toList().uniqueHost("宿主 SQLite bundled driver")
        (type.getConstructor().newInstance() as SQLiteDriver).also { sqlite ->
            Files.createDirectories(path.parent)
            open(sqlite).use { db ->
                db.prepare("PRAGMA journal_mode=WAL").use { statement ->
                    check(statement.step() && statement.getText(0).equals("wal", ignoreCase = true))
                }
                db.execute("""
                    CREATE TABLE IF NOT EXISTS track_analysis (
                        path TEXT NOT NULL,
                        mode TEXT NOT NULL,
                        size INTEGER NOT NULL,
                        modified INTEGER NOT NULL,
                        bpm REAL NOT NULL,
                        key_name TEXT,
                        camelot TEXT,
                        profile TEXT NOT NULL,
                        waveform BLOB,
                        mix BLOB,
                        PRIMARY KEY (path, mode)
                    ) WITHOUT ROWID
                """.trimIndent())
                db.execute("""
                    CREATE INDEX IF NOT EXISTS track_metadata
                    ON track_analysis (path, mode, size, modified, bpm, key_name, camelot)
                """.trimIndent())
            }
        }
    }

    private fun open(driver: SQLiteDriver): SQLiteConnection = driver.open(path.toString()).also {
        try {
            it.execute("PRAGMA busy_timeout=3000")
        } catch (e: Throwable) {
            it.close()
            throw e
        }
    }

    private fun SQLiteConnection.execute(sql: String) = prepare(sql).use { it.step() }

    data class Entry(val profile: String, val waveform: ByteArray?, val mix: ByteArray?)

    fun entry(source: DspTrackCache.Source, mode: String): Entry? =
        open(driver).use { db ->
            db.prepare("SELECT profile, waveform, mix FROM track_analysis WHERE $MATCH_SOURCE").use { statement ->
                statement.bindSource(source, mode)
                if (statement.step()) Entry(statement.getText(0), statement.blob(1), statement.blob(2)) else null
            }
        }

    fun profile(source: DspTrackCache.Source, mode: String): String? =
        open(driver).use { db ->
            db.prepare("SELECT profile FROM track_analysis WHERE $MATCH_SOURCE").use { statement ->
                statement.bindSource(source, mode)
                if (statement.step()) statement.getText(0) else null
            }
        }

    fun metadata(
        paths: List<Pair<String, DspTrackCache.Source>>, mode: String, includeBpm: Boolean = true
    ): Map<String, TrackAnalysisMetadata> =
        open(driver).use { db ->
            db.prepare("SELECT bpm, key_name, camelot FROM track_analysis WHERE $MATCH_SOURCE").use { statement ->
                buildMap {
                    for ((input, source) in paths) {
                        checkDspInterrupted()
                        statement.bindSource(source, mode)
                        if (statement.step()) {
                            val bpm = if (includeBpm) statement.getDouble(0) else null
                            put(input, TrackAnalysisMetadata(bpm, statement.text(1), statement.text(2)))
                        }
                        statement.reset()
                    }
                }
            }
        }

    fun write(
        source: DspTrackCache.Source, mode: String, profile: DspProfile, entry: Entry,
        validateSource: () -> Unit
    ) = open(driver).use { db ->
        db.execute("BEGIN IMMEDIATE")
        try {
            validateSource()
            db.prepare("""
                INSERT INTO track_analysis (path, mode, size, modified, bpm, key_name, camelot, profile, waveform, mix)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (path, mode) DO UPDATE SET size=excluded.size, modified=excluded.modified,
                    bpm=excluded.bpm, key_name=excluded.key_name, camelot=excluded.camelot,
                    profile=excluded.profile, waveform=excluded.waveform, mix=excluded.mix
            """.trimIndent()).use { statement ->
                statement.bindSource(source, mode)
                statement.bindDouble(5, profile.bpm)
                statement.bindTextOrNull(6, profile.keyName)
                statement.bindTextOrNull(7, profile.camelot)
                statement.bindText(8, entry.profile)
                statement.bindBlobOrNull(9, entry.waveform)
                statement.bindBlobOrNull(10, entry.mix)
                statement.step()
            }
            db.execute("COMMIT")
        } catch (failure: Throwable) {
            runCatching { db.execute("ROLLBACK") }
            throw failure
        }
    }

    private fun SQLiteStatement.bindSource(source: DspTrackCache.Source, mode: String) {
        bindText(1, source.path.toString())
        bindText(2, mode)
        bindLong(3, source.size)
        bindLong(4, source.modifiedNanos)
    }

    private fun SQLiteStatement.blob(index: Int) = if (isNull(index)) null else getBlob(index)
    private fun SQLiteStatement.text(index: Int) = if (isNull(index)) null else getText(index)
    private fun SQLiteStatement.bindTextOrNull(index: Int, value: String?) =
        if (value == null) bindNull(index) else bindText(index, value)
    private fun SQLiteStatement.bindBlobOrNull(index: Int, value: ByteArray?) =
        if (value == null) bindNull(index) else bindBlob(index, value)

    private companion object {
        const val MATCH_SOURCE = "path=? AND mode=? AND size=? AND modified=?"
    }
}

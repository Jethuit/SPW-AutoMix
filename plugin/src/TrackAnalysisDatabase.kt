package automix

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import java.nio.file.Files
import java.nio.file.Path

internal typealias AudioSource = DspTrackCache.Source

internal class TrackAnalysisDatabase(
    private val path: Path,
    private val legacyPath: Path?,
    private val validLegacy: (Entry, AnalysisAlgorithm, BeatCoverage) -> Boolean
) : AutoCloseable {
    data class Entry(val profile: DspProfile, val waveform: ByteArray, val mix: ByteArray?, val mixVersion: Int = MIX_VERSION)

    // One connection per activation. Do not hold the connection lock while decoding audio or probing drives.
    private var connection: SQLiteConnection? = null
    private var closed = false
    private var lastWriteNanos = System.nanoTime()

    private fun prepareFile() {
        check(!closed) { "插件已停用" }
        Files.createDirectories(path.parent)
        if (legacyPath != null && Files.notExists(path) && Files.isRegularFile(legacyPath)) {
            // Never move a live WAL database or separate its journal from the main file.
            if (PluginDatabase.hasJournal(legacyPath)) PluginDatabase.open(legacyPath).close()
            check(!PluginDatabase.hasJournal(legacyPath)) { "旧缓存正在使用，请稍后重试" }
            Files.move(legacyPath, path)
        }
    }

    private fun database(): SQLiteConnection {
        connection?.let { return it }
        prepareFile()
        val db = PluginDatabase.open(path)
        try {
            var migrated = false
            db.transaction {
                when (db.number("PRAGMA user_version")) {
                    0L -> {
                        db.createSchema()
                        if (db.number("SELECT count(*) FROM sqlite_master WHERE type='table' AND name='track_analysis'") > 0) {
                            db.migrate()
                            if (db.number("SELECT count(*) FROM track_analysis") == 0L) {
                                db.execute("DROP TABLE track_analysis")
                            } else {
                                db.execute("ALTER TABLE track_analysis RENAME TO legacy_unconverted")
                            }
                        }
                        db.execute("PRAGMA user_version=2")
                        migrated = true
                    }
                    1L -> {
                        migrateAnalysisBlocks(db)
                        db.execute("PRAGMA user_version=2")
                        migrated = true
                    }
                    2L -> Unit
                    else -> error("缓存格式版本过高，请更新 AutoMix")
                }
            }
            if (migrated) db.checkpoint()
            connection = db
            return db
        } catch (failure: Throwable) {
            db.close()
            throw failure
        }
    }

    private fun SQLiteConnection.createSchema() {
        execute("""
            CREATE TABLE tracks (
                id INTEGER PRIMARY KEY, path TEXT NOT NULL, size INTEGER NOT NULL, modified INTEGER NOT NULL,
                UNIQUE(path, size, modified)
            )
        """.trimIndent())
        execute("""
            CREATE TABLE waveforms (
                track INTEGER PRIMARY KEY REFERENCES tracks ON DELETE CASCADE,
                version INTEGER NOT NULL, data BLOB NOT NULL
            )
        """.trimIndent())
        execute("""
            CREATE TABLE audio_features (
                track INTEGER PRIMARY KEY REFERENCES tracks ON DELETE CASCADE, version INTEGER NOT NULL,
                key_name TEXT, camelot TEXT, data BLOB NOT NULL
            )
        """.trimIndent())
        execute("""
            CREATE TABLE beat_analysis (
                id INTEGER PRIMARY KEY, track INTEGER NOT NULL REFERENCES tracks ON DELETE CASCADE,
                engine TEXT NOT NULL, scope TEXT NOT NULL, version INTEGER NOT NULL,
                bpm REAL NOT NULL, data BLOB NOT NULL, UNIQUE(track, engine, scope)
            )
        """.trimIndent())
        execute("""
            CREATE TABLE mix_features (
                beats INTEGER PRIMARY KEY REFERENCES beat_analysis ON DELETE CASCADE,
                version INTEGER NOT NULL, data BLOB NOT NULL
            )
        """.trimIndent())
        execute("CREATE TABLE maintenance (task TEXT PRIMARY KEY, completed INTEGER NOT NULL)")
    }

    // v2 and v3 used the same beat grid format. The descriptor layout changed independently.
    private fun SQLiteConnection.migrate() {
        execute("CREATE TEMP TABLE converted (path TEXT, mode TEXT, PRIMARY KEY(path,mode)) WITHOUT ROWID")
        prepare("""
            SELECT path,size,modified,mode,profile,waveform,mix FROM track_analysis
            WHERE length(waveform) <= ${AnalysisBlock.WAVE.maxBytes}
              AND (mix IS NULL OR length(mix) <= ${AnalysisBlock.MIX.maxBytes})
            ORDER BY CASE WHEN mode LIKE '%.v3.%' THEN 0 WHEN mode LIKE '%.v2.%' THEN 1 ELSE 2 END
        """.trimIndent()).use { rows ->
            while (rows.step()) {
                checkDspInterrupted()
                val slot = rows.getText(3).split('.')
                if (slot.size != 1 && (slot.size != 3 || slot[1] !in setOf("v2", "v3"))) continue
                val engine = AnalysisAlgorithm.entries.firstOrNull { it.name == slot.first() } ?: continue
                val scope = if (slot.size == 1) BeatCoverage.Full else
                    BeatCoverage.entries.firstOrNull { it.name == slot.last() } ?: continue
                val path = runCatching { Path.of(rows.getText(0)) }.getOrNull() ?: continue
                val source = AudioSource(path, rows.getLong(1), rows.getLong(2))
                val version = if (slot.getOrNull(1) == "v3") MIX_VERSION else 2
                val json = LegacyAnalysisJson.parse(rows.getText(4)) ?: continue
                val profile = LegacyAnalysisJson.readProfile(json) ?: continue
                val entry = Entry(profile, rows.blob(5) ?: continue, rows.blob(6), version)
                if (!validLegacy(entry, engine, scope)) continue
                try {
                    store(source, engine, scope, entry, migrating = true)
                } catch (_: java.io.UTFDataFormatException) {
                    continue
                }
                // Verify the actual stored pair of blocks. A shared audio row or duplicate engine
                // may have come from an earlier mode, and unknown fields must survive migration.
                val saved = readEntry(source, engine, scope, true) ?: continue
                val restored = LegacyAnalysisJson.restore(saved.profile, null, "beat_scope" in json, "analyzer" in json)
                if (restored != json || !entry.waveform.contentEquals(saved.waveform) ||
                    !entry.mix.contentEquals(saved.mix) || (entry.mix != null && saved.mixVersion != version)) continue
                prepare("INSERT INTO converted VALUES (?,?)").use {
                    it.bindText(1, rows.getText(0))
                    it.bindText(2, rows.getText(3))
                    it.step()
                }
            }
        }
        execute("DELETE FROM track_analysis WHERE (path,mode) IN (SELECT path,mode FROM converted)")
        execute("DROP TABLE converted")
        execute("""
            DELETE FROM beat_analysis AS edge WHERE scope!='Full' AND EXISTS (
                SELECT 1 FROM beat_analysis AS complete
                WHERE complete.track=edge.track AND complete.engine=edge.engine AND complete.scope='Full'
            )
        """.trimIndent())
    }

    private fun SQLiteStatement.bindSource(source: AudioSource) {
        bindText(1, source.path.toString())
        bindLong(2, source.size)
        bindLong(3, source.modifiedNanos)
    }

    @Synchronized fun entry(source: AudioSource, engine: AnalysisAlgorithm, scope: BeatCoverage, needMix: Boolean): Entry? =
        database().readEntry(source, engine, scope, needMix)

    private fun SQLiteConnection.readEntry(
        source: AudioSource, engine: AnalysisAlgorithm, scope: BeatCoverage, needMix: Boolean
    ): Entry? {
        val mixColumns = if (needMix) "m.data,m.version" else "NULL,NULL"
        val mixJoin = if (needMix) "LEFT JOIN mix_features m ON m.beats=b.id AND m.version!=-1" else ""
        return prepare("""
            SELECT a.data,b.data,w.data,$mixColumns FROM tracks t
            JOIN audio_features a ON a.track=t.id AND a.version=$AUDIO_VERSION
            JOIN waveforms w ON w.track=t.id AND w.version=$WAVE_VERSION
            JOIN beat_analysis b ON b.track=t.id AND b.version=$BEAT_VERSION
            $mixJoin
            WHERE t.path=? AND t.size=? AND t.modified=? AND b.engine=? AND b.scope=?
        """.trimIndent()).use { row ->
            row.bindSource(source)
            row.bindText(4, engine.name)
            row.bindText(5, scope.name)
            if (!row.step()) return null
            val profile = AnalysisProfileCodec.decode(row.getBlob(0), row.getBlob(1)) ?: return null
            val wave = AnalysisBlock.WAVE.unpack(row.getBlob(2)) ?: return null
            val mix = row.blob(3)?.let(AnalysisBlock.MIX::unpack)
            Entry(profile, wave, mix, if (row.isNull(4)) 0 else row.getLong(4).toInt())
        }
    }

    @Synchronized fun metadata(
        paths: List<Pair<String, AudioSource>>, mode: AnalysisAlgorithm
    ): Map<String, TrackAnalysisMetadata> {
        val db = database()
        return buildMap {
            db.prepare("""
                SELECT max(CASE WHEN b.scope='Full' THEN b.bpm END),a.key_name,a.camelot
                FROM tracks t JOIN audio_features a ON a.track=t.id AND a.version=$AUDIO_VERSION
                JOIN beat_analysis b ON b.track=t.id AND b.version=$BEAT_VERSION
                WHERE t.path=? AND t.size=? AND t.modified=? AND b.engine=? GROUP BY t.id
            """.trimIndent()).use { row ->
                for ((label, source) in paths) {
                    checkDspInterrupted()
                    row.bindSource(source)
                    row.bindText(4, mode.name)
                    if (row.step()) {
                        val bpm = if (row.isNull(0)) null else row.getDouble(0)
                        put(label, TrackAnalysisMetadata(bpm, row.text(1), row.text(2)))
                    }
                    row.reset()
                }
            }
        }
    }

    @Synchronized fun write(source: AudioSource, engine: AnalysisAlgorithm, scope: BeatCoverage, entry: Entry): Boolean {
        val db = database()
        return db.transaction {
            if (scope != BeatCoverage.Full && this.entry(source, engine, BeatCoverage.Full, false)
                    ?.let { validLegacy(it, engine, BeatCoverage.Full) } == true) return@transaction false
            db.prepare("DELETE FROM tracks WHERE path=? AND (size!=? OR modified!=?)").use {
                it.bindSource(source)
                it.step()
            }
            db.store(source, engine, scope, entry, migrating = false)
            lastWriteNanos = System.nanoTime()
            true
        }
    }

    private fun SQLiteConnection.store(
        source: AudioSource, engine: AnalysisAlgorithm, scope: BeatCoverage, entry: Entry, migrating: Boolean
    ) {
        val profile = entry.profile
        val audioData = AnalysisProfileCodec.audio(profile)
        val beatData = AnalysisProfileCodec.beats(profile)
        val track = prepare("""
            INSERT INTO tracks(path,size,modified) VALUES(?,?,?)
            ON CONFLICT(path,size,modified) DO UPDATE SET path=excluded.path RETURNING id
        """.trimIndent()).use {
            it.bindSource(source)
            check(it.step())
            it.getLong(0)
        }
        val strategy = if (migrating) "IGNORE" else "REPLACE"
        prepare("INSERT OR $strategy INTO waveforms(track,version,data) VALUES(?,$WAVE_VERSION,?)").use {
            it.bindLong(1, track)
            it.bindBlob(2, AnalysisBlock.WAVE.pack(entry.waveform))
            it.step()
        }
        prepare("INSERT OR $strategy INTO audio_features(track,version,key_name,camelot,data) VALUES(?,$AUDIO_VERSION,?,?,?)").use {
            it.bindLong(1, track)
            it.bindTextOrNull(2, profile.keyName)
            it.bindTextOrNull(3, profile.camelot)
            it.bindBlob(4, audioData)
            it.step()
        }
        if (!migrating && scope == BeatCoverage.Full) {
            prepare("DELETE FROM beat_analysis WHERE track=? AND engine=? AND scope!='Full'").use {
                it.bindLong(1, track)
                it.bindText(2, engine.name)
                it.step()
            }
        }
        val beats = prepare("""
            INSERT OR $strategy INTO beat_analysis(track,engine,scope,version,bpm,data)
            VALUES(?,?,?,$BEAT_VERSION,?,?) RETURNING id
        """.trimIndent()).use {
            it.bindLong(1, track)
            it.bindText(2, engine.name)
            it.bindText(3, scope.name)
            it.bindDouble(4, profile.bpm)
            it.bindBlob(5, beatData)
            if (!it.step()) return
            it.getLong(0)
        }
        if (entry.mix != null) {
            prepare("INSERT INTO mix_features(beats,version,data) VALUES(?,?,?)").use {
                it.bindLong(1, beats)
                it.bindLong(2, entry.mixVersion.toLong())
                it.bindBlob(3, AnalysisBlock.MIX.pack(entry.mix))
                it.step()
            }
        }
    }

    @Synchronized fun fullSources(): List<Pair<AudioSource, AnalysisAlgorithm>> =
        database().prepare("""
            SELECT t.path,t.size,t.modified,b.engine FROM tracks t JOIN beat_analysis b ON b.track=t.id
            WHERE b.scope='Full' AND b.version=$BEAT_VERSION
        """.trimIndent()).use { rows ->
            buildList {
                while (rows.step()) {
                    val source = AudioSource(Path.of(rows.getText(0)), rows.getLong(1), rows.getLong(2))
                    add(source to AnalysisAlgorithm.valueOf(rows.getText(3)))
                }
            }
        }

    @Synchronized fun completed(task: String): Long =
        database().prepare("SELECT completed FROM maintenance WHERE task=?").use {
            it.bindText(1, task)
            if (it.step()) it.getLong(0) else 0L
        }

    @Synchronized fun markCompleted(task: String, now: Long) {
        database().prepare("INSERT OR REPLACE INTO maintenance(task,completed) VALUES(?,?)").use {
            it.bindText(1, task)
            it.bindLong(2, now)
            it.step()
        }
    }

    @Synchronized fun count() = database().number("SELECT count(DISTINCT path) FROM tracks")

    @Synchronized fun clear() {
        // A confirmed reset must work even if opening the cache for migration failed.
        connection?.close()
        connection = null
        prepareFile()
        PluginDatabase.resetCache(path, 2, listOf("mix_features", "beat_analysis", "waveforms",
            "audio_features", "tracks", "maintenance", "track_analysis", "legacy_unconverted"))
        database()
    }

    @Synchronized fun compact(force: Boolean = false) {
        val db = database()
        val free = db.number("PRAGMA freelist_count")
        val worthwhile = free * db.number("PRAGMA page_size") >= 8L * 1024 * 1024 &&
            free * 5 >= db.number("PRAGMA page_count")
        checkDspInterrupted()
        if (force || worthwhile) db.execute("VACUUM")
        db.checkpoint()
    }

    @Synchronized fun checkpointIfIdle() {
        val db = connection ?: return
        if (System.nanoTime() - lastWriteNanos < 30_000_000_000L) return
        val wal = path.resolveSibling("${path.fileName}-wal")
        if (Files.isRegularFile(wal) && Files.size(wal) > 0L) db.checkpoint()
    }

    // A competing reader can defer truncation. Let the next idle pass retry without stalling playback.
    private fun SQLiteConnection.checkpoint() {
        execute("PRAGMA busy_timeout=0")
        try {
            prepare("PRAGMA wal_checkpoint(TRUNCATE)").use { it.step() }
        } finally {
            execute("PRAGMA busy_timeout=3000")
        }
    }

    @Synchronized override fun close() {
        closed = true
        val db = connection ?: return
        connection = null
        db.use {
            runCatching { it.checkpoint() }
                .onFailure { failure -> System.err.println("AutoMix 日志回收失败 · ${failure.message}") }
        }
    }

    companion object {
        private const val WAVE_VERSION = 1
        private const val AUDIO_VERSION = 1
        private const val BEAT_VERSION = 1
        const val MIX_VERSION = 3
    }
}

package automix

import androidx.sqlite.SQLiteConnection
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDate

/** Cache only validated decision answers. Neither the request audio nor the API key is persisted. */
internal class GeminiCache(private val path: Path) {
    enum class Store(val table: String, val maxEntries: Int?) {
        Vector("embedding_vectors", null),
        // One directed transition can require up to four section comparisons.
        Pair("pair_assessments", 80_000),
        Automatic("automatic_transitions", 20_000)
    }

    private fun open() = PluginDatabase.open(path, wal = false)

    private fun SQLiteConnection.trimAfterInsert(table: String, limit: Int) {
        // SQLite assigns increasing rowids here. Replacing a key can leave gaps,
        // so use the rowid only to skip counting while the table is still small.
        if (number("SELECT last_insert_rowid()") <= limit) return
        val excess = number("SELECT count(*) FROM $table") - limit
        if (excess > 0) {
            execute("DELETE FROM $table WHERE rowid IN (SELECT rowid FROM $table ORDER BY rowid LIMIT $excess)")
        }
    }

    // Reuse a single indexed lookup for the library. Never keep SQLite open during a network call.
    @Synchronized fun readBinary(store: Store, ids: Collection<String>, accept: (String, ByteArray) -> Unit) {
        if (ids.isEmpty() || !Files.isRegularFile(path)) return
        open().use { db ->
            if (db.number("SELECT count(*) FROM sqlite_master WHERE name='${store.table}'") == 0L) return
            db.prepare("SELECT data FROM ${store.table} WHERE id=?").use { query ->
                for (id in ids) {
                    checkDspInterrupted()
                    query.bindText(1, id)
                    if (query.step()) accept(id, query.getBlob(0))
                    query.reset()
                }
            }
        }
    }

    @Synchronized fun writeBinary(store: Store, id: String, bytes: ByteArray) {
        open().use { db ->
            db.execute("CREATE TABLE IF NOT EXISTS ${store.table} (id TEXT PRIMARY KEY, data BLOB NOT NULL)")
            db.transaction {
                db.prepare("INSERT OR REPLACE INTO ${store.table} (id,data) VALUES (?,?)").use {
                    it.bindText(1, id)
                    it.bindBlob(2, bytes)
                    it.step()
                }
                store.maxEntries?.let { db.trimAfterInsert(store.table, it) }
            }
        }
    }

    @Synchronized fun read(id: String): String? {
        if (!Files.isRegularFile(path)) return null
        return open().use { db ->
            if (db.number("SELECT count(*) FROM sqlite_master WHERE name='decisions'") == 0L) return null
            db.prepare("SELECT answer FROM decisions WHERE id=?").use {
                it.bindText(1, id)
                if (it.step()) it.getText(0) else null
            }
        }
    }

    @Synchronized fun write(id: String, answer: String) {
        open().use { db ->
            db.execute("CREATE TABLE IF NOT EXISTS decisions (id TEXT PRIMARY KEY, answer TEXT NOT NULL)")
            db.transaction {
                db.prepare("INSERT OR REPLACE INTO decisions (id,answer) VALUES (?,?)").use {
                    it.bindText(1, id)
                    it.bindText(2, answer)
                    it.step()
                }
                db.trimAfterInsert("decisions", 10_000)
            }
        }
    }

    enum class Budget(val table: String) {
        Transition("automatic_usage"), Embedding("automatic_embedding_usage")
    }

    // Independent local budgets survive restarts and clearing analysis data.
    @Synchronized fun automaticUsage(day: LocalDate = LocalDate.now(), budget: Budget = Budget.Transition): Int {
        if (!Files.isRegularFile(path)) return 0
        return open().use { db ->
            if (db.number("SELECT count(*) FROM sqlite_master WHERE name='${budget.table}'") == 0L) return 0
            db.number("SELECT COALESCE(sum(requests), 0) FROM ${budget.table} WHERE day=${day.toEpochDay()}").toInt()
        }
    }

    @Synchronized fun reserveAutomatic(limit: Int, day: LocalDate = LocalDate.now(), budget: Budget = Budget.Transition): Boolean {
        if (limit <= 0) return false
        val today = day.toEpochDay()
        return open().use { db ->
            db.execute("CREATE TABLE IF NOT EXISTS ${budget.table} (day INTEGER PRIMARY KEY, requests INTEGER NOT NULL)")
            db.transaction {
                db.execute("INSERT OR IGNORE INTO ${budget.table} VALUES ($today, 0)")
                db.execute("UPDATE ${budget.table} SET requests=requests+1 WHERE day=$today AND requests<$limit")
                db.number("SELECT changes()") == 1L
            }
        }
    }

    @Synchronized fun clear() {
        if (!Files.isRegularFile(path)) return
        open().use { db ->
            db.transaction {
                db.execute("DROP TABLE IF EXISTS decisions")
                for (store in Store.entries) db.execute("DROP TABLE IF EXISTS ${store.table}")
            }
            db.execute("VACUUM")
        }
    }
}

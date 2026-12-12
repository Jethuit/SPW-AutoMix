package automix

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.SQLiteStatement
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarFile

internal object PluginDatabase {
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
        type.getConstructor().newInstance() as SQLiteDriver
    }

    // Only called for a confirmed cache reset, with the plugin's own connection closed.
    fun resetCache(path: Path, latestVersion: Long, tables: List<String>) {
        require(path.fileName.toString() in setOf("tracks.sqlite3", "analysis.sqlite3", "legacy.sqlite3"))
        if (Files.notExists(path)) return
        check(Files.isRegularFile(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) { "缓存路径异常" }
        try {
            open(path, wal = false).use { db ->
                db.transaction {
                    check(db.number("PRAGMA user_version") in 0L..latestVersion) { "缓存格式版本过高，请更新 AutoMix" }
                    for (table in tables) db.execute("DROP TABLE IF EXISTS $table")
                    db.execute("PRAGMA user_version=0")
                }
                db.execute("VACUUM")
            }
        } catch (failure: Exception) {
            // Never treat lock, permission, version or disk errors as corruption.
            val message = failure.message.orEmpty()
            val corrupt = listOf("SQLITE_NOTADB", "SQLITE_CORRUPT", "file is not a database",
                "database disk image is malformed").any { it in message }
            if (!corrupt || hasJournal(path)) throw failure
            Files.delete(path)
        }
    }

    fun hasJournal(file: Path) = listOf("-wal", "-shm", "-journal").any {
        !Files.notExists(file.resolveSibling(file.fileName.toString() + it))
    }

    fun open(path: Path, wal: Boolean = true): SQLiteConnection {
        Files.createDirectories(path.parent)
        val db = driver.open(path.toString())
        try {
            db.execute("PRAGMA busy_timeout=3000")
            db.execute("PRAGMA foreign_keys=ON")
            if (wal) {
                db.execute("PRAGMA journal_mode=WAL")
                db.execute("PRAGMA wal_autocheckpoint=512")
                db.execute("PRAGMA journal_size_limit=4194304")
            }
            return db
        } catch (failure: Throwable) {
            db.close()
            throw failure
        }
    }
}

internal fun SQLiteConnection.execute(sql: String) = prepare(sql).use { it.step() }

internal fun SQLiteConnection.number(sql: String) = prepare(sql).use {
    check(it.step())
    it.getLong(0)
}

internal fun <T> SQLiteConnection.transaction(block: () -> T): T {
    execute("BEGIN IMMEDIATE")
    try {
        val result = block()
        execute("COMMIT")
        return result
    } catch (failure: Throwable) {
        runCatching { execute("ROLLBACK") }
        throw failure
    }
}

internal fun SQLiteStatement.text(index: Int) = if (isNull(index)) null else getText(index)
internal fun SQLiteStatement.blob(index: Int) = if (isNull(index)) null else getBlob(index)
internal fun SQLiteStatement.bindTextOrNull(index: Int, value: String?) =
    if (value == null) bindNull(index) else bindText(index, value)

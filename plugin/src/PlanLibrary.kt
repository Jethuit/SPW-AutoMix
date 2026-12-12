package automix

import androidx.sqlite.SQLiteConnection
import kotlinx.serialization.json.*
import java.nio.file.Files
import java.nio.file.Path

internal data class SavedTransition(val plan: Plan, val tracks: SavedPairTracks?) {
    fun json() = if (tracks == null) plan.json() else JsonObject(plan.json() + ("tracks" to tracks.json()))

    companion object {
        fun read(key: String, value: JsonElement): SavedTransition {
            require(splitPairKey(key) != null) { "曲对标识无效" }
            val obj = value.jsonObject
            val plan = Plan.read(obj)
            require(plan.valid()) { "过渡参数无效" }
            val refs = obj["tracks"]?.let { requireNotNull(SavedPairTracks.read(it)) { "曲目信息无效" } }
            return SavedTransition(plan, refs)
        }
    }
}

internal class PlanLibrary(private val file: Path) {
    // The schema version also records successful first import, even when the user later removes every pair.
    fun load(onInvalid: (Int) -> Unit = {}, legacy: () -> Map<String, SavedTransition>): Map<String, SavedTransition> =
        PluginDatabase.open(file).use { db ->
            db.transaction {
                when (db.number("PRAGMA user_version")) {
                    0L -> {
                        db.execute("CREATE TABLE transitions (pair_key TEXT PRIMARY KEY NOT NULL, data TEXT NOT NULL)")
                        db.write(legacy())
                        db.execute("PRAGMA user_version=1")
                    }
                    1L -> Unit
                    else -> error("曲对库版本过高，请更新 AutoMix")
                }
                val invalid = mutableListOf<String>()
                val saved = db.prepare("SELECT pair_key, data FROM transitions ORDER BY rowid").use { rows ->
                    buildMap {
                        while (rows.step()) {
                            val key = rows.getText(0)
                            val raw = rows.getText(1)
                            val transition = try {
                                SavedTransition.read(key, Json.parseToJsonElement(raw))
                            } catch (_: RuntimeException) {
                                // Restrict recovery to parsing this row. Database failures still abort the transaction.
                                invalid.add(key)
                                continue
                            }
                            put(key, transition)
                        }
                    }
                }
                if (invalid.isNotEmpty()) {
                    // Keep the exact row even if the user later saves a new plan with the same key.
                    db.execute("CREATE TABLE IF NOT EXISTS invalid_transitions (pair_key TEXT NOT NULL, data TEXT NOT NULL)")
                    db.prepare("INSERT INTO invalid_transitions SELECT pair_key,data FROM transitions WHERE pair_key=?").use { copy ->
                        db.prepare("DELETE FROM transitions WHERE pair_key=?").use { remove ->
                            for (key in invalid) {
                                copy.bindText(1, key)
                                copy.step()
                                copy.reset()
                                remove.bindText(1, key)
                                remove.step()
                                remove.reset()
                            }
                        }
                    }
                    onInvalid(invalid.size)
                }
                saved
            }
        }

    fun update(changes: Map<String, SavedTransition>, removed: Set<String>) {
        if (changes.isEmpty() && removed.isEmpty()) return
        check(Files.isRegularFile(file)) { "曲对库已移除，请重新启用插件" }
        PluginDatabase.open(file).use { db ->
            db.transaction {
                db.prepare("DELETE FROM transitions WHERE pair_key=?").use { delete ->
                    for (key in removed) {
                        delete.bindText(1, key)
                        delete.step()
                        delete.reset()
                    }
                }
                db.write(changes)
            }
        }
    }

    private fun SQLiteConnection.write(changes: Map<String, SavedTransition>) {
        prepare("""
            INSERT INTO transitions(pair_key,data) VALUES (?,?)
            ON CONFLICT(pair_key) DO UPDATE SET data=excluded.data
        """.trimIndent()).use { row ->
            for ((key, transition) in changes) {
                row.bindText(1, key)
                row.bindText(2, transition.json().toString())
                row.step()
                row.reset()
            }
        }
    }

    companion object {
        fun readExport(path: Path): Map<String, SavedTransition> {
            val bytes = Files.newInputStream(path).use { it.readNBytes(16 * 1024 * 1024 + 1) }
            require(bytes.size <= 16 * 1024 * 1024) { "方案文件超过 16 MiB" }
            val data = Json.parseToJsonElement(bytes.toString(Charsets.UTF_8).removePrefix("\uFEFF")).jsonObject
            val plans = when (val field = data["plans"]) {
                is JsonPrimitive -> Json.parseToJsonElement(field.content).jsonObject
                is JsonObject -> {
                    require(data["format"]?.jsonPrimitive?.content == "spw-automix-1") { "不支持的方案格式" }
                    field
                }
                else -> error("文件中没有曲对方案")
            }
            return plans.mapValues { (key, value) -> SavedTransition.read(key, value) }
        }

        fun export(file: Path, plans: Map<String, SavedTransition>) {
            val data = buildJsonObject {
                put("format", "spw-automix-1")
                put("plans", JsonObject(plans.mapValues { it.value.json() }))
            }.toString().toByteArray()
            require(data.size <= 16 * 1024 * 1024) { "方案数据超过 16 MiB" }
            require(!Files.exists(file)) { "文件已存在，请选择新文件名" }
            val temp = Files.createTempFile(file.toAbsolutePath().parent, "automix-", ".tmp")
            try {
                Files.write(temp, data)
                Files.move(temp, file)
            } finally {
                Files.deleteIfExists(temp)
            }
        }
    }
}

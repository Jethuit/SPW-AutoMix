package automix

import com.xuncorp.spw.workshop.api.config.ConfigHelper
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

internal fun archiveOldSettings(file: Path) {
    if (!Files.isRegularFile(file, NOFOLLOW_LINKS)) return
    try {
        val recovery = Files.createDirectories(file.parent.resolve("recovery"))
        var backup = recovery.resolve(file.fileName)
        var index = 0
        while (true) {
            try {
                Files.move(file, backup)
                return
            } catch (_: FileAlreadyExistsException) {
                index++
                backup = recovery.resolve("${file.fileName.toString().removeSuffix(".json")}-$index.json")
            }
        }
    } catch (failure: Exception) {
        System.err.println("AutoMix 旧配置已留在原处 · ${failure.message}")
    }
}

// Run before the first update check. A failed migration must not silently enable network checks.
internal fun loadUpdateSettings(config: ConfigHelper): ConfigHelper = synchronized(config) {
    val previous = config.getConfigPath().resolveSibling("updates.json")
    if (!Files.isRegularFile(previous, NOFOLLOW_LINKS)) return@synchronized config
    if (!config.get("updatesMigrated", false)) {
        val data = Json.parseToJsonElement(Files.readString(previous).removePrefix("\uFEFF")).jsonObject
        val enabled = data["enabled"]?.jsonPrimitive?.boolean ?: true
        val fields = listOf("lastAttempt", "retryNotBefore", "checkedAt", "lastRelease", "lastSeenVersion")
        val values = fields.associateWith { data[it]?.jsonPrimitive?.content.orEmpty() }
        try {
            config.set("updates.enabled", enabled)
            for ((key, value) in values) config.set("updates.$key", value)
            config.set("updatesMigrated", true)
            check(config.save() && config.reload() && config.get("updatesMigrated", false) &&
                config.get("updates.enabled", !enabled) == enabled &&
                values.all { (key, value) -> config.get("updates.$key", "-") == value }) {
                "更新设置迁移失败，旧配置已保留"
            }
        } catch (failure: Exception) {
            config.set("updatesMigrated", false)
            throw failure
        }
    }
    archiveOldSettings(previous)
    config
}

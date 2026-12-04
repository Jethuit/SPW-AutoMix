package automix

import androidx.compose.runtime.Composable
import androidx.compose.runtime.produceState
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.platform.Font
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime

internal class HostFont(symbols: HostSymbols) {
    private val config = symbols.resolve(symbols.named("com.xuncorp.voxzen.util.AppConfig"))
    private val configInstance = config.getField("INSTANCE")
    private val strategy = config.getMethod("getFontStrategy")
    private val customPath = config.getMethod("getCustomFontFilePath")
    private data class Source(val strategy: String, val file: Path? = null, val modified: FileTime? = null)
    private var cached: Pair<Source, FontFamily?>? = null

    @Composable
    fun family(inherited: FontFamily?): FontFamily? {
        if (inherited != null && inherited != FontFamily.Default) return inherited
        return produceState(inherited, this, inherited) {
            while (true) {
                value = withContext(Dispatchers.IO) {
                    runCatching {
                        val instance = configInstance.get(null)
                        val selection = (strategy.invoke(instance) as Enum<*>).name
                        val path = if (selection == "Custom") customPath.invoke(instance) as? String else null
                        load(selection, path)
                    }.getOrNull() ?: inherited
                }
                delay(1_000L)
            }
        }.value
    }

    @Synchronized
    fun load(selection: String, customPath: String?): FontFamily? {
        val source = when (selection) {
            "MiSansRegular" -> Source(selection)
            "Custom" -> {
                val file = Path.of(customPath?.takeIf(String::isNotBlank) ?: return null)
                if (!Files.isRegularFile(file)) return null
                Source(selection, file, Files.getLastModifiedTime(file))
            }
            else -> return FontFamily.Default
        }
        cached?.takeIf { it.first == source }?.let { return it.second }
        val family = runCatching {
            val bytes = if (source.file != null) {
                java.awt.Font.createFont(java.awt.Font.TRUETYPE_FONT, source.file.toFile())
                Files.readAllBytes(source.file)
            } else config.classLoader.getResourceAsStream(MISANS)?.use { it.readBytes() } ?: return null
            FontFamily(Font(identity = "automix-spw:$source", data = bytes))
        }.getOrNull()
        cached = source to family
        return family
    }

    private companion object {
        const val MISANS = "composeResources/voxzen.composeapp.generated.resources/font/misans.ttf"
    }
}

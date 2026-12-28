@file:OptIn(
    androidx.compose.runtime.InternalComposeApi::class,
    androidx.compose.ui.ExperimentalComposeUiApi::class,
    com.moriafly.salt.ui.UnstableSaltUiApi::class,
    com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class
)
package automix

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.moriafly.salt.ui.SaltColors
import com.moriafly.salt.ui.SaltConfigs
import com.moriafly.salt.ui.SaltShapes
import com.moriafly.salt.ui.SaltTextStyles
import com.moriafly.salt.ui.SaltTheme
import kotlinx.coroutines.*
import kotlin.math.*

/** Read the actual Salt composition locals in the existing Workshop page. */
internal data class Skin(
    val isDark: Boolean,
    val accent: Color,
    val onAccent: Color,
    val text: Color,
    val muted: Color,
    val background: Color,
    val surface: Color,
    val line: Color,
    val main: TextStyle,
    val sub: TextStyle,
    val cardShape: Shape,
    val pageBackground: Color = background,
    val popup: Color = surface,
    val success: Color = if (isDark) Color(0xFF34D399) else Color(0xFF10B981),
    val warning: Color = if (isDark) Color(0xFFFBBF24) else Color(0xFFF59E0B),
    val error: Color = if (isDark) Color(0xFFF87171) else Color(0xFFEF4444),
    val paragraph: TextStyle = sub,
    val largeTitle: TextStyle = main,
    val smallShape: Shape = RoundedCornerShape(8.dp),
    val largeShape: Shape = RoundedCornerShape(14.dp),
    val hover: Color = if (isDark) Color(0xFF383A40) else Color(0xFFE6E8EC),
    val selectedControl: Color = if (isDark) Color(0xFF3E414A) else Color.White
) {
    val type = EditorTypography(main, sub, paragraph)

    fun popupBackground(): Color {
        val base = if (isDark) Color(0xFF191D23) else Color.White
        return popup.compositeOver(background.compositeOver(base))
    }

    fun toSaltColors(): SaltColors = SaltColors(
        highlight = accent,
        text = text,
        subText = muted,
        background = background,
        subBackground = surface,
        popup = popupBackground(),
        stroke = line,
        onHighlight = onAccent,
        success = success,
        warning = warning,
        error = error
    )
}

/** Keep the player's font family and relative size. Compose applies display scaling separately. */
internal class EditorTypography(main: TextStyle, sub: TextStyle, paragraph: TextStyle) {
    private val scale = if (main.fontSize.isSp && main.fontSize.value > 0f) main.fontSize.value / 14f else 1f

    private fun TextStyle.tabularFeatures() =
        if (fontFeatureSettings.isNullOrBlank()) "tnum" else "$fontFeatureSettings, tnum"

    private fun TextStyle.sized(size: Int, height: Int, weight: FontWeight = FontWeight.Normal) = copy(
        fontSize = (size * scale).sp,
        lineHeight = (height * scale).sp,
        fontWeight = weight,
        fontFeatureSettings = tabularFeatures()
    )

    val dialogTitle = main.sized(20, 29, FontWeight.Bold)
    val libraryCount = main.sized(28, 34, FontWeight.Bold)
    val libraryPercent = main.sized(24, 32, FontWeight.SemiBold)
    val dialogSection = main.sized(15, 23, FontWeight.SemiBold)
    val playlistTitle = main.sized(16, 23, FontWeight.SemiBold)
    val sectionTitle = main.sized(14, 20, FontWeight.Medium)
    val body = main.sized(14, 20)
    val paragraphText = paragraph.sized(14, 22)
    val control = sub.sized(13, 18)
    val trackTitle = sub.sized(13, 18, FontWeight.Medium)
    val secondary = sub.sized(12, 17)
    // Preserve Workshop's caption size and any larger line height supplied by the host.
    private val hintSize = if (sub.fontSize.isSp && sub.fontSize.value > 0f) sub.fontSize.value else 12f * scale
    val settingHint = sub.copy(
        fontSize = hintSize.sp,
        fontFeatureSettings = sub.tabularFeatures(),
        lineHeight = maxOf(if (sub.lineHeight.isSp) sub.lineHeight.value else 0f, hintSize * 1.5f).sp
    )
    val number = sub.sized(12, 17, FontWeight.Medium)
    val badge = sub.sized(11, 15, FontWeight.Medium)
}

internal val LocalSkin = staticCompositionLocalOf<Skin> { error("Missing SPW theme") }

internal class HostSkin(symbols: HostSymbols) {
    private val theme = symbols.named("com.moriafly.salt.ui.SaltTheme")
    private val nativeTheme = if (theme.owner == "com/moriafly/salt/ui/SaltTheme") {
        symbols.resolve(theme).getField("INSTANCE").get(null)
    } else null
    private val configType = symbols.named("com.moriafly.salt.ui.SaltConfigs")
    private val colorType = symbols.named("com.moriafly.salt.ui.SaltColors")
    private val styleType = symbols.named("com.moriafly.salt.ui.SaltTextStyles")
    private val shapeType = symbols.named("com.moriafly.salt.ui.SaltShapes")

    private fun accessor(symbols: HostSymbols, type: HostType, name: String) = symbols.method(theme.method("主题 CompositionLocal") {
        if (nativeTheme != null) {
            it.isPublic && !it.isStatic && it.symbol.name == name &&
                it.symbol.descriptor == "(Landroidx/compose/runtime/Composer;I)${type.descriptor}"
        } else {
            it.isStatic && it.symbol.descriptor == "(Landroidx/compose/runtime/Composer;)${type.descriptor}" &&
                it.calls.any { call -> call.owner == "androidx/compose/runtime/Composer" && call.name == "consume" }
        }
    }.symbol)

    private fun getters(symbols: HostSymbols, type: HostType, result: String, vararg names: String): List<java.lang.reflect.Method> {
        val fields = if (nativeTheme == null) type.constructorProperties(*names) else emptyMap()
        return names.map { name ->
            val getter = "get" + name.replaceFirstChar { it.uppercaseChar() }
            symbols.method(type.method("主题属性读取 $name") {
                it.isPublic && !it.isStatic && it.symbol.descriptor == "()$result" &&
                    if (nativeTheme != null) it.symbol.name == getter || it.symbol.name.startsWith("$getter-")
                    else it.reads == listOf(fields.getValue(name))
            }.symbol)
        }
    }

    private val configs = accessor(symbols, configType, "getConfigs")
    private val colors = accessor(symbols, colorType, "getColors")
    private val styles = accessor(symbols, styleType, "getTextStyles")
    private val shapes = accessor(symbols, shapeType, "getShapes")
    private val isDarkFlag = symbols.method(configType.method("深色主题") {
        it.isPublic && !it.isStatic && it.symbol.descriptor == "()Z" && "isDarkTheme" in configType.original
    }.symbol)
    private val palette = getters(symbols, colorType, "J", "highlight", "text", "subText", "background", "subBackground",
        "popup", "stroke", "onHighlight", "success", "warning", "error")
    private val fonts = getters(symbols, styleType, "Landroidx/compose/ui/text/TextStyle;", "main", "sub", "paragraph", "largeTitle")
    private val shapeGetters = getters(symbols, shapeType, "Landroidx/compose/ui/graphics/Shape;", "small", "medium", "large")

    private fun themeValue(target: java.lang.reflect.Method, composer: Composer): Any =
        if (nativeTheme == null) target.invoke(null, composer) else target.invoke(nativeTheme, composer, 0)

    fun read(composer: Composer, target: SkinTarget, backdrop: WindowBackdrop): Skin {
        val cfg = themeValue(configs, composer)
        val c = themeValue(colors, composer)
        val s = themeValue(styles, composer)
        val sh = themeValue(shapes, composer)
        val p = palette.map { Color((it.invoke(c) as Long).toULong()) }
        val isDark = runCatching { isDarkFlag.invoke(cfg) as Boolean }.getOrElse {
            (p[4].red * 0.299f + p[4].green * 0.587f + p[4].blue * 0.114f) < 0.45f
        }
        val mainStyle = fonts[0].invoke(s) as TextStyle
        val subStyle = fonts[1].invoke(s) as TextStyle
        val paragraphStyle = runCatching { fonts[2].invoke(s) as TextStyle }.getOrDefault(subStyle)
        val largeTitleStyle = runCatching { fonts[3].invoke(s) as TextStyle }.getOrDefault(mainStyle)
        val smallShape = runCatching { shapeGetters[0].invoke(sh) as Shape }.getOrElse { RoundedCornerShape(8.dp) }
        val cardShape = runCatching { shapeGetters[1].invoke(sh) as Shape }.getOrElse { RoundedCornerShape(14.dp) }
        val largeShape = runCatching { shapeGetters[2].invoke(sh) as Shape }.getOrElse { RoundedCornerShape(14.dp) }
        // Match SPW's official light/dark card & control surface hierarchy while inheriting host accent/text/fonts.
        val pageBg = if (isDark) Color(0xFF232323) else Color(0xFFF8F8F8)
        val cardBg = if (isDark) Color(0xFF2A2A2A) else Color(0xFFFCFCFC)
        val controlBg = if (isDark) Color(0xFF32343A) else Color(0xFFEDEEF1)
        val strokeCol = if (isDark) Color(0xFF393B41) else Color(0xFFE7E8EC)
        val hoverCol = if (isDark) Color(0xFF383A40) else Color(0xFFE6E8EC)
        val selectedCtrl = if (isDark) Color(0xFF3E414A) else Color.White
        val base = Skin(
            isDark = isDark,
            accent = p[0],
            text = p[1],
            muted = p[2],
            background = controlBg,
            surface = cardBg,
            line = strokeCol,
            onAccent = p[7],
            main = mainStyle,
            sub = subStyle,
            cardShape = cardShape,
            pageBackground = pageBg,
            popup = p[5],
            success = p[8],
            warning = p[9],
            error = p[10],
            paragraph = paragraphStyle,
            largeTitle = largeTitleStyle,
            smallShape = smallShape,
            largeShape = largeShape,
            hover = hoverCol,
            selectedControl = selectedCtrl
        )
        val styled = materialSkin(base, backdrop)
        // Match Workshop's RoundedColumn and ItemDivider exactly, including their alpha.
        return if (target == SkinTarget.ModSettings) styled.copy(surface = p[4], line = p[6]) else styled
    }
}

internal enum class SkinTarget { Editor, Overlay, ModSettings }

internal fun fallbackSkin(dark: Boolean) = Skin(
    isDark = dark,
    accent = if (dark) Color(0xFF79B5FF) else Color(0xFF2777D8),
    text = if (dark) Color(0xFFEDEDEE) else Color(0xFF25272B),
    muted = if (dark) Color(0xFFA0A3AB) else Color(0xFF777B82),
    background = if (dark) Color(0xFF32343A) else Color(0xFFEDEEF1),
    surface = if (dark) Color(0xFF2A2A2A) else Color(0xFFFCFCFC),
    line = if (dark) Color(0xFF393B41) else Color(0xFFE7E8EC),
    onAccent = if (dark) Color(0xFF101923) else Color.White,
    main = TextStyle(fontSize = 14.sp),
    sub = TextStyle(fontSize = 12.sp),
    cardShape = RoundedCornerShape(14.dp),
    pageBackground = if (dark) Color(0xFF232323) else Color(0xFFF8F8F8),
    popup = if (dark) Color(0xFF2A2A2A) else Color(0xFFFCFCFC)
)

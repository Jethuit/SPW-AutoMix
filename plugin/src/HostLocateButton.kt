@file:OptIn(androidx.compose.runtime.InternalComposeApi::class)

package automix

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Composer
import androidx.compose.runtime.currentComposer
import androidx.compose.ui.Modifier

/** The host track list's GoToNowPlaying button and its glass source. */
internal class HostLocateButton(symbols: HostSymbols) {
    private val button = symbols.method(symbols.methods.filter { method ->
        method.isStatic && method.symbol.descriptor ==
            "(Lkotlin/jvm/functions/Function0;Landroidx/compose/ui/Modifier;Lcom/moriafly/salt/ui/ButtonAppearance;Landroidx/compose/runtime/Composer;II)V" &&
            method.strings.any { it.startsWith("com.xuncorp.voxzen.ui.screen.track.GoToNowPlaying (") }
    }.uniqueHost("宿主定位当前歌曲按钮").symbol)
    private val appearance = button.parameterTypes[2].getField("Glass").get(null)

    private val loader = button.declaringClass.classLoader
    private fun glassType(name: String) = Class.forName("com.moriafly.salt.ui.material.$name", false, loader)

    private val glassApi = glassType("GlassKt")
    private val sourceType = glassType("GlassSource")
    private val rememberSource = glassApi.getMethod("rememberGlassSource", Composer::class.java, Int::class.javaPrimitiveType)
    private val glassSource = glassApi.getMethod("glassSource", Modifier::class.java, sourceType)
    private val glass = glassApi.getMethod(
        "glass", Modifier::class.java, sourceType, RoundedCornerShape::class.java, glassType("GlassEffect"),
        glassType("GlassInteractionState"), Set::class.java, Boolean::class.javaPrimitiveType,
        Composer::class.java, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType
    )

    @Composable
    fun source(): Any = rememberSource.invoke(null, currentComposer, 0)

    fun capture(modifier: Modifier, source: Any): Modifier = glassSource.invoke(null, modifier, source) as Modifier

    @Composable
    fun Draw(modifier: Modifier, source: Any, onClick: () -> Unit) {
        // The host tooltip wraps the button. Keep the list's BoxScope alignment on its direct child.
        Box(modifier) {
            val defaultGlass = (1 shl 1) or (1 shl 2) or (1 shl 3) or (1 shl 4) or (1 shl 5)
            val surface = glass.invoke(null, Modifier, source, null, null, null, null, false, currentComposer, 0, defaultGlass)
            button.invoke(null, onClick, surface, appearance, currentComposer, 0, 0)
        }
    }
}

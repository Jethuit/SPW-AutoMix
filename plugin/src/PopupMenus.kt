@file:OptIn(
    androidx.compose.runtime.InternalComposeApi::class,
    com.moriafly.salt.ui.UnstableSaltUiApi::class
)

package automix

import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Composer
import androidx.compose.runtime.currentComposer
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import com.moriafly.salt.ui.Icon as SaltIcon
import com.moriafly.salt.ui.SaltTheme
import com.moriafly.salt.ui.Text as SaltText
import com.moriafly.salt.ui.icons.Check
import com.moriafly.salt.ui.icons.SaltIcons
import com.moriafly.salt.ui.popup.PopupActionMenu
import com.moriafly.salt.ui.popup.PopupMenu
import com.moriafly.salt.ui.popup.PopupMenuAnchor
import com.moriafly.salt.ui.popup.PopupMenuBackdrop
import com.moriafly.salt.ui.popup.popupMenuAnchor
import com.moriafly.salt.ui.popup.rememberPopupMenuAnchor

/** Bind the whole host menu API together. Older hosts use the bundled SaltUI menu and backdrop. */
private class HostMenus {
    private fun popupClass(name: String): Class<*> =
        Class.forName("com.moriafly.salt.ui.popup.$name", false, Composer::class.java.classLoader)

    private val anchor = popupClass("PopupMenuAnchor")
    private val style = popupClass("PopupMenuStyle")
    private val composer = Composer::class.java
    private val modifier = Modifier::class.java
    private val properties = PopupProperties::class.java
    private val position = PopupPositionProvider::class.java

    val backdrop = popupClass("PopupMenuBackdropKt").getMethod(
        "PopupMenuBackdrop", modifier, Boolean::class.javaPrimitiveType, Function3::class.java,
        composer, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType
    )
    val menu = popupClass("PopupMenuKt").getMethod(
        "PopupMenu-jDT_sJM", Boolean::class.javaPrimitiveType, Function0::class.java, modifier,
        Long::class.javaPrimitiveType, properties, style, anchor, position, Boolean::class.javaPrimitiveType,
        Function3::class.java, composer, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType
    )
    val actionMenu = popupClass("PopupActionMenuKt").getMethod(
        "PopupActionMenu-XcdEroU", Boolean::class.javaPrimitiveType, Function0::class.java, modifier, anchor,
        Long::class.javaPrimitiveType, properties, position, style, Function2::class.java, Function1::class.java,
        composer, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType
    )
    val rememberAnchor = popupClass("PopupMenuAnchorKt")
        .getMethod("rememberPopupMenuAnchor", composer, Int::class.javaPrimitiveType)
    val attachAnchor = popupClass("PopupMenuAnchorKt").getMethod("popupMenuAnchor", modifier, anchor)
    val openAnchor = anchor.getMethod("open", Function0::class.java)
    val addItem = popupClass("PopupMenuScope").getMethod(
        "item", Function2::class.java, Function0::class.java, modifier, Function2::class.java,
        Function2::class.java, Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType
    )
    val selectionMark = runCatching {
        popupClass("MenuCheckmarkKt").getMethod("MenuSelectionMark-ziNgDLE", Boolean::class.javaPrimitiveType,
            Float::class.javaPrimitiveType, composer, Int::class.javaPrimitiveType)
    }.getOrNull()
}

private val hostMenus by lazy { runCatching { HostMenus() }.getOrNull() }
private val menuProperties = PopupProperties(focusable = true, dismissOnBackPress = true, dismissOnClickOutside = true)
// Defaults keep the host's active glass style. Offset and unused positioning inputs also use defaults.
private const val menuDefaults = (1 shl 3) or (1 shl 5) or (1 shl 6)
private const val actionMenuDefaults = (1 shl 4) or (1 shl 6) or (1 shl 7) or (1 shl 8)

@Composable
internal fun AutoMixMenuBackdrop(modifier: Modifier, enabled: Boolean, content: @Composable BoxScope.() -> Unit) {
    val host = hostMenus
    if (host == null) PopupMenuBackdrop(modifier, enabled, content)
    else host.backdrop.invoke(null, modifier, enabled, content, currentComposer, 0, 0)
}

@Composable
internal fun AutoMixPopupMenu(
    onDismissRequest: () -> Unit,
    modifier: Modifier,
    popupPositionProvider: PopupPositionProvider,
    content: @Composable ColumnScope.() -> Unit
) {
    val host = hostMenus
    if (host == null) {
        PopupMenu(true, onDismissRequest, modifier, properties = menuProperties,
            popupPositionProvider = popupPositionProvider, scrollable = false, content = content)
    } else {
        host.menu.invoke(null, true, onDismissRequest, modifier, 0L, menuProperties, null, null,
            popupPositionProvider, false, content, currentComposer, 0, menuDefaults)
    }
}

internal class AutoMixMenuAnchor private constructor(internal val value: Any) {
    fun attach(modifier: Modifier): Modifier {
        val host = hostMenus
        return if (host == null) modifier.popupMenuAnchor(value as PopupMenuAnchor)
        else host.attachAnchor.invoke(null, modifier, value) as Modifier
    }

    fun open(onOpen: () -> Unit) {
        val host = hostMenus
        if (host == null) (value as PopupMenuAnchor).open(onOpen)
        else host.openAnchor.invoke(value, onOpen)
    }

    companion object {
        @Composable
        fun rememberAnchor(): AutoMixMenuAnchor {
            val host = hostMenus
            val anchor = if (host == null) rememberPopupMenuAnchor() else host.rememberAnchor.invoke(null, currentComposer, 0)
            return remember(anchor) { AutoMixMenuAnchor(checkNotNull(anchor)) }
        }
    }
}

internal data class MenuCommand(val label: String, val invoke: () -> Unit)

@Composable
internal fun AutoMixActionMenu(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    anchor: AutoMixMenuAnchor,
    commands: List<MenuCommand>
) {
    val host = hostMenus
    if (host == null) {
        PopupActionMenu(expanded, onDismissRequest, anchor = anchor.value as PopupMenuAnchor, properties = menuProperties) {
            commands.forEach { command -> item(text = { SaltText(command.label) }, onClick = command.invoke) }
        }
    } else {
        val items: (Any) -> Unit = { scope ->
            commands.forEach { command ->
                val title: @Composable () -> Unit = { SaltText(command.label) }
                host.addItem.invoke(scope, title, command.invoke, Modifier, null, null, true, true)
            }
        }
        host.actionMenu.invoke(null, expanded, onDismissRequest, Modifier, anchor.value, 0L, menuProperties,
            null, null, null, items, currentComposer, 0, actionMenuDefaults)
    }
}

@Composable
internal fun PopupSelectionMark(selected: Boolean, enabled: Boolean = true) {
    val size = 16.dp
    val nativeMark = hostMenus?.selectionMark
    if (nativeMark != null && enabled) {
        nativeMark.invoke(null, selected, size.value, currentComposer, 0)
    } else if (selected) {
        val colors = SaltTheme.colors
        SaltIcon(SaltIcons.Check, contentDescription = null, modifier = Modifier.size(size),
            tint = if (enabled) colors.text else colors.subText)
    } else {
        Spacer(Modifier.size(size))
    }
}

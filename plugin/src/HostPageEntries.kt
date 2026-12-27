@file:OptIn(androidx.compose.runtime.InternalComposeApi::class,
    com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class)

package automix

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.currentComposer
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.draw.DrawModifier
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import com.xuncorp.spw.workshop.api.hook.ComposableHook
import com.xuncorp.spw.workshop.api.hook.UiHookCall
import java.lang.reflect.Field
import java.lang.reflect.Method

internal val LocalHostPageEntries = staticCompositionLocalOf<HostPageEntries?> { null }

/** Keep SPW's state provider and its child composed. Only the outgoing drawing is suppressed. */
internal class HostPageEntries(
    val site: HostUiSite,
    private val content: Method,
    private val routeKey: Field,
) : ComposableHook() {
    private class Identity(val route: Any) {
        override fun equals(other: Any?) = other is Identity && route === other.route
        override fun hashCode() = System.identityHashCode(route)
    }

    class Entry(val route: Any) : DrawModifier {
        override fun ContentDrawScope.draw() {
            if (AutoMixNav.coveredEntry !== this@Entry) drawContent()
        }
    }

    private val mounted = mutableSetOf<Entry>()

    fun outgoing(previous: Any?, destination: Any?): Entry? {
        if (previous == null || destination == null || previous == destination) return null
        val covered = AutoMixNav.coveredEntry
        if (covered != null && covered in mounted && covered.route != destination) return covered
        return mounted.singleOrNull { it.route === previous }
    }

    @Composable
    override fun Content(call: UiHookCall) {
        val receiver = requireNotNull(call.thisObject)
        if (LocalHostPageEntries.current !== this) {
            content.invoke(receiver, currentComposer, 0)
            return
        }
        val route = requireNotNull(routeKey.get(receiver))
        val entry = remember(this, Identity(route)) { Entry(route) }
        DisposableEffect(entry) {
            mounted.add(entry)
            onDispose {
                mounted.remove(entry)
                AutoMixNav.releaseEntry(entry)
            }
        }
        // A nested navigator inside a page must not contribute to the outer navigation.
        CompositionLocalProvider(LocalHostPageEntries provides null) {
            Box(entry, propagateMinConstraints = true) {
                content.invoke(receiver, currentComposer, 0)
            }
        }
    }
}

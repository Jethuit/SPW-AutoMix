@file:OptIn(
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class,
    androidx.compose.ui.ExperimentalComposeUiApi::class,
    com.moriafly.salt.ui.UnstableSaltUiApi::class
)
package automix

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.moriafly.salt.ui.BasicButton
import com.moriafly.salt.ui.ButtonColors
import com.moriafly.salt.ui.ControlSize
import com.moriafly.salt.ui.Switcher

@Composable
internal fun dialogScrollbarStyle(): ScrollbarStyle {
    val skin = LocalSkin.current
    return ScrollbarStyle(
        minimalHeight = 24.dp,
        thickness = 7.dp,
        shape = RoundedCornerShape(4.dp),
        hoverDurationMillis = 150,
        unhoverColor = skin.muted.copy(alpha = 0.52f),
        hoverColor = skin.text.copy(alpha = 0.72f)
    )
}

@Composable
internal fun EditorDialog(
    title: String,
    close: () -> Unit,
    maxWidth: Dp = 520.dp,
    titleAction: (@Composable () -> Unit)? = null,
    footerStart: (@Composable () -> Unit)? = null,
    actions: @Composable () -> Unit,
    content: @Composable ColumnScope.() -> Unit
) {
    val skin = LocalSkin.current
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(
            Modifier.widthIn(max = maxWidth).fillMaxWidth().heightIn(max = 656.dp)
                .clip(skin.largeShape).background(skin.popupBackground())
                .border(1.dp, skin.line, skin.largeShape).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Row(Modifier.fillMaxWidth().heightIn(min = 34.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically) {
                BasicText(title, Modifier.weight(1f), style = skin.type.dialogTitle.copy(color = skin.text))
                titleAction?.invoke()
            }
            val scroll = rememberScrollState()
            val overflow = scroll.canScrollForward || scroll.canScrollBackward
            Box(Modifier.fillMaxWidth().weight(1f, fill = false)) {
                Column(
                    Modifier.fillMaxWidth().verticalScroll(scroll).padding(end = if (overflow) 14.dp else 0.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    content = content
                )
                if (overflow) {
                    Box(Modifier.matchParentSize()) {
                        VerticalScrollbar(
                            adapter = rememberScrollbarAdapter(scroll),
                            modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight(),
                            style = dialogScrollbarStyle()
                        )
                    }
                }
            }
            Box(Modifier.fillMaxWidth().height(1.dp).background(skin.line))
            DialogFooter(footerStart, actions)
        }
    }
}

@Composable
private fun DialogFooter(start: (@Composable () -> Unit)?, actions: @Composable () -> Unit) {
    FlowRow(
        Modifier.fillMaxWidth(),
        horizontalArrangement = if (start == null) Arrangement.End else Arrangement.SpaceBetween,
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        if (start != null) {
            FlowRow(Modifier.align(Alignment.CenterVertically).padding(end = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) { start() }
        }
        FlowRow(Modifier.align(Alignment.CenterVertically),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            verticalArrangement = Arrangement.spacedBy(8.dp)) { actions() }
    }
}

@Composable
internal fun DialogSectionTitle(title: String, trailing: (@Composable () -> Unit)? = null) {
    val skin = LocalSkin.current
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        BasicText(title, Modifier.weight(1f), style = skin.type.dialogSection.copy(color = skin.text))
        trailing?.invoke()
    }
}

@Composable
internal fun DialogSectionDivider() {
    Box(Modifier.fillMaxWidth().padding(vertical = 12.dp).height(1.dp).background(LocalSkin.current.line))
}

@Composable
internal fun DialogInfoRow(label: String, value: String, valueColor: Color = LocalSkin.current.text) {
    val skin = LocalSkin.current
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically) {
        BasicText(label, Modifier.weight(1f), style = skin.type.body.copy(color = skin.muted))
        BasicText(value, style = skin.type.body.copy(color = valueColor))
    }
}

@Composable
internal fun DialogSettingRow(
    title: String, checked: Boolean, enabled: Boolean = true, description: String? = null,
    change: (Boolean) -> Unit
) {
    val skin = LocalSkin.current
    Row(
        Modifier.fillMaxWidth().heightIn(min = 34.dp).alpha(if (enabled) 1f else 0.5f)
            .toggleable(checked, enabled = enabled, role = Role.Switch, onValueChange = change),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        if (description == null) Switcher(state = checked)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            BasicText(title, style = skin.type.body.copy(color = skin.text))
            if (description != null) Label(description, small = true)
        }
        if (description != null) Switcher(state = checked)
    }
}

internal enum class DialogButtonStyle { Normal, Primary, Tinted, Outline, Link, Danger }

@Composable
internal fun DialogButton(
    label: String,
    modifier: Modifier = Modifier,
    style: DialogButtonStyle = DialogButtonStyle.Normal,
    selected: Boolean? = null,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    val skin = LocalSkin.current
    val link = style == DialogButtonStyle.Link
    val outlined = style == DialogButtonStyle.Outline
    val tinted = style == DialogButtonStyle.Tinted || selected == true
    var hovered by remember { mutableStateOf(false) }
    val background = when {
        style == DialogButtonStyle.Primary -> skin.accent
        tinted -> skin.accent.copy(alpha = if (skin.isDark) 0.25f else 0.13f)
        hovered && enabled && LocalIndication.current !is FocusOnlyIndication -> skin.hover
        link || outlined -> Color.Transparent
        else -> skin.background
    }
    val text = when {
        !enabled -> skin.muted
        style == DialogButtonStyle.Primary -> skin.onAccent
        style == DialogButtonStyle.Danger -> skin.error
        tinted || link -> skin.accent
        else -> skin.text
    }
    BasicButton(
        onClick = onClick,
        modifier = modifier.heightIn(min = 34.dp)
            .onPointerEvent(PointerEventType.Enter) { hovered = true }
            .onPointerEvent(PointerEventType.Exit) { hovered = false }
            .semantics { if (selected != null) this.selected = selected },
        enabled = enabled,
        size = ControlSize.Small,
        shape = CircleShape,
        colors = ButtonColors(background, text, if (link || outlined) Color.Transparent else skin.background, skin.muted),
        border = if (outlined) BorderStroke(1.dp, skin.muted.copy(alpha = 0.42f)) else null,
        contentPadding = PaddingValues(horizontal = if (link) 8.dp else 16.dp, vertical = 6.dp)
    ) {
        BasicText(label, style = skin.type.control.copy(color = text,
            fontWeight = if (selected == true) FontWeight.SemiBold else FontWeight.Medium))
    }
}

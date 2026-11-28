@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class, com.moriafly.salt.ui.UnstableSaltUiApi::class)
package automix

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.PopupProperties
import com.moriafly.salt.ui.SaltTheme
import com.moriafly.salt.ui.popup.PopupMenu
import com.moriafly.salt.ui.popup.PopupMenuDefaults
import com.moriafly.salt.ui.popup.PopupMenuMaterial
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.Locale
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToInt

internal enum class WaveformBand(val key: String, val label: String) {
    Low("low", "低频"),
    Mid("mid", "中频"),
    High("high", "高频")
}

internal data class WaveformColorSet(
    val low: Int? = null,
    val mid: Int? = null,
    val high: Int? = null
) {
    operator fun get(band: WaveformBand): Int? = when (band) {
        WaveformBand.Low -> low
        WaveformBand.Mid -> mid
        WaveformBand.High -> high
    }

    fun withBand(band: WaveformBand, rgb: Int?): WaveformColorSet = when (band) {
        WaveformBand.Low -> copy(low = rgb)
        WaveformBand.Mid -> copy(mid = rgb)
        WaveformBand.High -> copy(high = rgb)
    }

    fun toJson(): JsonObject = buildJsonObject {
        low?.let { put("low", formatHexRgb(it)) }
        mid?.let { put("mid", formatHexRgb(it)) }
        high?.let { put("high", formatHexRgb(it)) }
    }

    companion object {
        fun fromJson(obj: JsonObject?): WaveformColorSet {
            if (obj == null) return WaveformColorSet()
            fun read(key: String) = obj[key]?.jsonPrimitive?.content?.let(::parseHexRgb)
            return WaveformColorSet(read("low"), read("mid"), read("high"))
        }
    }
}

internal data class WaveformColorOverrides(
    val light: WaveformColorSet = WaveformColorSet(),
    val dark: WaveformColorSet = WaveformColorSet()
) {
    fun forTheme(isDark: Boolean): WaveformColorSet = if (isDark) dark else light

    fun withBand(isDark: Boolean, band: WaveformBand, rgb: Int?): WaveformColorOverrides =
        if (isDark) copy(dark = dark.withBand(band, rgb)) else copy(light = light.withBand(band, rgb))

    fun toJsonString(): String = buildJsonObject {
        put("light", light.toJson())
        put("dark", dark.toJson())
    }.toString()

    companion object {
        fun read(raw: String): WaveformColorOverrides = runCatching {
            val root = Json.parseToJsonElement(raw).jsonObject
            WaveformColorOverrides(
                light = WaveformColorSet.fromJson(root["light"]?.jsonObject),
                dark = WaveformColorSet.fromJson(root["dark"]?.jsonObject)
            )
        }.getOrDefault(WaveformColorOverrides())
    }
}

internal fun rgbToColor(rgb: Int): Color = Color(0xFF000000L or (rgb.toLong() and 0xFFFFFFL))

internal fun colorToRgb(color: Color): Int {
    val r = (color.red * 255f).roundToInt().coerceIn(0, 255)
    val g = (color.green * 255f).roundToInt().coerceIn(0, 255)
    val b = (color.blue * 255f).roundToInt().coerceIn(0, 255)
    return (r shl 16) or (g shl 8) or b
}

internal fun formatHexRgb(rgb: Int): String = String.format(Locale.ROOT, "#%06X", rgb and 0xFFFFFF)

internal fun parseHexRgb(text: String): Int? {
    val clean = text.trim().removePrefix("#")
    if (clean.length != 6) return null
    return clean.toIntOrNull(16)?.let { it and 0xFFFFFF }
}

private fun hsvToRgb(h: Float, s: Float, v: Float): Int {
    val hue = ((h % 360f) + 360f) % 360f
    val sat = s.coerceIn(0f, 1f)
    val value = v.coerceIn(0f, 1f)
    val c = value * sat
    val sector = hue / 60f
    val x = c * (1f - abs((sector % 2f) - 1f))
    val m = value - c
    val (r1, g1, b1) = when (floor(sector).toInt()) {
        0 -> Triple(c, x, 0f)
        1 -> Triple(x, c, 0f)
        2 -> Triple(0f, c, x)
        3 -> Triple(0f, x, c)
        4 -> Triple(x, 0f, c)
        else -> Triple(c, 0f, x)
    }
    val r = ((r1 + m) * 255f).roundToInt().coerceIn(0, 255)
    val g = ((g1 + m) * 255f).roundToInt().coerceIn(0, 255)
    val b = ((b1 + m) * 255f).roundToInt().coerceIn(0, 255)
    return (r shl 16) or (g shl 8) or b
}

private fun rgbToHsv(rgb: Int): FloatArray {
    val r = ((rgb shr 16) and 0xFF) / 255f
    val g = ((rgb shr 8) and 0xFF) / 255f
    val b = (rgb and 0xFF) / 255f
    val max = maxOf(r, g, b)
    val min = minOf(r, g, b)
    val delta = max - min
    val h = when {
        delta < 1e-5f -> 0f
        max == r -> 60f * (((g - b) / delta) % 6f)
        max == g -> 60f * (((b - r) / delta) + 2f)
        else -> 60f * (((r - g) / delta) + 4f)
    }.let { if (it < 0f) it + 360f else it }
    val s = if (max < 1e-5f) 0f else delta / max
    return floatArrayOf(h, s, max)
}

private val hueSpectrum = listOf(
    Color(0xFFFF0000),
    Color(0xFFFFFF00),
    Color(0xFF00FF00),
    Color(0xFF00FFFF),
    Color(0xFF0000FF),
    Color(0xFFFF00FF),
    Color(0xFFFF0000)
)

private fun bandSwatches(band: WaveformBand): List<Int> = when (band) {
    WaveformBand.Low -> listOf(0x2563EB, 0x2442BC, 0x3563E2, 0x5B8DEF, 0x8CB3F4, 0x6366F1, 0x0EA5E9, 0x475569)
    WaveformBand.Mid -> listOf(0xF59E0B, 0xD97706, 0x8C5123, 0xE0863D, 0xEA580C, 0xA855F7, 0x10B981, 0x64748B)
    WaveformBand.High -> listOf(0xFFFFFF, 0xF5E4C8, 0xFFF4E0, 0xEFD6B0, 0xFDE047, 0xBAE6FD, 0xF472B6, 0x1E3A8A)
}

@Composable
internal fun WaveformColorLegend(
    lowColor: Color,
    midColor: Color,
    highColor: Color,
    customColors: WaveformColorSet,
    onPreviewColor: (WaveformBand, Int?) -> Unit,
    onCommitColor: (WaveformBand, Int?) -> Unit
) {
    val skin = LocalSkin.current
    val pageClosing = LocalAutoMixPageClosing.current
    var openBand by remember { mutableStateOf<WaveformBand?>(null) }
    LaunchedEffect(pageClosing) { if (pageClosing) openBand = null }

    Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
        BasicText("波形", style = SaltTheme.textStyles.sub.copy(color = SaltTheme.colors.subText))
        Spacer(Modifier.width(2.dp))
        val items = listOf(
            WaveformBand.Low to lowColor,
            WaveformBand.Mid to midColor,
            WaveformBand.High to highColor
        )
        for ((band, currentColor) in items) {
            val expanded = !pageClosing && openBand == band
            val pillShape = RoundedCornerShape(6.dp)
            var hovered by remember(band) { mutableStateOf(false) }
            Box {
                Row(
                    Modifier
                        .clip(pillShape)
                        .onPointerEvent(PointerEventType.Enter) { hovered = true }
                        .onPointerEvent(PointerEventType.Exit) { hovered = false }
                        .background(when {
                            expanded -> skin.accent.copy(alpha = if (skin.isDark) 0.22f else 0.12f)
                            hovered -> skin.hover
                            else -> Color.Transparent
                        })
                        .border(
                            if (expanded) 0.8.dp else 0.dp,
                            if (expanded) skin.accent.copy(alpha = 0.55f) else Color.Transparent,
                            pillShape
                        )
                        .clickable(role = Role.Button) { openBand = if (expanded) null else band }
                        .semantics { contentDescription = "调整${band.label}波形颜色" }
                        .padding(horizontal = 6.dp, vertical = 3.dp),
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        Modifier
                            .size(9.dp)
                            .background(currentColor, CircleShape)
                            .border(0.6.dp, skin.muted.copy(alpha = 0.48f), CircleShape)
                    )
                    BasicText(
                        band.label,
                        style = SaltTheme.textStyles.sub.copy(
                            color = if (expanded || hovered) skin.text else skin.muted,
                            fontWeight = if (expanded) FontWeight.Medium else FontWeight.Normal
                        ),
                        maxLines = 1
                    )
                }
                if (expanded) {
                    WaveformColorPickerPopup(
                        band = band,
                        currentColor = currentColor,
                        hasCustom = customColors[band] != null,
                        onDismiss = { openBand = null },
                        onPreview = { rgb -> onPreviewColor(band, rgb) },
                        onCommit = { rgb -> onCommitColor(band, rgb) }
                    )
                }
            }
        }
    }
}

@Composable
private fun WaveformColorPickerPopup(
    band: WaveformBand,
    currentColor: Color,
    hasCustom: Boolean,
    onDismiss: () -> Unit,
    onPreview: (Int?) -> Unit,
    onCommit: (Int?) -> Unit
) {
    val skin = LocalSkin.current
    val colors = SaltTheme.colors
    val subStyle = SaltTheme.textStyles.sub
    val density = LocalDensity.current
    val window = LocalWindowInfo.current.containerSize
    val position = remember(density) {
        with(density) { ParameterMenuPosition(6.dp.roundToPx(), 10.dp.roundToPx(), preferBelow = true) }
    }
    val popupWidth = with(density) {
        if (window.width > 0) (window.width.toDp() - 20.dp).coerceIn(1.dp, 244.dp) else 244.dp
    }

    val initialRgb = remember(band, skin.isDark) { colorToRgb(currentColor) }
    val initialHsv = remember(band, skin.isDark) { rgbToHsv(initialRgb) }
    var hue by remember(band, skin.isDark) { mutableStateOf(initialHsv[0]) }
    var sat by remember(band, skin.isDark) { mutableStateOf(initialHsv[1]) }
    var value by remember(band, skin.isDark) { mutableStateOf(initialHsv[2]) }
    var hexInput by remember(band, skin.isDark) { mutableStateOf(formatHexRgb(initialRgb)) }
    var pendingRgb by remember(band, skin.isDark) { mutableStateOf<Int?>(null) }

    val previewCb by rememberUpdatedState(onPreview)
    val commitCb by rememberUpdatedState(onCommit)

    fun applyHsv(newH: Float, newS: Float, newV: Float, commit: Boolean) {
        hue = ((newH % 360f) + 360f) % 360f
        sat = newS.coerceIn(0f, 1f)
        value = newV.coerceIn(0f, 1f)
        val rgb = hsvToRgb(hue, sat, value)
        hexInput = formatHexRgb(rgb)
        if (commit) {
            pendingRgb = null
            commitCb(rgb)
        } else {
            pendingRgb = rgb
            previewCb(rgb)
        }
    }

    fun applyRgb(rgb: Int, commit: Boolean) {
        val hsv = rgbToHsv(rgb)
        hue = hsv[0]
        sat = hsv[1]
        value = hsv[2]
        hexInput = formatHexRgb(rgb)
        if (commit) {
            pendingRgb = null
            commitCb(rgb)
        } else {
            pendingRgb = rgb
            previewCb(rgb)
        }
    }

    // Persist any in-flight drag color if the popup closes unexpectedly.
    DisposableEffect(band) {
        onDispose {
            pendingRgb?.let { commitCb(it) }
        }
    }

    PopupMenu(
        expanded = true,
        onDismissRequest = {
            pendingRgb?.let {
                pendingRgb = null
                commitCb(it)
            }
            onDismiss()
        },
        modifier = Modifier.width(popupWidth),
        properties = PopupProperties(focusable = true, dismissOnBackPress = true, dismissOnClickOutside = true),
        style = PopupMenuDefaults.style(material = PopupMenuMaterial.Glass),
        popupPositionProvider = position,
        scrollable = false
    ) {
        val activeRgb = hsvToRgb(hue, sat, value)
        val activeColor = rgbToColor(activeRgb)
        val pureHueColor = rgbToColor(hsvToRgb(hue, 1f, 1f))

        Column(
            Modifier.fillMaxWidth().padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(9.dp)
        ) {
            // Header: band name + current swatch + reset button
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    Modifier
                        .size(16.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .background(activeColor)
                        .border(0.6.dp, skin.muted.copy(alpha = 0.45f), RoundedCornerShape(4.dp))
                )
                BasicText(
                    "${band.label}颜色",
                    modifier = Modifier.weight(1f),
                    style = subStyle.copy(color = colors.text, fontWeight = FontWeight.Medium),
                    maxLines = 1
                )
                if (hasCustom) {
                    var resetHovered by remember { mutableStateOf(false) }
                    Box(
                        Modifier
                            .clip(RoundedCornerShape(5.dp))
                            .onPointerEvent(PointerEventType.Enter) { resetHovered = true }
                            .onPointerEvent(PointerEventType.Exit) { resetHovered = false }
                            .background(if (resetHovered) skin.hover else Color.Transparent)
                            .clickable(role = Role.Button) {
                                pendingRgb = null
                                commitCb(null)
                                onDismiss()
                            }
                            .padding(horizontal = 6.dp, vertical = 2.dp)
                    ) {
                        BasicText("恢复默认", style = subStyle.copy(color = colors.highlight, fontSize = 11.sp))
                    }
                }
            }

            // 2D Saturation / Brightness canvas
            val svShape = RoundedCornerShape(8.dp)
            Canvas(
                Modifier
                    .fillMaxWidth()
                    .height(124.dp)
                    .clip(svShape)
                    .border(0.6.dp, colors.stroke, svShape)
                    .pointerInput(band) {
                        awaitPointerEventScope {
                            while (true) {
                                val down = awaitFirstDown(requireUnconsumed = false)
                                down.consume()
                                fun updateFrom(pos: Offset, commit: Boolean) {
                                    if (size.width <= 0 || size.height <= 0) return
                                    val newS = (pos.x / size.width).coerceIn(0f, 1f)
                                    val newV = (1f - pos.y / size.height).coerceIn(0f, 1f)
                                    applyHsv(hue, newS, newV, commit)
                                }
                                updateFrom(down.position, commit = false)
                                var lastPos = down.position
                                while (true) {
                                    val event = awaitPointerEvent()
                                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                    lastPos = change.position
                                    change.consume()
                                    if (!change.pressed) {
                                        updateFrom(lastPos, commit = true)
                                        break
                                    }
                                    updateFrom(lastPos, commit = false)
                                }
                            }
                        }
                    }
            ) {
                drawRect(Brush.horizontalGradient(listOf(Color.White, pureHueColor)))
                drawRect(Brush.verticalGradient(listOf(Color.Transparent, Color.Black)))
                val cx = (sat * size.width).coerceIn(0f, size.width)
                val cy = ((1f - value) * size.height).coerceIn(0f, size.height)
                drawCircle(Color.Black.copy(alpha = 0.45f), radius = 6.5.dp.toPx(), center = Offset(cx, cy), style = Stroke(2.2.dp.toPx()))
                drawCircle(Color.White, radius = 6.dp.toPx(), center = Offset(cx, cy), style = Stroke(1.8.dp.toPx()))
            }

            // Hue slider bar
            val hueShape = CircleShape
            Canvas(
                Modifier
                    .fillMaxWidth()
                    .height(14.dp)
                    .clip(hueShape)
                    .border(0.6.dp, colors.stroke, hueShape)
                    .pointerInput(band) {
                        awaitPointerEventScope {
                            while (true) {
                                val down = awaitFirstDown(requireUnconsumed = false)
                                down.consume()
                                fun updateHue(x: Float, commit: Boolean) {
                                    if (size.width <= 0) return
                                    val newH = (x / size.width).coerceIn(0f, 1f) * 360f
                                    applyHsv(newH, sat, value, commit)
                                }
                                updateHue(down.position.x, commit = false)
                                var lastX = down.position.x
                                while (true) {
                                    val event = awaitPointerEvent()
                                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                    lastX = change.position.x
                                    change.consume()
                                    if (!change.pressed) {
                                        updateHue(lastX, commit = true)
                                        break
                                    }
                                    updateHue(lastX, commit = false)
                                }
                            }
                        }
                    }
            ) {
                drawRect(Brush.horizontalGradient(hueSpectrum))
                val hx = ((hue / 360f).coerceIn(0f, 1f) * size.width).coerceIn(6.dp.toPx(), size.width - 6.dp.toPx())
                val cy = size.height / 2f
                drawCircle(pureHueColor, radius = 5.5.dp.toPx(), center = Offset(hx, cy))
                drawCircle(Color.Black.copy(alpha = 0.35f), radius = 5.8.dp.toPx(), center = Offset(hx, cy), style = Stroke(2.dp.toPx()))
                drawCircle(Color.White, radius = 5.5.dp.toPx(), center = Offset(hx, cy), style = Stroke(1.6.dp.toPx()))
            }

            // Curated quick swatches
            val swatches = remember(band) { bandSwatches(band) }
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                for (swatchRgb in swatches) {
                    val selected = swatchRgb == activeRgb
                    Box(
                        Modifier
                            .size(22.dp)
                            .clip(CircleShape)
                            .background(rgbToColor(swatchRgb))
                            .border(
                                width = if (selected) 2.dp else 0.8.dp,
                                color = if (selected) colors.highlight else skin.muted.copy(alpha = 0.35f),
                                shape = CircleShape
                            )
                            .clickable(role = Role.Button) { applyRgb(swatchRgb, commit = true) }
                            .semantics { contentDescription = "选择颜色 ${formatHexRgb(swatchRgb)}" }
                    )
                }
            }

            // Hex input row
            val inputShape = SaltTheme.shapes.small
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                BasicText("HEX", style = subStyle.copy(color = colors.subText, fontSize = 11.sp))
                Box(
                    Modifier
                        .weight(1f)
                        .clip(inputShape)
                        .background(colors.background)
                        .border(0.6.dp, colors.stroke, inputShape)
                        .padding(horizontal = 8.dp, vertical = 5.dp)
                ) {
                    BasicTextField(
                        value = hexInput,
                        onValueChange = { raw ->
                            val filtered = raw.filter { it == '#' || it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }.take(7)
                            hexInput = filtered
                            parseHexRgb(filtered)?.let { rgb ->
                                val hsv = rgbToHsv(rgb)
                                hue = hsv[0]
                                sat = hsv[1]
                                value = hsv[2]
                                pendingRgb = null
                                commitCb(rgb)
                            }
                        },
                        modifier = Modifier.fillMaxWidth().semantics { contentDescription = "${band.label}十六进制颜色值" },
                        singleLine = true,
                        textStyle = subStyle.copy(color = colors.text, fontWeight = FontWeight.Medium),
                        cursorBrush = SolidColor(colors.highlight)
                    )
                }
            }
        }
    }
}

@file:OptIn(
    androidx.compose.runtime.InternalComposeApi::class,
    androidx.compose.ui.ExperimentalComposeUiApi::class,
    com.moriafly.salt.ui.UnstableSaltUiApi::class,
    com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class
)
package automix

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.Color
import kotlinx.coroutines.*
import kotlin.math.*

internal data class StagePalette(
    val wellBg: Color,
    val mixBg: Color,
    val mixTint: Color,
    val outsideDim: Color,
    val wellBorder: Color,
    val centerLine: Color,
    val mixEdge: Color,
    val beatGrid: Color,
    val barGrid: Color,
    val beatTick: Color,
    val downbeatTick: Color,
    val waveLow: Color,
    val waveMid: Color,
    val waveHigh: Color,
    val waveHighScale: Float,
    val curveVol: Color,
    val curveEq: Color,
    val curveFilter: Color,
    val curveEffect: Color,
    val snapCol: Color,
    val playhead: Color,
    val overviewBg: Color,
    val overviewPeak: Color,
    val overviewWin: Color,
    val overviewBorder: Color
)

internal fun stagePalette(skin: Skin, custom: WaveformColorSet = WaveformColorSet()): StagePalette {
    val material = skin.pageBackground.alpha < 1f
    val base = if (!skin.isDark) {
        StagePalette(
            wellBg = skin.background,
            mixBg = if (material) Color.White.copy(alpha = 0.24f) else Color(0xFFF9FAFC),
            mixTint = Color.Transparent,
            outsideDim = if (material) Color.White.copy(alpha = 0.36f) else skin.background.copy(alpha = 0.64f),
            wellBorder = skin.line,
            centerLine = skin.muted.copy(alpha = skin.muted.alpha * 0.22f),
            mixEdge = skin.accent.copy(alpha = 0.30f),
            beatGrid = skin.line.copy(alpha = skin.line.alpha * 0.72f),
            barGrid = skin.muted.copy(alpha = skin.muted.alpha * 0.28f),
            beatTick = Color(0xFF94A3B8),
            downbeatTick = Color(0xFF10B981),
            waveLow = Color(0xFF2563EB),
            waveMid = Color(0xFFF59E0B),
            waveHigh = Color(0xFFFFFFFF),
            waveHighScale = 0.25f,
            curveVol = Color(0xFF41ADDF),
            curveEq = Color(0xFFFFD035),
            curveFilter = Color(0xFFEF97FF),
            curveEffect = Color(0xFF64748B),
            snapCol = skin.accent,
            playhead = Color(0xFF10B981),
            overviewBg = skin.background,
            overviewPeak = Color(0xFF2563EB),
            overviewWin = skin.accent.copy(alpha = 0.14f),
            overviewBorder = skin.accent.copy(alpha = 0.72f)
        )
    } else {
        StagePalette(
            wellBg = if (material) Color(0x520C0E12) else Color(0xFF141519),
            mixBg = if (material) Color.White.copy(alpha = 0.06f) else Color(0xFF23252A),
            mixTint = Color.Transparent,
            outsideDim = if (material) Color(0x3D080A0D) else Color(0x7A0C0D10),
            wellBorder = skin.line,
            centerLine = Color(0x1FFFFFFF),
            mixEdge = Color(0x33FFFFFF),
            beatGrid = if (material) Color.White.copy(alpha = 0.08f) else Color(0xFF2E3138),
            barGrid = if (material) Color.White.copy(alpha = 0.18f) else Color(0xFF424650),
            beatTick = Color(0xFF9CA3AF),
            downbeatTick = Color(0xFF22C55E),
            waveLow = Color(0xFF2563EB),
            waveMid = Color(0xFFD97706),
            waveHigh = Color(0xFFF8FAFC),
            waveHighScale = 0.25f,
            curveVol = Color(0xFF41ADDF),
            curveEq = Color(0xFFFFD035),
            curveFilter = Color(0xFFEF97FF),
            curveEffect = Color(0xFF9CA3AF),
            snapCol = skin.accent,
            playhead = Color(0xFF22C55E),
            overviewBg = if (material) Color(0x470C0E12) else Color(0xFF191B20),
            overviewPeak = Color(0xFF2442BC),
            overviewWin = if (material) skin.accent.copy(alpha = 0.22f) else Color(0x1E56C2F0),
            overviewBorder = if (material) skin.accent.copy(alpha = 0.80f) else Color(0xA656C2F0)
        )
    }
    return base.copy(
        waveLow = custom.low?.let(::rgbToColor) ?: base.waveLow,
        waveMid = custom.mid?.let(::rgbToColor) ?: base.waveMid,
        waveHigh = custom.high?.let(::rgbToColor) ?: base.waveHigh
    )
}

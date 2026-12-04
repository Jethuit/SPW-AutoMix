package automix

import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import kotlin.math.ceil

internal class WaveformRaster {
    private val scope = CanvasDrawScope()
    private var image: ImageBitmap? = null

    fun render(density: Density, direction: LayoutDirection, size: Size, paint: DrawScope.() -> Unit): ImageBitmap {
        val width = ceil(size.width).toInt()
        val height = ceil(size.height).toInt()
        val bitmap = image?.takeIf { it.width == width && it.height == height }
            ?: ImageBitmap(width, height).also { image = it }
        scope.draw(density, direction, Canvas(bitmap), size) {
            drawRect(Color.Transparent, blendMode = BlendMode.Src)
            paint()
        }
        return bitmap
    }
}

internal fun Modifier.cacheWaveform(raster: WaveformRaster, paint: DrawScope.() -> Unit): Modifier = drawWithCache {
    if (size.width <= 0f || size.height <= 0f) {
        onDrawBehind {}
    } else {
        val bitmap = raster.render(this, layoutDirection, size, paint)
        onDrawBehind { drawImage(bitmap) }
    }
}

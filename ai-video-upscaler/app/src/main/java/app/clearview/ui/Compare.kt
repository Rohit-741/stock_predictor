package app.clearview.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import app.clearview.Comparison
import kotlin.math.min
import kotlin.math.roundToInt

/** Before and after on either side of a divider, with pinch to zoom. */
@Composable
fun CompareScreen(images: Comparison, close: () -> Unit) {
    BackHandler(onBack = close)
    val before = remember(images) { images.before.asImageBitmap() }
    val after = remember(images) { images.after.asImageBitmap() }
    var split by remember { mutableFloatStateOf(.5f) }
    var zoom by remember { mutableFloatStateOf(1f) }
    var pan by remember { mutableStateOf(Offset.Zero) }
    Column(Modifier.fillMaxSize().background(Color.Black).pointerInput(Unit) {}) {
        Row(Modifier.fillMaxWidth().padding(16.dp, 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Before", color = Color.White)
            Text("${before.width} × ${before.height}  →  ${after.width} × ${after.height}",
                Modifier.weight(1f), color = Color.LightGray, style = MaterialTheme.typography.bodySmall, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
            Text("After", color = Color.White)
        }
        Canvas(Modifier.weight(1f).fillMaxWidth().pointerInput(Unit) {
            detectTransformGestures { centroid, drag, change, _ ->
                val next = (zoom * change).coerceIn(1f, 16f)
                val centre = Offset(size.width / 2f, size.height / 2f)
                pan = if (next == 1f) Offset.Zero else (pan + centre - centroid) * (next / zoom) + centroid - centre + drag
                zoom = next
            }
        }) {
            val fit = min(size.width / after.width, size.height / after.height) * zoom
            val shown = IntSize((after.width * fit).roundToInt(), (after.height * fit).roundToInt())
            val at = IntOffset(((size.width - shown.width) / 2 + pan.x).roundToInt(), ((size.height - shown.height) / 2 + pan.y).roundToInt())
            val x = size.width * split
            clipRect(right = x) { drawImage(before, dstOffset = at, dstSize = shown, filterQuality = FilterQuality.High) }
            clipRect(left = x) { drawImage(after, dstOffset = at, dstSize = shown, filterQuality = FilterQuality.High) }
            drawLine(Color.White, Offset(x, 0f), Offset(x, size.height), 2.dp.toPx())
        }
        Slider(split, { split = it }, Modifier.padding(horizontal = 24.dp))
        Text("Pinch to zoom, use the slider to compare", Modifier.align(Alignment.CenterHorizontally), color = Color.LightGray, style = MaterialTheme.typography.bodySmall)
        TextButton(close, Modifier.align(Alignment.CenterHorizontally).padding(8.dp)) { Text("Close") }
    }
}

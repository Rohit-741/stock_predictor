package app.clearview.ui

import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.PlayerView
import app.clearview.MainViewModel
import app.clearview.ai.GpuGuard
import app.clearview.core.Engine
import app.clearview.core.Look
import app.clearview.core.Planner
import app.clearview.core.Preset
import app.clearview.export.ExportService
import kotlin.math.roundToInt

private class Adjustment(val label: String, val signed: Boolean, val get: (Look) -> Float, val set: Look.(Float) -> Look)

private val Groups = listOf(
    "Light" to listOf(
        Adjustment("Exposure", true, { it.exposure }) { copy(exposure = it) },
        Adjustment("Contrast", true, { it.contrast }) { copy(contrast = it) },
        Adjustment("Highlights", true, { it.highlights }) { copy(highlights = it) },
        Adjustment("Shadows", true, { it.shadows }) { copy(shadows = it) },
    ),
    "Colour" to listOf(
        Adjustment("Saturation", true, { it.saturation }) { copy(saturation = it) },
        Adjustment("Vibrance", true, { it.vibrance }) { copy(vibrance = it) },
        Adjustment("Warmth", true, { it.warmth }) { copy(warmth = it) },
        Adjustment("Tint", true, { it.tint }) { copy(tint = it) },
    ),
    "Detail" to listOf(
        Adjustment("Sharpness", false, { it.sharpness }) { copy(sharpness = it) },
        Adjustment("Clarity", true, { it.clarity }) { copy(clarity = it) },
        Adjustment("Noise reduction", false, { it.denoise }) { copy(denoise = it) },
        Adjustment("Vignette", false, { it.vignette }) { copy(vignette = it) },
        Adjustment("Film grain", false, { it.grain }) { copy(grain = it) },
    ),
)

@OptIn(UnstableApi::class)
@Composable
fun Editor(model: MainViewModel) {
    val video = model.video ?: return
    val context = LocalContext.current
    val start = rememberExportStarter { model.startExport() }
    Column(Modifier.fillMaxSize()) {
        Box(Modifier.fillMaxWidth().heightIn(max = 300.dp).aspectRatio(16 / 9f).background(Color.Black)) {
            AndroidView(
                { c -> PlayerView(c).apply { setShowNextButton(false); setShowPreviousButton(false); controllerAutoShow = false } },
                Modifier.fillMaxSize(), update = { it.player = model.player }, onRelease = { it.player = null },
            )
            Surface(
                Modifier.align(Alignment.TopEnd).padding(8.dp).pointerInput(Unit) {
                    awaitEachGesture {
                        awaitFirstDown()
                        model.showOriginal(true)
                        waitForUpOrCancellation()
                        model.showOriginal(false)
                    }
                },
                shape = RoundedCornerShape(50), color = Color.Black.copy(alpha = .6f),
            ) { Text("Hold for original", Modifier.padding(12.dp, 6.dp), style = MaterialTheme.typography.labelMedium, color = Color.White) }
        }

        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("${video.size} · ${format(video.fps)} fps · ${ExportService.duration(video.durationMs)}" + if (video.hdr) " · HDR, will be converted to SDR" else "",
                color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)

            Section("AI upscaling") {
                Chips(Engine.entries, model.engine, { it.label }) { model.engine = it }
                Text(model.engine.description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Label("Resolution")
                Chips(model.targets(), model.target, { it.label }) { model.target = it }
                if (model.engine == Engine.FAST && Planner.plan(video.width, video.height, model.target, Engine.FAST).modelAsset == null) {
                    Text("Fast has no effect at the original size. Choose a larger resolution or another mode.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
                OutlinedButton({ model.testFrame() }, Modifier.fillMaxWidth(), enabled = !model.testing) { Text("Test on this frame") }
                if (model.testing) Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                    Text("Enhancing one frame…", Modifier.weight(1f).padding(horizontal = 12.dp))
                    TextButton({ model.cancelTest() }) { Text("Cancel") }
                }
                if (remember(model.testing) { GpuGuard.isBlocked(context) }) Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("The GPU gave trouble earlier, so the slower CPU is used.", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                    TextButton({ model.retryGpu() }) { Text("Retry GPU") }
                }
            }

            if (model.multipliers().size > 1) Section("Smooth motion") {
                Chips(model.multipliers(), model.smooth, { if (it == 1) "Off" else "${format(video.fps * it)} fps" }) { model.smooth = it }
                Text("AI draws new in-between frames. Very fast or overlapping movement can look smeared.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }

            Section("Colour and detail") {
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button({ model.autoEnhance() }) { Text("Auto") }
                    Preset.entries.forEach { p ->
                        FilterChip(model.look == p.look, { model.updateLook(p.look) }, { Text(p.label) }, Modifier.align(Alignment.CenterVertically))
                    }
                }
                var group by remember { mutableIntStateOf(0) }
                PrimaryTabRow(group, containerColor = Color.Transparent) {
                    Groups.forEachIndexed { i, g -> Tab(group == i, { group = i }, text = { Text(g.first) }) }
                }
                Groups[group].second.forEach { a ->
                    val value = a.get(model.look)
                    Column {
                        Row {
                            Text(a.label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                            Text("${(value * 100).roundToInt()}", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Slider(value, { v ->
                            // Snaps to zero, which is hard to hit by hand otherwise.
                            model.updateLook(a.set(model.look, if (kotlin.math.abs(v) < .03f) 0f else v))
                        }, Modifier.height(36.dp).semantics { contentDescription = a.label }, valueRange = if (a.signed) -1f..1f else 0f..1f)
                    }
                }
            }

            if (video.durationMs > 1000) Section("Part to process") {
                val from = (model.range.start * video.durationMs).toLong()
                val to = (model.range.endInclusive * video.durationMs).toLong()
                RangeSlider(model.range, { r ->
                    if (r.endInclusive - r.start >= 500f / video.durationMs) {
                        val moved = if (r.start != model.range.start) r.start else r.endInclusive
                        model.range = r
                        model.seekTo(moved)
                    }
                })
                Text("${clock(from)} to ${clock(to)} · ${ExportService.duration(to - from)}",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }

        Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
            Column(Modifier.fillMaxWidth().padding(16.dp, 12.dp)) {
                val job = model.job()!!
                Text("${job.output} · ${format(job.fps * job.smooth)} fps · " +
                    (model.estimateMs()?.let { "about ${ExportService.duration(it)} to process" } ?: "test a frame to see how long it takes"),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(8.dp))
                Button(start, Modifier.fillMaxWidth(), enabled = !model.testing) { Text("Enhance video") }
            }
        }
    }
}

@Composable
private fun Section(title: String, content: @Composable ColumnScope.() -> Unit) = Column(
    Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(MaterialTheme.colorScheme.surfaceContainer).padding(16.dp),
    verticalArrangement = Arrangement.spacedBy(8.dp),
) {
    Text(title, style = MaterialTheme.typography.titleMedium)
    content()
}

@Composable
private fun Label(text: String) = Text(text, style = MaterialTheme.typography.labelLarge)

@Composable
private fun <T> Chips(items: List<T>, selected: T, label: (T) -> String, pick: (T) -> Unit) =
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        items.forEach { FilterChip(it == selected, { pick(it) }, { Text(label(it)) }) }
    }

private fun format(fps: Float) = if (kotlin.math.abs(fps - fps.roundToInt()) < .06f) "${fps.roundToInt()}" else "%.1f".format(fps)
private fun clock(ms: Long) = "%d:%04.1f".format(ms / 60000, ms % 60000 / 1000f)

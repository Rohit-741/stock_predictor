package app.clearview.ui

import android.Manifest
import android.content.Intent
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.clearview.MainViewModel
import app.clearview.export.ExportService
import app.clearview.export.ExportState

private val Colors = darkColorScheme(
    primary = Color(0xFF6FD6D0), onPrimary = Color(0xFF003735),
    primaryContainer = Color(0xFF0B5552), onPrimaryContainer = Color(0xFFB9F3EF),
    secondaryContainer = Color(0xFF24474A), onSecondaryContainer = Color(0xFFD3ECEC),
    background = Color(0xFF101418), surface = Color(0xFF101418),
    surfaceContainer = Color(0xFF1A2026), surfaceContainerHigh = Color(0xFF222A31),
    onSurface = Color(0xFFE3E8EC), onSurfaceVariant = Color(0xFFABB6BF), outline = Color(0xFF55616B),
)

@Composable
fun App(model: MainViewModel) = MaterialTheme(colorScheme = Colors) {
    val export by model.export.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(model.message) { model.message?.let { snackbar.showSnackbar(it); model.message = null } }
    Scaffold(snackbarHost = { SnackbarHost(snackbar) }) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            val state = export
            when {
                state !is ExportState.Idle -> ExportScreen(state) { model.finishExport() }
                model.video != null -> {
                    BackHandler { model.close() }
                    LaunchedEffect(Unit) { model.ensurePlayer() }
                    Editor(model)
                }
                else -> Welcome(model)
            }
            model.comparison?.let { CompareScreen(it) { model.comparison = null } }
        }
    }
}

@Composable
private fun Welcome(model: MainViewModel) {
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { it?.let(model::open) }
    Column(
        Modifier.fillMaxSize().padding(32.dp),
        verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("ClearView", style = MaterialTheme.typography.displaySmall)
        Spacer(Modifier.height(12.dp))
        Text(
            "Upscale videos to 4K, smooth out motion and improve colour. Everything runs on this phone.",
            textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(32.dp))
        if (model.loading) CircularProgressIndicator()
        else Button({ picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly)) }) { Text("Choose a video") }
    }
}

@Composable
fun rememberExportStarter(start: () -> Unit): () -> Unit {
    // The export works without this permission, only its notification stays hidden.
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { start() }
    return { if (Build.VERSION.SDK_INT >= 33) ask.launch(Manifest.permission.POST_NOTIFICATIONS) else start() }
}

@Composable
private fun ExportScreen(state: ExportState, close: () -> Unit) {
    val context = LocalContext.current
    Column(
        Modifier.fillMaxSize().padding(32.dp),
        verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        val muted = MaterialTheme.colorScheme.onSurfaceVariant
        when (state) {
            is ExportState.Running -> {
                val view = LocalView.current
                DisposableEffect(Unit) { view.keepScreenOn = true; onDispose { view.keepScreenOn = false } }
                Text("${(state.fraction * 100).toInt()}%", style = MaterialTheme.typography.displayLarge)
                Spacer(Modifier.height(16.dp))
                LinearProgressIndicator({ state.fraction }, Modifier.fillMaxWidth())
                Spacer(Modifier.height(16.dp))
                Text(state.remainingMs?.let { "About ${ExportService.duration(it)} left" } ?: "Working out how long this will take…")
                Spacer(Modifier.height(4.dp))
                Text("${state.frames} frames done in ${ExportService.duration(state.elapsedMs)}", color = muted)
                state.gpu?.let { Text(if (it) "Running on the GPU" else "Running on the CPU, which is slower", color = muted) }
                if (state.hot) {
                    Spacer(Modifier.height(16.dp))
                    Text("The phone is hot, so processing has slowed down to let it cool.", textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.error)
                }
                Spacer(Modifier.height(24.dp))
                Text("You can turn the screen off or use other apps. Keep the phone plugged in for long videos.", textAlign = TextAlign.Center, color = muted)
                Spacer(Modifier.height(24.dp))
                OutlinedButton({ ExportService.cancel(context) }) { Text("Cancel") }
            }
            is ExportState.Done -> {
                Text("Your video is ready", style = MaterialTheme.typography.headlineMedium)
                Spacer(Modifier.height(8.dp))
                Text("${state.size} · ${state.bytes / 1_000_000} MB · took ${ExportService.duration(state.elapsedMs)}", color = muted)
                Text("Saved in Movies/ClearView", color = muted)
                Spacer(Modifier.height(24.dp))
                fun send(action: String) = Intent(action).apply {
                    if (action == Intent.ACTION_VIEW) setDataAndType(state.uri, "video/mp4")
                    else { type = "video/mp4"; putExtra(Intent.EXTRA_STREAM, state.uri) }
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                Button({ runCatching { context.startActivity(send(Intent.ACTION_VIEW)) } }, Modifier.fillMaxWidth()) { Text("Play") }
                FilledTonalButton({ context.startActivity(Intent.createChooser(send(Intent.ACTION_SEND), null)) }, Modifier.fillMaxWidth()) { Text("Share") }
                TextButton(close, Modifier.fillMaxWidth()) { Text("Back to editing") }
            }
            is ExportState.Failed -> {
                Text("That didn't work", style = MaterialTheme.typography.headlineMedium)
                Spacer(Modifier.height(8.dp))
                Text(state.message, textAlign = TextAlign.Center, color = muted)
                Spacer(Modifier.height(24.dp))
                Button(close) { Text("Back to editing") }
            }
            ExportState.Idle -> Unit
        }
    }
}

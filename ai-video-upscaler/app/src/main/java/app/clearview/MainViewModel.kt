package app.clearview

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import android.util.Log
import androidx.annotation.OptIn
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.Player
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.VideoFrameProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.inspector.frame.FrameExtractor
import app.clearview.ai.GpuGuard
import app.clearview.core.AutoEnhance
import app.clearview.core.Engine
import app.clearview.core.Look
import app.clearview.core.Planner
import app.clearview.core.Target
import app.clearview.export.Encoders
import app.clearview.export.ExportJob
import app.clearview.export.ExportService
import app.clearview.export.ExportState
import app.clearview.export.VideoInfo
import app.clearview.export.effectsFor
import app.clearview.gl.Control
import app.clearview.gl.DenoiseEffect
import app.clearview.gl.GradeEffect
import app.clearview.gl.LiveLook
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class Comparison(val before: Bitmap, val after: Bitmap)

@OptIn(UnstableApi::class)
class MainViewModel(private val app: Application) : AndroidViewModel(app) {
    var video by mutableStateOf<VideoInfo?>(null); private set
    var loading by mutableStateOf(false); private set
    var message by mutableStateOf<String?>(null)

    var engine by mutableStateOf(Engine.FAST)
    var target by mutableStateOf(Target.UHD_4K)
    var smooth by mutableStateOf(1)
    var look by mutableStateOf(Look()); private set
    var range by mutableStateOf(0f..1f)

    var testing by mutableStateOf(false); private set
    var comparison by mutableStateOf<Comparison?>(null)
    /** Milliseconds per output frame, measured on this phone by the frame test. */
    private var speeds by mutableStateOf(mapOf<Triple<Engine, Target, Uri>, Long>())
    private var testControl: Control? = null
    private var testJob: Job? = null

    val export = ExportService.progress
    private val live = LiveLook()
    private val previewEffects = listOf<Effect>(DenoiseEffect(live), GradeEffect(live))

    var player by mutableStateOf<ExoPlayer?>(null); private set

    fun open(uri: Uri) {
        loading = true
        viewModelScope.launch {
            try {
                val info = withContext(Dispatchers.IO) { VideoInfo.read(app, uri) }
                releasePlayer()
                video = info
                engine = Planner.recommendedEngine(info.width, info.height)
                target = targets().last()
                smooth = 1
                range = 0f..1f
                updateLook(Look())
                createPlayer()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("ClearView", "Cannot open $uri", e)
                message = "This video could not be opened"
            } finally {
                loading = false
            }
        }
    }

    fun close() { cancelTest(); releasePlayer(); video = null }

    /** Output sizes that enlarge this video and that the phone can encode. */
    fun targets(): List<Target> {
        val v = video ?: return listOf(Target.SOURCE)
        return Target.entries.filter {
            val size = Planner.outputSize(v.width, v.height, it)
            it == Target.SOURCE || (size.width > v.width * 1.05 && Encoders.choose(size) != null)
        }
    }

    /** Frame-rate multipliers worth offering; beyond 120 fps no phone shows a difference. */
    fun multipliers(): List<Int> = listOf(1, 2, 4).filter { it == 1 || (video?.fps ?: 0f) * it <= 121f }

    fun updateLook(new: Look) {
        look = new
        live.look = new
        redraw()
    }

    fun showOriginal(on: Boolean) { live.bypass = on; redraw() }

    fun autoEnhance() {
        val v = video ?: return
        viewModelScope.launch {
            try {
                updateLook(withContext(Dispatchers.Default) { AutoEnhance.analyse(VideoInfo.samplePixels(app, v)) })
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                message = "Could not analyse this video"
            }
        }
    }

    fun job(): ExportJob? {
        val v = video ?: return null
        return ExportJob(v.uri, v.name, v.width, v.height, v.fps,
            (range.start * v.durationMs).toLong(), (range.endInclusive * v.durationMs).toLong(), engine, target, look, smooth)
    }

    /** Runs the current settings on the frame on screen. */
    fun testFrame() {
        val job = job()?.copy(smooth = 1) ?: return
        val position = player?.currentPosition ?: 0
        player?.pause()
        testing = true
        val control = Control(app).also { testControl = it }
        testJob = viewModelScope.launch {
            try {
                val before = extract(job.uri, emptyList(), position)
                val after = extract(job.uri, effectsFor(job, control), position)
                if (!control.cancelled) {
                    comparison = Comparison(before, after)
                    if (control.framesOut > 0) speeds = speeds + (Triple(job.engine, job.target, job.uri) to control.aiMillis / control.framesOut)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("ClearView", "Frame test failed", e)
                message = "The test failed: " + (generateSequence<Throwable>(e) { it.cause }.last().message ?: "unknown error")
            } finally {
                testing = false
            }
        }
    }

    fun cancelTest() { testControl?.cancelled = true; testJob?.cancel(); testing = false }

    private suspend fun extract(uri: Uri, effects: List<Effect>, positionMs: Long): Bitmap {
        val extractor = FrameExtractor.Builder(app, MediaItem.fromUri(uri)).setEffects(effects).build()
        try {
            val future = extractor.getFrame(positionMs)
            return suspendCancellableCoroutine { c ->
                future.addListener({
                    try { c.resume(future.get().bitmap) } catch (e: Exception) { c.resumeWithException(e.cause ?: e) }
                }, { it.run() })
            }
        } finally {
            extractor.close()
        }
    }

    /** Expected export time, once a frame test has measured this phone's speed at these settings. */
    fun estimateMs(): Long? {
        val j = job() ?: return null
        val perFrame = speeds[Triple(j.engine, j.target, j.uri)] ?: return null
        return (j.durationMs / 1000.0 * j.fps * j.smooth * perFrame).toLong()
    }

    fun startExport() {
        val j = job() ?: return
        releasePlayer() // frees its decoder and memory
        ExportService.start(app, j)
    }

    fun finishExport() { ExportService.dismiss(); createPlayer() }

    fun retryGpu() { GpuGuard.reset(app); message = "The GPU will be tried again" }

    private fun createPlayer() {
        val v = video ?: return
        if (player != null) return
        player = ExoPlayer.Builder(app).build().apply {
            setVideoEffects(previewEffects)
            setMediaItem(MediaItem.fromUri(v.uri))
            repeatMode = Player.REPEAT_MODE_ONE
            prepare()
        }
    }

    fun ensurePlayer() { if (export.value !is ExportState.Running) createPlayer() }

    fun seekTo(fraction: Float) { video?.let { player?.seekTo((fraction * it.durationMs).toLong()) } }

    private fun redraw() {
        val p = player ?: return
        if (!p.isPlaying) p.setVideoEffects(VideoFrameProcessor.REDRAW)
    }

    private fun releasePlayer() { player?.release(); player = null }

    override fun onCleared() { cancelTest(); releasePlayer() }
}

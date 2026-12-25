package app.clearview.export

import android.content.Context
import android.net.Uri
import android.view.Surface
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Effect
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.util.Clock
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.Codec
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultAssetLoaderFactory
import androidx.media3.transformer.DefaultDecoderFactory
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import app.clearview.core.Engine
import app.clearview.core.Look
import app.clearview.core.Planner
import app.clearview.core.Target
import app.clearview.gl.AiUpscaleEffect
import app.clearview.gl.Control
import app.clearview.gl.DenoiseEffect
import app.clearview.gl.GradeEffect
import app.clearview.gl.LiveLook
import app.clearview.gl.SmoothMotionEffect
import java.io.File

data class ExportJob(
    val uri: Uri, val name: String, val width: Int, val height: Int, val fps: Float,
    val startMs: Long, val endMs: Long,
    val engine: Engine, val target: Target, val look: Look,
    /** Frame rate multiplier: 1, 2 or 4. */
    val smooth: Int,
) {
    val durationMs get() = endMs - startMs
    val output get() = Planner.outputSize(width, height, target)
}

/** Everything that happens to a frame between decoder and encoder, in order. */
@OptIn(UnstableApi::class)
fun effectsFor(job: ExportJob, control: Control): List<Effect> {
    val live = LiveLook(job.look)
    return buildList {
        // First, so that in-between frames are made from the smaller source frames.
        if (job.smooth > 1) add(SmoothMotionEffect(job.smooth, control))
        add(DenoiseEffect(live))
        add(AiUpscaleEffect(job.engine, job.target, control))
        add(GradeEffect(live) { control.positionUs = it; control.framesOut++ })
    }
}

/** Wires a job into a Media3 Transformer. Call from the main thread. */
@OptIn(UnstableApi::class)
object Exporter {
    fun start(
        context: Context, job: ExportJob, file: File, control: Control,
        done: (ExportResult) -> Unit, failed: (ExportException) -> Unit,
    ): Transformer {
        val encoder = Encoders.choose(job.output) ?: error("This phone cannot record video at ${job.output}")
        val settings = VideoEncoderSettings.Builder()
            .setBitrate(Planner.bitrate(job.output, job.fps * job.smooth, encoder.hevc))
            .build()
        val transformer = Transformer.Builder(context)
            .setVideoMimeType(encoder.mime)
            .setEncoderFactory(DefaultEncoderFactory.Builder(context).setRequestedVideoEncoderSettings(settings).build())
            .setAssetLoaderFactory(DefaultAssetLoaderFactory(context, OneFrameAhead(DefaultDecoderFactory.Builder(context).build()), Clock.DEFAULT, null))
            // One frame may legitimately take many seconds.
            .setMaxDelayBetweenMuxerSamplesMs(C.TIME_UNSET)
            // Off, as Android may forward these statistics to Google.
            .setUsePlatformDiagnostics(false)
            .addListener(object : Transformer.Listener {
                override fun onCompleted(composition: Composition, exportResult: ExportResult) = done(exportResult)
                override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) = failed(exportException)
            })
            .build()

        val item = MediaItem.Builder().setUri(job.uri).setClippingConfiguration(
            MediaItem.ClippingConfiguration.Builder().setStartPositionMs(job.startMs).setEndPositionMs(job.endMs).build()
        ).build()
        val edited = EditedMediaItem.Builder(item).setEffects(Effects(emptyList(), effectsFor(job, control))).build()
        val composition = Composition.Builder(EditedMediaItemSequence.Builder(edited).build())
            .setHdrMode(Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL)
            .build()
        transformer.start(composition, file.path)
        return transformer
    }
}

/**
 * Limits decoding to one frame ahead of processing.
 *
 * At the end of a video, Media3 gives frames still queued inside Android 500 ms to turn up and then drops them.
 * That is plenty for ordinary effects, but here one frame can take seconds, which would cut off the ending.
 * With a single frame in flight nothing is ever queued.
 */
@OptIn(UnstableApi::class)
private class OneFrameAhead(private val factory: Codec.DecoderFactory) : Codec.DecoderFactory {
    override fun createForAudioDecoding(format: Format, logSessionId: android.media.metrics.LogSessionId?) =
        factory.createForAudioDecoding(format, logSessionId)

    override fun createForVideoDecoding(format: Format, outputSurface: Surface, requestSdrToneMapping: Boolean, logSessionId: android.media.metrics.LogSessionId?): Codec =
        Limited(factory.createForVideoDecoding(format, outputSurface, requestSdrToneMapping, logSessionId))

    private class Limited(private val codec: Codec) : Codec by codec {
        override fun getMaxPendingFrameCount() = 1
    }
}

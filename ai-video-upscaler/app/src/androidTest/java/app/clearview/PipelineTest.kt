package app.clearview

import android.graphics.Bitmap
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.media3.common.util.UnstableApi
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.clearview.core.Dimensions
import app.clearview.core.Engine
import app.clearview.core.Look
import app.clearview.core.Target
import app.clearview.export.ExportJob
import app.clearview.export.Exporter
import app.clearview.export.VideoInfo
import app.clearview.gl.Control
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/** Real exports, checked by decoding what was written. */
@RunWith(AndroidJUnit4::class)
@androidx.annotation.OptIn(UnstableApi::class)
class PipelineTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    /**
     * Media3 waits 20 s for late frames on emulators but only 500 ms on phones. Pretend to be a phone, so that
     * slow processing would lose the last frames here as well.
     */
    @Before fun behaveLikeAPhone() {
        val f = Build::class.java.getField("DEVICE")
        runCatching {
            f.isAccessible = true
            f.set(null, "phone")
        }.onFailure { Log.w("PipelineTest", "Could not change Build.DEVICE", it) }
        Log.i("PipelineTest", "device=${Build.DEVICE}")
    }

    @Test fun fastUpscaleKeepsEveryFrameAndAudio() {
        val (source, out) = export("landscape.mp4", Engine.FAST, 1, Look())
        assertEquals(Dimensions(1920, 1080), VideoInfo.read(context, Uri.fromFile(out)).size)
        assertEquals(times(source).size, times(out).size)
        assertTrue("audio kept", hasAudio(out))
        assertLooksLike(source, out, 100_000)
        assertLooksLike(source, out, 1_100_000)
    }

    @Test fun portraitStaysUprightWhileSmoothing() {
        val (source, out) = export("portrait.mp4", Engine.OFF, 2, Look())
        val size = VideoInfo.read(context, Uri.fromFile(out)).size
        assertEquals(Dimensions(1080, 1920), size)
        val t = times(out)
        assertEquals(times(source).size * 2 - 1, t.size)
        t.zipWithNext { a, b -> assertTrue("even spacing: ${b - a}", abs(b - a - 50_000) < 2_000) }
        assertLooksLike(source, out, 200_000)
        assertLooksLike(source, out, 250_000, tolerance = 14.0) // an in-between frame
    }

    @Test fun detailModelRunsOnDevice() {
        val (source, out) = export("landscape.mp4", Engine.DETAIL, 1, Look(denoise = .5f), endMs = 250, target = Target.SOURCE)
        assertEquals(times(source).count { it < 250_000 }, times(out).size)
        assertLooksLike(source, out, 0, tolerance = 14.0)
    }

    @Test fun monoLookRemovesColour() {
        val (_, out) = export("landscape.mp4", Engine.OFF, 1, Look(saturation = -1f, contrast = .3f), target = Target.SOURCE)
        for (p in thumbnail(out, 500_000)) {
            val r = p shr 16 and 255; val g = p shr 8 and 255; val b = p and 255
            assertTrue("$r $g $b", maxOf(r, g, b) - minOf(r, g, b) < 12)
        }
    }

    private fun export(asset: String, engine: Engine, smooth: Int, look: Look, endMs: Long = Long.MIN_VALUE, target: Target = Target.FULL_HD): Pair<File, File> {
        val source = File(context.cacheDir, asset)
        instrumentation.context.assets.open(asset).use { i -> source.outputStream().use { i.copyTo(it) } }
        val out = File(context.getExternalFilesDir(null), "$asset-$engine-$smooth-$target.mp4").apply { delete() }
        val info = VideoInfo.read(context, Uri.fromFile(source))
        val job = ExportJob(info.uri, info.name, info.width, info.height, info.fps, 0,
            if (endMs > 0) endMs else info.durationMs, engine, target, look, smooth)
        val latch = CountDownLatch(1)
        var error: Exception? = null
        val control = Control(context)
        instrumentation.runOnMainSync {
            Exporter.start(context, job, out, control, { latch.countDown() }, { error = it; latch.countDown() })
        }
        assertTrue("timed out after ${control.framesOut} frames", latch.await(12, TimeUnit.MINUTES))
        error?.let { throw it }
        Log.i("PipelineTest", "$asset $engine x$smooth: ${control.framesOut} frames, ${control.aiMillis} ms in networks, gpu=${control.usingGpu}")
        return source to out
    }

    private fun times(f: File): List<Long> {
        val e = MediaExtractor()
        e.setDataSource(f.path)
        e.selectTrack((0 until e.trackCount).first { e.getTrackFormat(it).getString(MediaFormat.KEY_MIME)!!.startsWith("video/") })
        val out = ArrayList<Long>()
        while (e.sampleTime >= 0) { out += e.sampleTime; e.advance() }
        e.release()
        return out.sorted()
    }

    private fun hasAudio(f: File): Boolean {
        val e = MediaExtractor()
        e.setDataSource(f.path)
        return (0 until e.trackCount).any { e.getTrackFormat(it).getString(MediaFormat.KEY_MIME)!!.startsWith("audio/") }.also { e.release() }
    }

    private fun thumbnail(f: File, timeUs: Long): IntArray {
        val r = MediaMetadataRetriever()
        r.setDataSource(f.path)
        val full = r.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST)!!.copy(Bitmap.Config.ARGB_8888, false)
        r.release()
        // Halve repeatedly for a proper average.
        var b = full
        while (b.width > 100 && b.height > 100) b = Bitmap.createScaledBitmap(b, b.width / 2, b.height / 2, true)
        b = Bitmap.createScaledBitmap(b, 32, 32, true)
        return IntArray(32 * 32).also { b.getPixels(it, 0, 32, 0, 0, 32, 32) }
    }

    /** Same picture, same way up, same colours. */
    private fun assertLooksLike(a: File, b: File, timeUs: Long, tolerance: Double = 9.0) {
        val x = thumbnail(a, timeUs); val y = thumbnail(b, timeUs)
        val diff = x.indices.sumOf { i -> listOf(0, 8, 16).sumOf { s -> abs((x[i] shr s and 255) - (y[i] shr s and 255)) } } / (x.size * 3.0)
        Log.i("PipelineTest", "${b.name} at $timeUs: mean difference $diff")
        assertTrue("mean difference $diff at $timeUs", diff < tolerance)
    }
}

package app.clearview.export

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.Transformer
import app.clearview.MainActivity
import app.clearview.R
import app.clearview.core.Dimensions
import app.clearview.core.Planner
import app.clearview.gl.Control
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

sealed interface ExportState {
    data object Idle : ExportState
    data class Running(
        val job: ExportJob, val fraction: Float = 0f, val frames: Int = 0, val elapsedMs: Long = 0,
        val remainingMs: Long? = null, val gpu: Boolean? = null, val hot: Boolean = false,
    ) : ExportState
    data class Done(val uri: Uri, val size: Dimensions, val bytes: Long, val elapsedMs: Long) : ExportState
    data class Failed(val message: String) : ExportState
}

/** Runs one export in the foreground so that it carries on with the screen off or another app open. */
@androidx.annotation.OptIn(UnstableApi::class)
class ExportService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var transformer: Transformer? = null
    private var control: Control? = null
    private var ticker: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var file: File? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            finish(ExportState.Idle)
            return START_NOT_STICKY
        }
        val type = if (Build.VERSION.SDK_INT >= 35) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
        else ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        notifications().createNotificationChannel(NotificationChannel(CHANNEL, "Video processing", NotificationManager.IMPORTANCE_LOW))
        startForeground(NOTIFICATION, progressNotification("Starting…", 0f), type)
        val job = pending.also { pending = null }
        if (job != null && transformer == null) begin(job) else if (transformer == null) stopSelf()
        return START_NOT_STICKY
    }

    private fun begin(job: ExportJob) {
        val control = Control(this).also { control = it }
        val started = SystemClock.elapsedRealtime()
        // Released in finish(); the limit only guards against a leak.
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ClearView:export").apply { acquire(24 * 3600_000L) }
        try {
            val folder = workFolder(this)
            folder.listFiles()?.forEach { it.delete() } // left over if a previous export was killed
            val needed = bytesNeeded(job)
            check(folder.usableSpace > needed) { "Not enough free storage: about ${needed / 1_000_000} MB is needed" }
            val out = File(folder, "export.mp4").also { file = it }
            transformer = Exporter.start(this, job, out, control,
                done = { result ->
                    scope.launch {
                        val state = try {
                            val uri = withContext(Dispatchers.IO) { publish(out, job.name) }
                            ExportState.Done(uri, Dimensions(result.width, result.height), out.length(), SystemClock.elapsedRealtime() - started)
                        } catch (e: Exception) {
                            Log.e(TAG, "Saving failed", e)
                            ExportState.Failed("The video was processed but could not be saved: ${e.message}")
                        }
                        finish(state)
                    }
                },
                failed = { e ->
                    Log.e(TAG, "Export failed", e)
                    finish(ExportState.Failed(describe(e)))
                })
        } catch (e: Exception) {
            Log.e(TAG, "Export could not start", e)
            finish(ExportState.Failed(describe(e)))
            return
        }
        ticker = scope.launch {
            var first: Pair<Long, Long>? = null // clock and video position when the first frame came out
            var tick = 0
            while (isActive) {
                val now = SystemClock.elapsedRealtime()
                val total = job.durationMs * 1000f
                val position = control.positionUs
                val fraction = (position / total).coerceIn(0f, 1f)
                if (first == null && control.framesOut > 0) first = now to position
                // Measured from the first frame on, as loading the networks would distort it.
                val remaining = first?.let { (clock, from) ->
                    if (position > from && now - clock > 3000) ((now - clock) * (total - position) / (position - from)).toLong() else null
                }
                state.value = ExportState.Running(job, fraction, control.framesOut, now - started, remaining, control.usingGpu, control.hot)
                if (tick++ % 4 == 0) notifications().notify(NOTIFICATION, progressNotification(
                    "${(fraction * 100).toInt()}%" + (remaining?.let { " · ${duration(it)} left" } ?: ""), fraction))
                delay(500)
            }
        }
    }

    private fun finish(result: ExportState) {
        ticker?.cancel()
        control?.cancelled = true
        transformer?.cancel()
        transformer = null
        control = null
        file?.delete()
        file = null
        wakeLock?.takeIf { it.isHeld }?.release()
        wakeLock = null
        state.value = result
        stopForeground(STOP_FOREGROUND_REMOVE)
        val text = when (result) {
            is ExportState.Done -> "Your video is ready"
            is ExportState.Failed -> result.message
            else -> null
        }
        if (text != null) notifications().notify(NOTIFICATION + 1, base().setContentTitle(text).setAutoCancel(true).build())
        stopSelf()
    }

    /** Android 15 and later limit how long this may run while the app is in the background. */
    override fun onTimeout(startId: Int, fgsType: Int) =
        finish(ExportState.Failed("Android stopped the export after 6 hours in the background. Keep ClearView open on screen, or process a shorter section."))

    override fun onDestroy() {
        if (transformer != null) finish(ExportState.Failed("Processing was stopped by Android"))
        scope.cancel()
        super.onDestroy()
    }

    private fun publish(from: File, name: String): Uri {
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name.substringBeforeLast('.') + "_clearview.mp4")
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/ClearView")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val uri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: error("Gallery is unavailable")
        try {
            contentResolver.openOutputStream(uri)!!.use { out -> from.inputStream().use { it.copyTo(out, 1 shl 20) } }
            contentResolver.update(uri, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) {
            contentResolver.delete(uri, null, null)
            throw e
        }
        return uri
    }

    private fun describe(e: Exception): String {
        val causes = generateSequence<Throwable>(e) { it.cause }.toList()
        return when {
            causes.any { it is OutOfMemoryError } -> "The phone ran out of memory. Try a lower output resolution."
            e is IllegalStateException && e.message != null -> e.message!!
            else -> "Processing failed: " + (causes.last().message ?: causes.last().javaClass.simpleName)
        }
    }

    private fun notifications() = getSystemService(NotificationManager::class.java)

    private fun base() = Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_notification)
        .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))

    private fun progressNotification(text: String, fraction: Float) = base()
        .setContentTitle("Enhancing video").setContentText(text).setOngoing(true).setOnlyAlertOnce(true)
        .setProgress(1000, (fraction * 1000).toInt(), fraction == 0f)
        .addAction(Notification.Action.Builder(null, "Cancel",
            PendingIntent.getService(this, 1, cancelIntent(this), PendingIntent.FLAG_IMMUTABLE)).build())
        .build()

    companion object {
        private const val TAG = "ExportService"
        private const val CHANNEL = "export"
        private const val NOTIFICATION = 1
        private const val ACTION_CANCEL = "cancel"
        private var pending: ExportJob? = null

        private val state = MutableStateFlow<ExportState>(ExportState.Idle)
        val progress: StateFlow<ExportState> = state

        private fun workFolder(c: Context) = File(c.getExternalFilesDir(null) ?: c.filesDir, "work").apply { mkdirs() }
        private fun cancelIntent(c: Context) = Intent(c, ExportService::class.java).setAction(ACTION_CANCEL)

        /** Room for the working file and the copy placed in the gallery. */
        fun bytesNeeded(job: ExportJob): Long {
            val hevc = Encoders.choose(job.output)?.hevc ?: true
            return Planner.bitrate(job.output, job.fps * job.smooth, hevc) / 8 * job.durationMs / 1000 * 2 + 50_000_000
        }

        fun start(context: Context, job: ExportJob) {
            if (state.value is ExportState.Running) return
            pending = job
            state.value = ExportState.Running(job)
            ContextCompat.startForegroundService(context, Intent(context, ExportService::class.java))
        }

        fun cancel(context: Context) { context.startService(cancelIntent(context)) }
        fun dismiss() { if (state.value !is ExportState.Running) state.value = ExportState.Idle }

        fun duration(ms: Long): String {
            val s = ms / 1000
            return when {
                s < 60 -> "${s}s"
                s < 3600 -> "${s / 60}m ${s % 60}s"
                else -> "${s / 3600}h ${s % 3600 / 60}m"
            }
        }
    }
}

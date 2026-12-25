package app.clearview.gl

import android.content.Context
import android.os.PowerManager

/** Lets the export service watch and stop the video pipeline, which runs on Media3's own thread. */
class Control(context: Context) {
    private val power = context.getSystemService(PowerManager::class.java)

    @Volatile var cancelled = false
    /** Presentation time of the newest finished frame. */
    @Volatile var positionUs = 0L
    @Volatile var framesOut = 0
    @Volatile var hot = false
        private set
    @Volatile var usingGpu: Boolean? = null
    /** Time spent in the networks, for the speed estimate. */
    @Volatile var aiMillis = 0L

    /** When the phone is overheating, rests as long as the last frame took so that it can cool down. */
    fun restIfHot(workMillis: Long) {
        hot = power.currentThermalStatus >= PowerManager.THERMAL_STATUS_SEVERE
        var left = if (hot) workMillis.coerceIn(200, 10_000) else 0
        while (left > 0 && !cancelled) { Thread.sleep(100); left -= 100 }
    }
}

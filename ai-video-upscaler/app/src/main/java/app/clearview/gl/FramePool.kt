package app.clearview.gl

import androidx.annotation.OptIn
import androidx.media3.common.GlObjectsProvider
import androidx.media3.common.GlTextureInfo
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.UnstableApi

/** A fixed set of reusable output textures. */
@OptIn(UnstableApi::class)
internal class FramePool(private val capacity: Int) {
    private val free = ArrayDeque<GlTextureInfo>()
    private val used = ArrayDeque<GlTextureInfo>()

    /** True when nothing is held downstream, including before the first use. */
    val isIdle get() = used.isEmpty()

    fun ensureSize(gl: GlObjectsProvider, width: Int, height: Int) {
        val current = free.firstOrNull() ?: used.firstOrNull()
        if (current != null && current.width == width && current.height == height) return
        release()
        repeat(capacity) { free += gl.createBuffersForTexture(GlUtil.createTexture(width, height, false), width, height) }
    }

    fun take(): GlTextureInfo = free.removeFirst().also { used += it }

    /** False if [texture] is not on loan from this pool. */
    fun giveBack(texture: GlTextureInfo): Boolean = used.remove(texture).also { if (it) free += texture }

    fun reclaimAll() { free += used; used.clear() }

    fun release() {
        (free + used).forEach { it.release() }
        free.clear(); used.clear()
    }
}

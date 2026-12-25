package app.clearview.export

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import app.clearview.core.Dimensions
import kotlin.math.max

data class VideoInfo(
    val uri: Uri, val name: String, val width: Int, val height: Int,
    val durationMs: Long, val fps: Float, val hdr: Boolean,
) {
    val size get() = Dimensions(width, height)

    companion object {
        /** Blocking. Throws if the file holds no readable video. */
        fun read(context: Context, uri: Uri): VideoInfo {
            val extractor = MediaExtractor()
            val retriever = MediaMetadataRetriever()
            try {
                extractor.setDataSource(context, uri, null)
                val f = (0 until extractor.trackCount).map(extractor::getTrackFormat)
                    .firstOrNull { it.getString(MediaFormat.KEY_MIME).orEmpty().startsWith("video/") }
                    ?: error("This file has no video track")
                retriever.setDataSource(context, uri)
                fun meta(key: Int) = retriever.extractMetadata(key)
                var w = meta(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toInt() ?: f.getInteger(MediaFormat.KEY_WIDTH)
                var h = meta(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toInt() ?: f.getInteger(MediaFormat.KEY_HEIGHT)
                if ((meta(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toInt() ?: 0) % 180 != 0) w = h.also { h = w }
                val duration = meta(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLong() ?: 0
                val frames = meta(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT)?.toInt() ?: 0
                val fps = when {
                    frames > 0 && duration > 0 -> frames * 1000f / duration
                    f.containsKey(MediaFormat.KEY_FRAME_RATE) -> f.getInteger(MediaFormat.KEY_FRAME_RATE).toFloat()
                    else -> 30f
                }.coerceIn(1f, 240f)
                val transfer = if (f.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) f.getInteger(MediaFormat.KEY_COLOR_TRANSFER) else 0
                val hdr = transfer == MediaFormat.COLOR_TRANSFER_HLG || transfer == MediaFormat.COLOR_TRANSFER_ST2084
                return VideoInfo(uri, name(context, uri), w, h, duration, fps, hdr)
            } finally {
                extractor.release()
                retriever.release()
            }
        }

        private fun name(context: Context, uri: Uri): String = runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            }
        }.getOrNull() ?: uri.lastPathSegment ?: "video"

        /** Blocking. Small ARGB samples from across the clip for automatic enhancement. */
        fun samplePixels(context: Context, info: VideoInfo): IntArray {
            val r = MediaMetadataRetriever()
            try {
                r.setDataSource(context, info.uri)
                val out = ArrayList<IntArray>()
                for (i in 1..5) {
                    val b = r.getScaledFrameAtTime(
                        info.durationMs * 1000 * i / 6, MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                        160, max(1, 160 * info.height / info.width),
                    ) ?: continue
                    val soft = b.copy(Bitmap.Config.ARGB_8888, false)
                    out += IntArray(soft.width * soft.height).also { soft.getPixels(it, 0, soft.width, 0, 0, soft.width, soft.height) }
                }
                return IntArray(out.sumOf { it.size }).also { all -> var o = 0; out.forEach { it.copyInto(all, o); o += it.size } }
            } finally {
                r.release()
            }
        }
    }
}

/** What this phone's video encoders can write. */
object Encoders {
    data class Choice(val mime: String, val hevc: Boolean)

    /** The best encoder able to write this size, or null if none can. */
    fun choose(size: Dimensions): Choice? {
        // Portrait video is encoded on its side with a rotation flag, so check the landscape size.
        val w = max(size.width, size.height)
        val h = minOf(size.width, size.height)
        return when {
            supports(MediaFormat.MIMETYPE_VIDEO_HEVC, w, h) -> Choice(MediaFormat.MIMETYPE_VIDEO_HEVC, true)
            supports(MediaFormat.MIMETYPE_VIDEO_AVC, w, h) -> Choice(MediaFormat.MIMETYPE_VIDEO_AVC, false)
            else -> null
        }
    }

    private fun supports(mime: String, w: Int, h: Int) =
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { c: MediaCodecInfo ->
            c.isEncoder && c.supportedTypes.any { it.equals(mime, true) } &&
                c.getCapabilitiesForType(mime).videoCapabilities?.isSizeSupported(w, h) == true
        }
}

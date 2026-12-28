package com.drzenith.kixtra.player

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.mediacodec.DefaultMediaCodecAdapterFactory
import androidx.media3.exoplayer.mediacodec.MediaCodecAdapter
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer
import androidx.media3.exoplayer.video.VideoRendererEventListener
import java.nio.ByteBuffer

/** The player's decoders, set up to keep up at high speeds and while other apps are busy. */
internal class KickRenderers(context: Context) : DefaultRenderersFactory(context) {
    // Feeding the decoders is as urgent as the player itself. By default these threads wait their
    // turn behind whatever app is in front of the floating window.
    private val codecs = DefaultMediaCodecAdapterFactory(
        context,
        { HandlerThread("Kixtra:CodecOut", Process.THREAD_PRIORITY_AUDIO) },
        { HandlerThread("Kixtra:CodecIn", Process.THREAD_PRIORITY_AUDIO) },
    )

    override fun getCodecAdapterFactory(): MediaCodecAdapter.Factory = codecs

    override fun buildVideoRenderers(
        context: Context,
        extensionRendererMode: Int,
        mediaCodecSelector: MediaCodecSelector,
        enableDecoderFallback: Boolean,
        eventHandler: Handler,
        eventListener: VideoRendererEventListener,
        allowedVideoJoiningTimeMs: Long,
        out: ArrayList<Renderer>,
    ) {
        out += VideoRenderer(
            MediaCodecVideoRenderer.Builder(context)
                .setCodecAdapterFactory(codecs)
                .setMediaCodecSelector(mediaCodecSelector)
                .setAllowedJoiningTimeMs(allowedVideoJoiningTimeMs)
                .setEnableDecoderFallback(enableDecoderFallback)
                .setEventHandler(eventHandler)
                .setEventListener(eventListener)
                .setMaxDroppedFramesToNotify(MAX_DROPPED_VIDEO_FRAME_COUNT_TO_NOTIFY),
        )
    }
}

/** Frames a second that are always kept when skipping some at high speed. */
private const val SMOOTH_FPS = 60

/**
 * Skips frames that wouldn't be seen before they reach the decoder.
 *
 * In most of Kick's 1080p60 (5 of 7 streams checked, Dec 2026) no other frame depends on about
 * 65% of them, and decoding costs half as much without those. At 4x that's 84 frames a second to
 * decode instead of 240. Media3 would decode them all, then throw most away.
 */
private class VideoRenderer(builder: Builder) : MediaCodecVideoRenderer(builder) {
    // Since the last keyframe (every 2s).
    private var seen = 0
    private var kept = 0

    override fun shouldDiscardDecoderInputBuffer(buffer: DecoderInputBuffer): Boolean {
        if (buffer.isKeyFrame) {
            seen = 0
            kept = 0
        }
        seen++
        val data = buffer.data
        val spare = !buffer.isKeyFrame && data != null &&
            codecInfo?.mimeType == MimeTypes.VIDEO_H264 && isSpareFrame(data)
        // Media3 then skips it by itself if it's going to be late, or is only decoded on the way
        // to where you seeked. (It doesn't look for these in Kick's kind of video files.)
        if (spare) buffer.addFlag(C.BUFFER_FLAG_NOT_DEPENDED_ON)
        if (super.shouldDiscardDecoderInputBuffer(buffer)) return true
        val fps = codecOperatingRate // the video's frame rate times the speed
        if (spare && fps > 2.1f * SMOOTH_FPS && kept * fps >= seen * SMOOTH_FPS) {
            buffer.clear()
            decoderCounters.skippedInputBufferCount++
            return true
        }
        kept++
        return false
    }

    /** For the quality being played, not the highest there is: the decoder runs no faster than it has to. */
    override fun getCodecOperatingRateV23(targetPlaybackSpeed: Float, format: Format, streamFormats: Array<Format>): Float =
        super.getCodecOperatingRateV23(
            targetPlaybackSpeed, format, if (format.frameRate > 0) arrayOf(format) else streamFormats,
        )
}

/** Whether an H.264 frame is one that no other frame is decoded from (its nal_ref_idc is 0). */
internal fun isSpareFrame(frame: ByteBuffer): Boolean {
    var i = 0
    val end = frame.position() - 3
    while (i < end) {
        if (frame.get(i) == 0.toByte() && frame.get(i + 1) == 0.toByte() && frame.get(i + 2) == 1.toByte()) {
            val header = frame.get(i + 3).toInt()
            if ((header and 0x1f) in 1..5) return (header and 0x60) == 0 // the first piece of picture
            i += 3
        }
        i++
    }
    return false
}

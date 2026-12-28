package com.drzenith.kixtra.player

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.Timeline
import androidx.media3.common.util.Clock
import androidx.media3.exoplayer.hls.playlist.DefaultHlsPlaylistParserFactory
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistParserFactory
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.chunk.MediaChunk
import androidx.media3.exoplayer.source.chunk.MediaChunkIterator
import androidx.media3.exoplayer.trackselection.AdaptiveTrackSelection
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import androidx.media3.exoplayer.upstream.BandwidthMeter
import androidx.media3.exoplayer.upstream.ParsingLoadable
import java.io.InputStream

/** Part of the connection a quality may use (Media3's default), so there's room for dips. */
private const val BANDWIDTH_FRACTION = 0.7f

/** Marks video downloaded in less quality because nobody was looking at it full size. */
private const val REASON_REDUCED = C.SELECTION_REASON_CUSTOM_BASE

/**
 * The smallest quality that still has the stream's full sound, or -1. Kick only re-encodes the
 * sound (to ~50 kbps) below 480p (checked across channels, Dec 2026).
 */
private fun soundQuality(formats: List<Format>): Int =
    formats.indices.filter { minOf(formats[it].width, formats[it].height) >= 480 }
        .minByOrNull { formats[it].bitrate } ?: -1

/** The best quality the floating window can show (720p), or -1. */
private fun floatingQuality(formats: List<Format>): Int =
    formats.indices.filter { minOf(formats[it].width, formats[it].height) in 480..720 }
        .maxByOrNull { formats[it].bitrate } ?: -1

/**
 * How far ahead a quality increase starts. Kick's segments are ~10s: asking for a full 10s (the
 * default) kept the first ~20s of a video at the starting quality; 8s still covers the longest a
 * good pick can take.
 */
private const val INCREASE_AHEAD_MS = 8_000L

/**
 * Decides which quality is downloaded next: Media3's adaptive choice (or the quality you picked),
 * plus three things it doesn't know:
 *  * Kick's sound comes inside the video, so with the picture off it would go on downloading
 *    1080p (~4 GB an hour) just to listen. 480p has the same sound for a sixth of that.
 *  * In the floating window more than 720p can't be seen. From 2x on, 480p (30 frames a second)
 *    already moves as smoothly as the screen shows it, for a ninth of the work of 1080p60, which
 *    the phone needs for the app you're using meanwhile.
 *  * At high speeds, "Auto" must stay within what the phone can decode: 1080p60 at 8x is 480
 *    frames a second.
 */
internal class QualityPicker(private val meter: BandwidthMeter) : ExoTrackSelection.Factory {
    /** Only the sound is used: "Audio only", or playing in the background. */
    @Volatile var soundOnly = false

    /** Playing in the floating window (picture-in-picture). */
    @Volatile var floating = false
    @Volatile var speed = 1f

    /** The fixed quality (height) the next video will start with; 0 = Auto. */
    @Volatile var startHeight = 0

    private val base = AdaptiveTrackSelection.Factory()

    override fun createTrackSelections(
        definitions: Array<out ExoTrackSelection.Definition?>,
        bandwidthMeter: BandwidthMeter,
        mediaPeriodId: MediaSource.MediaPeriodId,
        timeline: Timeline,
    ): Array<ExoTrackSelection?> {
        val out = base.createTrackSelections(definitions, bandwidthMeter, mediaPeriodId, timeline)
        return Array(definitions.size) { i ->
            val d = definitions[i]
            if (d != null && d.group.type == C.TRACK_TYPE_VIDEO && d.group.length > 1) Selection(d) else out[i]
        }
    }

    /**
     * The quality a new video will most likely start with. Listed first in its playlist, the
     * player loads that quality's segment list straight away instead of the 1080p one first.
     */
    fun likelyFirst(formats: List<Format>): Int {
        if (formats.isEmpty()) return -1
        val sound = soundQuality(formats)
        if (soundOnly && sound >= 0) return sound
        val lowest = formats.indices.minBy { formats[it].bitrate }
        val fits: (Format) -> Boolean = if (startHeight > 0) {
            { it.height <= startHeight }
        } else {
            val room = (meter.bitrateEstimate * BANDWIDTH_FRACTION / speed).toLong();
            { it.bitrate <= room && canDecode(it) }
        }
        return formats.indices.filter { fits(formats[it]) }.maxByOrNull { formats[it].bitrate } ?: lowest
    }

    private val decoder by lazy {
        runCatching { MediaCodecUtil.getDecoderInfo(MimeTypes.VIDEO_H264, false, false) }.getOrNull()
    }
    private val maxRates = java.util.concurrent.ConcurrentHashMap<Pair<Int, Int>, Float>()

    /** Can the phone decode this quality at the current speed? Only asked above 2x. */
    private fun canDecode(f: Format): Boolean {
        val speed = speed
        if (speed <= 2f || f.frameRate <= 0 || f.width <= 0) return true
        val max = maxRates.getOrPut(f.width to f.height) {
            runCatching { decoder?.getMaxSupportedFrameRate(f.width, f.height) }.getOrNull() ?: 0f
        }
        return max <= 0 || f.frameRate * speed <= max + 5 // (Media3 finds the limit to within 5 fps)
    }

    private inner class Selection(d: ExoTrackSelection.Definition) : AdaptiveTrackSelection(
        d.group,
        // The qualities for just the sound and the floating window have to be there even if one is picked.
        List(d.group.length, d.group::getFormat).let { all -> d.tracks.toList() + soundQuality(all) + floatingQuality(all) }
            .filter { it >= 0 }.distinct().toIntArray(),
        d.type,
        meter,
        INCREASE_AHEAD_MS,
        DEFAULT_MAX_DURATION_FOR_QUALITY_DECREASE_MS.toLong(),
        DEFAULT_MIN_DURATION_TO_RETAIN_AFTER_DISCARD_MS.toLong(),
        DEFAULT_MAX_WIDTH_TO_DISCARD,
        DEFAULT_MAX_HEIGHT_TO_DISCARD,
        BANDWIDTH_FRACTION,
        DEFAULT_BUFFERED_FRACTION_TO_LIVE_EDGE_FOR_QUALITY_INCREASE,
        emptyList(),
        Clock.DEFAULT,
    ) {
        // Indices here go from the highest bitrate to the lowest.
        private val formats = List(length()) { getFormat(it) }
        private val picked: Int? = d.tracks.singleOrNull()?.let(::indexOf)
        private val soundIndex = soundQuality(formats)
        private val floatingIndex = floatingQuality(formats)

        // Settled once per download decision, so every question about it gets the same answer.
        private var sound = false
        private var small = false
        private var best = 0

        override fun updateSelectedTrack(
            playbackPositionUs: Long,
            bufferedDurationUs: Long,
            availableDurationUs: Long,
            queue: List<MediaChunk>,
            mediaChunkIterators: Array<out MediaChunkIterator>,
        ) {
            super.updateSelectedTrack(playbackPositionUs, bufferedDurationUs, availableDurationUs, queue, mediaChunkIterators)
            sound = soundOnly && soundIndex >= 0
            small = floating && floatingIndex >= 0 && !sound
            best = when {
                sound || (small && speed >= 2f) -> soundIndex
                small -> floatingIndex
                // Never below 480p for this: every phone keeps up with that.
                else -> formats.indices.firstOrNull { it == soundIndex || canDecode(formats[it]) } ?: 0
            }
        }

        override fun getSelectedIndex(): Int = when {
            picked == null || sound -> maxOf(best, super.getSelectedIndex())
            small -> maxOf(best, picked)
            else -> picked
        }

        override fun getSelectionReason(): Int {
            val reason = super.getSelectionReason()
            return if (sound || small) REASON_REDUCED else if (reason == REASON_REDUCED) C.SELECTION_REASON_ADAPTIVE else reason
        }

        /** How much of the downloaded video to keep; the rest is downloaded again in better quality. */
        override fun evaluateQueueSize(playbackPositionUs: Long, queue: List<MediaChunk>): Int {
            if (soundOnly || floating) return queue.size
            // Back to full size: replace what was downloaded in less, except the next few seconds
            // (enough of them for [super] to agree to a better quality).
            val keepUs = maxOf(INCREASE_AHEAD_MS + 1_000f, 4_000 * speed) * 1_000
            val i = queue.indexOfFirst {
                it.trackSelectionReason == REASON_REDUCED && it.startTimeUs - playbackPositionUs > keepUs
            }
            if (i >= 0 && canBeat(indexOf(queue[i].trackFormat))) return i
            return if (picked != null || best > 0) queue.size else super.evaluateQueueSize(playbackPositionUs, queue)
        }

        private fun canBeat(index: Int): Boolean = when {
            picked != null -> picked < index
            else -> index > 0 &&
                formats[index - 1].bitrate <= meter.bitrateEstimate * BANDWIDTH_FRACTION / speed &&
                canDecode(formats[index - 1])
        }

        // Two selections of the same tracks with a different quality picked aren't the same.
        override fun equals(other: Any?): Boolean = super.equals(other) && (other as Selection).picked == picked
        override fun hashCode(): Int = super.hashCode()
    }
}

/**
 * Wraps Media3's HLS playlist parser for Kick's recordings.
 *
 * While [growing] is true, media playlists lose their "#EXT-X-ENDLIST" (and VOD type becomes
 * EVENT), so a still-growing VOD is played as a growing playlist: refreshed in the background,
 * seekable from the start.
 */
internal class KickPlaylistParserFactory(
    private val picker: QualityPicker,
    private val growing: () -> Boolean,
) : HlsPlaylistParserFactory {
    private val base = DefaultHlsPlaylistParserFactory()

    override fun createPlaylistParser(): ParsingLoadable.Parser<HlsPlaylist> = wrap(base.createPlaylistParser())

    override fun createPlaylistParser(
        multivariantPlaylist: HlsMultivariantPlaylist,
        previousMediaPlaylist: HlsMediaPlaylist?,
    ): ParsingLoadable.Parser<HlsPlaylist> = wrap(base.createPlaylistParser(multivariantPlaylist, previousMediaPlaylist))

    private fun wrap(parser: ParsingLoadable.Parser<HlsPlaylist>) = ParsingLoadable.Parser<HlsPlaylist> { uri, input ->
        val playlist = parser.parse(uri, if (growing()) withoutEnd(input) else input)
        if (playlist is HlsMultivariantPlaylist && isRecording(uri)) tuned(playlist) else playlist
    }

    private fun isRecording(uri: Uri) = uri.path?.contains("/media/hls/") == true

    private fun withoutEnd(input: InputStream): InputStream {
        val text = input.readBytes().toString(Charsets.UTF_8)
        if (!text.contains("#EXTINF")) return text.byteInputStream()
        return text.replace("#EXT-X-ENDLIST", "")
            .replace("#EXT-X-PLAYLIST-TYPE:VOD", "#EXT-X-PLAYLIST-TYPE:EVENT")
            .byteInputStream()
    }

    /**
     * Every segment of Kick's recordings starts with a full picture (450 checked across 18 streams
     * and all qualities, Dec 2026), but the playlist doesn't say so. Without knowing it, the player
     * downloads a segment twice each time the quality changes, and can't jump to a segment's start.
     */
    private fun tuned(p: HlsMultivariantPlaylist): HlsMultivariantPlaylist {
        val first = p.variants.getOrNull(picker.likelyFirst(p.variants.map { it.format }))
        return HlsMultivariantPlaylist(
            p.baseUri, p.tags, p.variants.sortedByDescending { it === first }, p.videos, p.audios, p.subtitles,
            p.closedCaptions, p.muxedAudioFormat, p.muxedCaptionFormats, true, p.variableDefinitions,
            p.sessionKeyDrmInitData, p.contentSteeringInfo,
        )
    }
}

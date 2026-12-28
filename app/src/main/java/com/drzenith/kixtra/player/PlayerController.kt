package com.drzenith.kixtra.player

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.TrackGroup
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.upstream.DefaultAllocator
import com.drzenith.kixtra.net.Http
import com.drzenith.kixtra.data.Channel
import com.drzenith.kixtra.data.Clip
import com.drzenith.kixtra.data.Store
import com.drzenith.kixtra.data.Video
import com.drzenith.kixtra.data.liveVideo
import com.drzenith.kixtra.net.KickApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import com.drzenith.kixtra.chat.ChatSource
import com.drzenith.kixtra.chat.LiveChat
import com.drzenith.kixtra.chat.ReplayChat
import com.drzenith.kixtra.chat.StreamEvents
import com.drzenith.kixtra.chat.parseKickTime
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

/** What is loaded in the player. */
sealed class Playable {
    abstract val channel: Channel

    data class Live(override val channel: Channel) : Playable()

    /**
     * A stream's video: a finished VOD, or the growing recording of a stream that's live right
     * now. [startAtLive] = open it at the live point (how live channels are watched), rather than
     * at a saved position.
     */
    data class Vod(
        override val channel: Channel,
        val video: Video,
        val startAtLive: Boolean = false,
    ) : Playable() {
        /** Still being recorded: the playlist keeps growing. */
        val growing: Boolean get() = video.isLive
    }

    data class ClipItem(override val channel: Channel, val clip: Clip) : Playable()

    /** VODs and clips get the speed control; live streams don't. */
    val seekable: Boolean get() = this !is Live
}

data class Quality(val label: String, val height: Int, val fps: Int, val group: TrackGroup, val index: Int)

/** Half of Kick's longest segment (12.5s): how far the nearest segment start can be. */
private const val SEGMENT_REACH_MS = 6_500L

/** Default live delay behind real time: past the worst lag measured across 16 streams (34-46s, Dec 2026). */
private const val LIVE_DELAY_MS = 50_000L
private const val LIVE_LAG_CAP_MS = 75_000L

/**
 * Owns the single ExoPlayer instance. The UI, PiP and the background MediaSession all share it,
 * so playback carries on when the app is in the background.
 */

class PlayerController(private val context: Context, private val store: Store) {
    private val tag = "PlayerController"
    private val scope = MainScope()

    private val dataSources = DefaultDataSource.Factory(
        context, OkHttpDataSource.Factory(Http.mediaClient).setUserAgent(Http.BROWSER_UA),
    )

    private val bandwidth = DefaultBandwidthMeter.getSingletonInstance(context)
    private val picker = QualityPicker(bandwidth)

    val player: ExoPlayer = ExoPlayer.Builder(
        context,
        // If a decoder fails to start, try the next one the device has.
        KickRenderers(context).setEnableDecoderFallback(true),
    )
        .setBandwidthMeter(bandwidth)
        .setTrackSelector(DefaultTrackSelector(context, picker))
        .setLoadControl(BufferControl())
        .setMediaSourceFactory(DefaultMediaSourceFactory(dataSources))
        // Keeps the CPU and Wi-Fi awake while playing with the screen off.
        .setWakeMode(C.WAKE_MODE_NETWORK)
        .setAudioAttributes(
            AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(),
            true,
        )
        .setHandleAudioBecomingNoisy(true)
        .setSeekBackIncrementMs(10_000)
        .setSeekForwardIncrementMs(10_000)
        .build()

    /**
     * While a stream is live, its playlist is treated as growing (EVENT) even if Kick marks it
     * finished: ExoPlayer re-checks it in the background and appends new parts without
     * interrupting playback. Turned off when the stream ends, so the playlist's end marker gets
     * through and the same video carries on as a normal VOD.
     */
    @Volatile private var stripEndList = false

    /** Playing the stream's recording link (permanent: live and after the stream ends). */
    private var permanentLink = false

    private val hlsFactory = HlsMediaSource.Factory(dataSources)
        .setPlaylistParserFactory(KickPlaylistParserFactory(picker) { stripEndList })

    private val connectivity = context.getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager

    /** Automatic speed change (catching up to live): don't save it as the user's speed. */
    private var autoSpeed = false

    /**
     * LIVE is a state, not a distance (like YouTube/Twitch): you're live after Go live, catching up
     * at >1x, or opening a live channel; any rewind or pause takes you out of it. The live point is
     * treated as the end: skipping past it snaps back to it.
     */
    val atLive = MutableStateFlow(false)

    // Where "live" is in a live VOD. Kick adds video to a live recording in batches (2-4 segments,
    // every ~20-50s), so the newest video trails real time by ~1s right after a batch and by up
    // to ~46s just before the next (measured Dec 2026). The live point is therefore a fixed delay
    // behind real time (the playlist's timestamps give it) that's deeper than the worst lag seen:
    // playing at 1x from there never reaches the end, wherever in the cycle you joined.

    /** Deepest lag of the newest video behind real time seen for this stream. */
    private var peakEndLagMs = 0L
    private var peakItem: Playable? = null

    /** How far the newest video trails real time (null if the playlist has no timestamps). */
    private fun endLagMs(): Long? {
        val off = player.currentLiveOffset // real time minus the current position's timestamp
        if (off == C.TIME_UNSET || player.duration <= 0) return null
        return off - (player.duration - player.currentPosition)
    }

    /** Learns how far behind real time the newest video gets (called a few times a second). */
    private fun trackEndLag(p: Playable) {
        if (peakItem != p) {
            peakItem = p
            peakEndLagMs = 0L
        }
        val lag = endLagMs() ?: return
        // Capped, so a playlist that stopped updating (no network) can't push live far back.
        if (lag in (peakEndLagMs + 1)..LIVE_LAG_CAP_MS) peakEndLagMs = lag
    }

    /** The live point as a delay behind real time. */
    private fun liveDelayMs(): Long = maxOf(LIVE_DELAY_MS, peakEndLagMs + 4_000)

    /** How far before the end of the playlist the live point is right now. */
    private fun liveEdgeOffsetMs(): Long {
        val endLag = endLagMs() ?: return LIVE_DELAY_MS
        return (liveDelayMs() - endLag).coerceAtLeast(4_000)
    }

    /** How far behind live a position is (0 = at the live point). */
    private fun behindLiveMs(positionMs: Long): Long = player.duration - positionMs - liveEdgeOffsetMs()

    val current = MutableStateFlow<Playable?>(null)
    val error = MutableStateFlow<String?>(null)
    /** One-off informational message for the player UI. */
    val notice = MutableStateFlow<String?>(null)
    val loading = MutableStateFlow(false)
    val speed = MutableStateFlow(1f)
    val isPlaying = MutableStateFlow(false)

    /** Player volume (0..1, remembered) and mute (not remembered). */
    val volume = MutableStateFlow(store.volume)
    val muted = MutableStateFlow(false)

    fun setVolume(v: Float) {
        val vol = v.coerceIn(0f, 1f)
        volume.value = vol
        muted.value = false
        store.volume = vol
        player.volume = vol
    }

    fun toggleMute() {
        muted.value = !muted.value
        // Unmuting from a slider at zero brings back an audible level.
        if (!muted.value && volume.value == 0f) volume.value = 0.5f
        player.volume = if (muted.value) 0f else volume.value
    }

    /** Where the video is on screen (window px), so PiP can grow out of / shrink into it. */
    val videoRect = MutableStateFlow<android.graphics.Rect?>(null)

    /** Display aspect ratio of the current video (width / height). */
    val videoAspect = MutableStateFlow(16f / 9f)

    /** Fires whenever a frame is first drawn on a (new) video surface; used for smooth hand-offs. */
    val firstFrame = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    /**
     * Chat for what's playing. It belongs to the video, not the player screen, so minimizing and
     * expanding reuse what's already loaded. Replaced (and the old one dropped) when the video changes.
     */
    val chat = MutableStateFlow<ChatSource?>(null)
    private var chatKey: Playable? = null

    /** Nobody sees chat in the background or next to the floating window: it reloads on return. */
    private var chatHidden = false
        set(hidden) {
            field = hidden
            syncChat()
        }

    fun syncChat() {
        val p = current.value
        val want = if (store.chatEnabled && !chatHidden && p != null && p.channel.id != 0L && p !is Playable.ClipItem) p else null
        if (want == chatKey && (want == null || chat.value != null)) return
        chat.value?.stop()
        chatKey = want
        chat.value = when (want) {
            is Playable.Live -> want.channel.chatroomId?.let { LiveChat(want.channel.id, it, scope) }
            is Playable.Vod -> parseKickTime(want.video.startTime)?.let { start ->
                ReplayChat(want.channel.id, start, scope) { player.currentPosition }
            }
            else -> null
        }?.also { it.start() }
    }
    val qualities = MutableStateFlow<List<Quality>>(emptyList())

    /** "Auto", "Audio only" or a quality label. */
    val selectedQuality = MutableStateFlow("Auto")

    private var loadJob: Job? = null
    private var refreshJob: Job? = null
    private var qualityAppliedForItem = false
    private var audioOnly = store.preferredQuality == -1
    private var inBackground = false
    private var lastRefreshAt = 0L

    init {
        player.volume = store.volume
        player.addListener(object : Player.Listener {
            override fun onTracksChanged(tracks: Tracks) = rebuildQualities(tracks)

            override fun onRenderedFirstFrame() {
                firstFrame.tryEmit(Unit)
            }

            override fun onVideoSizeChanged(videoSize: androidx.media3.common.VideoSize) {
                if (videoSize.width > 0 && videoSize.height > 0) {
                    videoAspect.value = videoSize.width * videoSize.pixelWidthHeightRatio / videoSize.height
                }
            }

            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int,
            ) {
                if (reason != Player.DISCONTINUITY_REASON_SEEK) return
                val p = current.value as? Playable.Vod ?: return
                if (!p.growing || player.duration <= 0) return
                val edge = liveEdgeOffsetMs()
                val newRemaining = player.duration - newPosition.positionMs
                when {
                    // Past the live point (the buffering zone): snap back to it.
                    newRemaining < edge - 500 -> {
                        player.seekTo((player.duration - edge).coerceAtLeast(0))
                        atLive.value = true
                    }
                    // (About) as close as live gets. Checked before the direction: the snap above also
                    // comes through here, as a small step back.
                    behindLiveMs(newPosition.positionMs) <= 3_000 -> atLive.value = true
                    newPosition.positionMs < oldPosition.positionMs -> atLive.value = false
                }
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                // Pausing means falling behind live.
                if (!playWhenReady) atLive.value = false
            }

            override fun onIsPlayingChanged(playing: Boolean) {
                isPlaying.value = playing
            }

            override fun onPlaybackParametersChanged(playbackParameters: PlaybackParameters) {
                speed.value = playbackParameters.speed
                picker.speed = playbackParameters.speed
                if (autoSpeed) {
                    autoSpeed = false
                    return
                }
                val cur = current.value
                // Opening a live channel starts at 1x; don't let that overwrite your VOD speed.
                if (cur?.seekable == true && !(cur is Playable.Vod && cur.startAtLive && playbackParameters.speed == 1f)) {
                    store.vodSpeed = playbackParameters.speed
                }
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_ENDED) onEnded()
            }

            override fun onPlayerError(e: PlaybackException) {
                Log.w(tag, "player error", e)
                val p = current.value
                if (e.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
                    player.seekToDefaultPosition()
                    player.prepare()
                    return
                }
                // While watching a stream, an error may mean it has ended. Kick's API can say "live"
                // for a little while after the stream stops, so a dead playlist (HTTP error) is
                // re-checked a few times.
                if ((p is Playable.Vod && p.growing) || p is Playable.Live) {
                    if (endJob?.isActive == true) return
                    val httpError = e.errorCode == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS ||
                        e.errorCode == PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND
                    endJob = scope.launch {
                        val over = streamEnded(p) || (httpError && confirmEnded(p))
                        if (over) onStreamOver(p) else if (current.value == p) handleError(e, p)
                    }
                    return
                }
                handleError(e, p)
            }
        })
        initLoops()
        watchNetwork()
        scope.launch { current.collect { syncEvents(it) } }
    }

    private fun handleError(e: PlaybackException, p: Playable?) {
        // Signed playlist URLs expire: try once more with a fresh one.
        if (p != null && isOnline() && System.currentTimeMillis() - lastRefreshAt > 20_000) {
            reload(keepPosition = true)
        } else {
            val offline = !isOnline() || e.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
                e.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT
            error.value = if (offline) "No connection" else "Playback error: ${e.errorCodeName}"
            resumeWhenOnline = offline && player.playWhenReady
        }
    }

    /** Playback stopped because the connection dropped: carry on by itself once it's back. */
    private var resumeWhenOnline = false

    private fun isOnline(): Boolean = runCatching { connectivity.activeNetwork != null }.getOrDefault(true)

    private fun watchNetwork() {
        runCatching {
            connectivity.registerDefaultNetworkCallback(object : android.net.ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: android.net.Network) {
                    scope.launch { onOnline() }
                }
            })
        }
    }

    internal suspend fun onOnline() {
        if (!resumeWhenOnline) return
        delay(1_000) // let the new network settle
        if (!resumeWhenOnline || error.value == null || current.value == null) return
        resumeWhenOnline = false
        reload(keepPosition = true)
    }

    // ---------- When the stream ends ----------
    // A stream's recording link is also its finished VOD's link. Watching from behind, the video
    // just carries on as a VOD; at the live point there's nothing left, so we say it's over.

    private var endJob: Job? = null

    /** Is the stream being watched over? (Kick says its video is no longer live.) */
    private suspend fun streamEnded(p: Playable): Boolean {
        if (stopSeenFor == p.channel.id) return true
        val id = when (p) {
            is Playable.Vod -> p.video.id
            is Playable.Live -> p.channel.live?.id
            else -> return false
        }
        return KickApi.isLive(p.channel, id) == false
    }

    /** Re-checks for ~15s (Kick's API lags the stream stopping). */
    private suspend fun confirmEnded(p: Playable): Boolean {
        repeat(3) {
            delay(5_000)
            if (current.value != p) return false
            if (streamEnded(p)) return true
        }
        return false
    }

    /** The stream that was playing has ended (shown instead of the video). */
    val ended = MutableStateFlow<String?>(null)

    /** Channel id whose "stream stopped" event we saw (live events socket). */
    @Volatile private var stopSeenFor = 0L
    /** Raid seen for the watched channel: target slug + when. */
    private var raid: Pair<String, Long>? = null
    private var events: StreamEvents? = null
    private var eventsFor = 0L

    /** At (or close to) the live point, as opposed to watching the live VOD from behind. */
    private fun nearLive(p: Playable): Boolean = when (p) {
        is Playable.Live -> true
        is Playable.Vod -> p.growing && (atLive.value ||
            behindLiveMs(player.currentPosition) < 60_000)
        else -> false
    }

    /** Stream over: at live, say so (or follow the raid); from behind, carry on in the VOD. */
    private suspend fun onStreamOver(p: Playable) {
        if (current.value != p || ended.value != null) return
        if (p is Playable.Vod && !nearLive(p)) {
            finishStream(p)
            return
        }
        if (followRaid(p)) return
        Log.i(tag, "stream ended")
        saveProgress()
        refreshJob?.cancel()
        clearThumbs()
        player.stop()
        loading.value = false
        error.value = null
        notice.value = null
        ended.value = "Stream ended"
        // A raid announced just after the stream stopped still gets followed.
        delay(20_000)
        if (current.value == p) followRaid(p)
    }

    /**
     * Watching from behind when the stream ended: the same video carries on as the finished VOD
     * (no longer live: no LIVE / Go live, channel shown offline), without reloading.
     */
    private fun finishStream(p: Playable.Vod) {
        Log.i(tag, "stream ended; continuing as a VOD")
        val done = p.copy(channel = p.channel.copy(live = null), video = p.video.copy(isLive = false), startAtLive = false)
        current.value = done
        if (chatKey == p) chatKey = done // same video: keep its chat replay running
        atLive.value = false
        notice.value = "Stream ended"
        if (permanentLink) {
            // The recording link gains its end marker on its next refresh.
            stripEndList = false
            if (player.playerError != null) player.prepare()
        } else {
            // A signed playlist stops working with the stream: switch to the VOD's link.
            reload(keepPosition = true)
        }
    }

    /** Follows a recent raid from [p]'s channel into the raided stream, if that's on. */
    private fun followRaid(p: Playable): Boolean {
        val (slug, at) = raid ?: return false
        if (!store.autoRaid || System.currentTimeMillis() - at > 5 * 60_000) return false
        if (current.value != p || !(nearLive(p) || ended.value != null)) return false
        raid = null
        Log.i(tag, "following raid to $slug")
        val from = p.channel.username
        playLive(slug)
        notice.value = "$from raided $slug"
        return true
    }

    /** Opens the VOD of a stream that just ended, from the start (the "Stream ended" screen). */
    fun watchEndedVod() {
        val p = current.value ?: return
        val video = when (p) {
            is Playable.Vod -> p.video
            is Playable.Live -> p.channel.liveVideo()
            else -> null
        }
        if (video == null) {
            notice.value = "Couldn't find this stream's video"
            return
        }
        play(Playable.Vod(p.channel.copy(live = null), video.copy(isLive = false)), startAtMs = 0L)
    }

    /** Keeps a stream-events socket open for the live channel being watched. */
    private fun syncEvents(p: Playable?) {
        val want = p?.takeIf { (it is Playable.Live || (it is Playable.Vod && it.growing)) && it.channel.id != 0L }
        val id = want?.channel?.id ?: 0L
        if (id == eventsFor) return
        events?.stop()
        events = null
        eventsFor = id
        stopSeenFor = 0L
        raid = null
        if (want == null) return
        events = StreamEvents(
            want.channel.id, want.channel.slug, scope,
            onStreamStopped = {
                scope.launch {
                    stopSeenFor = want.channel.id
                    // At the live point only a few seconds are left: say it's over (or follow the
                    // raid). From behind, carry on as a VOD.
                    val cur = current.value ?: return@launch
                    if (cur.channel.id != want.channel.id) return@launch
                    if (nearLive(cur)) delay(3_000) // the raid notice usually arrives around the same time
                    onStreamOver(cur)
                }
            },
            onRaid = { slug ->
                scope.launch {
                    raid = slug to System.currentTimeMillis()
                    val cur = current.value ?: return@launch
                    if (cur.channel.id == want.channel.id) followRaid(cur)
                }
            },
        ).also { it.start() }
    }

    /** Each loop only runs while there's something it applies to (none when nothing plays). */
    private fun initLoops() {
        // While watching a stream: check now and then whether it has ended, and right away if
        // playback stalls.
        scope.launch {
            current.collectLatest { p ->
                if (!(p is Playable.Live || (p is Playable.Vod && p.growing))) return@collectLatest
                var lastCheck = System.currentTimeMillis()
                var stalledSince = 0L
                while (true) {
                    delay(5_000)
                    if (loading.value || ended.value != null) {
                        stalledSince = 0L
                        continue
                    }
                    val now = System.currentTimeMillis()
                    val stalled = player.playWhenReady && player.playbackState == Player.STATE_BUFFERING
                    stalledSince = if (stalled) (stalledSince.takeIf { it > 0 } ?: now) else 0L
                    val due = now - lastCheck > 90_000 || (stalledSince > 0 && now - stalledSince > 15_000)
                    if (due && endJob?.isActive != true) {
                        lastCheck = now
                        stalledSince = 0L
                        endJob = scope.launch { if (streamEnded(p)) onStreamOver(p) }
                    }
                }
            }
        }
        // Live VOD: track how it grows, and when catching up at >1x drop to 1x right before the
        // live point instead of stalling.
        scope.launch {
            current.collectLatest { p ->
                if (p !is Playable.Vod || !p.growing) {
                    atLive.value = false
                    return@collectLatest
                }
                while (true) {
                    delay(250)
                    if (player.duration <= 0) continue
                    trackEndLag(p)
                    val remaining = player.duration - player.currentPosition
                    val edge = liveEdgeOffsetMs()
                    // Above 4x, one check (plus the sped-up audio already queued) covers seconds of
                    // video: slow down that much earlier, so it doesn't overshoot into the end.
                    val early = ((player.playbackParameters.speed - 4f) * 750).toLong().coerceAtLeast(0)
                    if (player.playbackParameters.speed > 1f && remaining <= edge + early) {
                        // Caught up at >1x: back to 1x, and you're live.
                        autoSpeed = true
                        player.setPlaybackSpeed(1f)
                        atLive.value = true
                        notice.value = "Caught up to live, playing at 1x"
                    } else if (atLive.value && behindLiveMs(player.currentPosition) > 25_000) {
                        // Fell well behind (e.g. a long buffer): no longer live.
                        atLive.value = false
                    }
                }
            }
        }
        // Save resume positions periodically while a video is loaded.
        scope.launch {
            current.collectLatest { p ->
                if (p !is Playable.Vod) return@collectLatest
                while (true) {
                    delay(10_000)
                    saveProgress()
                }
            }
        }
    }

    private var resolveJob: Job? = null

    /** Opens a live channel by slug (fetches fresh channel info first). */
    fun playLive(slug: String) {
        resolveJob?.cancel()
        saveProgress()
        loadJob?.cancel()
        player.stop()
        current.value = null
        syncChat()
        error.value = null
        ended.value = null
        loading.value = true
        Http.warmUpVideoHost()
        resolveJob = scope.launch {
            try {
                val ch = KickApi.channel(slug, expectLive = true)
                ensureActive() // KickApi can swallow a cancellation; don't replace what was opened since
                if (ch.live == null) {
                    error.value = "${ch.username} is offline"
                    loading.value = false
                } else {
                    playChannel(ch)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ensureActive()
                error.value = e.message ?: "Couldn't load channel"
                loading.value = false
            }
        }
    }

    /**
     * Watch a live channel. By default this plays the stream's VOD at the live point, so you can
     * rewind anywhere; "Go live" jumps back. Settings can switch to the plain (lower latency)
     * live stream instead.
     */
    fun playChannel(ch: Channel) {
        val video = if (store.rewindableLive) ch.liveVideo() else null
        if (video == null) {
            play(Playable.Live(ch))
            return
        }
        // Watched this stream before? Pick up where you left off, unless you were at LIVE then.
        val saved = store.positionFor(video)
        if (saved > 0 && !store.wasLive(video.id)) {
            play(Playable.Vod(ch, video), startAtMs = saved)
        } else {
            play(Playable.Vod(ch, video, startAtLive = true))
        }
    }

    /** Jump to the newest part of a live VOD (no reload). */
    fun goLive() {
        val p = current.value as? Playable.Vod ?: return
        if (!p.growing || player.duration <= 0) return
        player.seekTo((player.duration - liveEdgeOffsetMs()).coerceAtLeast(0))
        atLive.value = true
        if (player.playbackParameters.speed > 1f) {
            autoSpeed = true
            player.setPlaybackSpeed(1f)
        }
        player.play()
    }

    /** Restart chat for the current video (the refresh button; unsticks a stalled chat). */
    fun reloadChat() {
        chat.value?.stop()
        chat.value = null
        chatKey = null
        syncChat()
    }

    /** [startAtMs] overrides the saved resume position (VODs only). */
    fun play(p: Playable, startAtMs: Long? = null) {
        saveProgress() // before atLive is cleared: it remembers whether you were live
        atLive.value = false
        resolveJob?.cancel()
        endJob?.cancel()
        // Unload the old video now: until the new one is in, its position isn't the new one's.
        player.stop()
        player.clearMediaItems()
        clearThumbs()
        current.value = p
        syncChat()
        error.value = null
        ended.value = null
        qualities.value = emptyList()
        load(p, startPositionMs = startAtMs)
    }

    /** Plays the VOD a clip was cut from, starting where the clip starts. */
    fun playClipSource(clip: Clip) {
        resolveJob?.cancel()
        saveProgress()
        loadJob?.cancel()
        player.stop()
        current.value = null
        syncChat()
        error.value = null
        ended.value = null
        loading.value = true
        resolveJob = scope.launch {
            try {
                val src = KickApi.clipSource(clip)
                ensureActive()
                if (src == null) {
                    error.value = "Couldn't find the VOD this clip is from (it may have been deleted)"
                    loading.value = false
                } else {
                    play(Playable.Vod(src.channel, src.video), src.offsetMs)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ensureActive()
                error.value = e.message ?: "Couldn't load the VOD"
                loading.value = false
            }
        }
    }

    /** [speed] overrides the remembered VOD speed. */
    private fun load(p: Playable, startPositionMs: Long?, speed: Float = store.vodSpeed) {
        loadJob?.cancel()
        refreshJob?.cancel()
        loading.value = true
        resumeWhenOnline = false
        Http.warmUpVideoHost() // connects while Kick is asked for the link
        qualityAppliedForItem = false
        loadJob = scope.launch {
            try {
                var p = p
                var link: KickApi.VideoLink? = null
                val url: String
                val metaTitle: String
                // Live channel opened at its live point: if Kick has no video for it yet, play
                // the plain live stream instead.
                if (p is Playable.Vod && p.growing && p.startAtLive) {
                    link = runCatching { KickApi.videoUrl(p.channel.id, p.video.id) }.getOrNull()
                    ensureActive()
                    if (link == null && p.channel.live?.playbackUrl != null) {
                        p = Playable.Live(p.channel)
                        current.value = p
                        syncChat()
                    }
                }
                when (p) {
                    is Playable.Live -> {
                        url = p.channel.live?.playbackUrl
                            ?: KickApi.channel(p.channel.slug).live?.playbackUrl
                            ?: throw IllegalStateException("${p.channel.username} is offline")
                        metaTitle = p.channel.live?.title ?: p.channel.username
                    }
                    is Playable.Vod -> {
                        val l = link ?: KickApi.videoUrl(p.channel.id, p.video.id)
                        permanentLink = l.permanent
                        url = l.url
                        metaTitle = p.video.title
                    }
                    is Playable.ClipItem -> {
                        url = KickApi.clipUrl(p.clip)
                        metaTitle = p.clip.title
                    }
                }
                ensureActive()
                lastRefreshAt = System.currentTimeMillis()
                currentIsHls = p !is Playable.ClipItem || url.contains(".m3u8")
                val meta = MediaMetadata.Builder()
                    .setTitle(metaTitle)
                    .setArtist(p.channel.username)
                    .apply { p.channel.avatar?.let { setArtworkUri(Uri.parse(it)) } }
                    .build()
                val builder = MediaItem.Builder()
                    .setUri(url)
                    .setMediaMetadata(meta)
                // Clips can be plain MP4; everything else is HLS.
                if (p !is Playable.ClipItem || url.contains(".m3u8")) builder.setMimeType(MimeTypes.APPLICATION_M3U8)
                stripEndList = p is Playable.Vod && p.growing
                fun source(item: MediaItem) = if (currentIsHls) hlsFactory.createMediaSource(item) else null
                if (p is Playable.ClipItem) {
                    val item = builder.build()
                    source(item)?.let { player.setMediaSource(it, startPositionMs ?: 0L) }
                        ?: player.setMediaItem(item, startPositionMs ?: 0L)
                    player.setPlaybackSpeed(speed)
                } else if (p is Playable.Vod) {
                    // A growing VOD is a "live" playlist to ExoPlayer. Stop it from nudging the
                    // speed towards the live edge; the user's speed always wins.
                    builder.setLiveConfiguration(
                        MediaItem.LiveConfiguration.Builder()
                            .setMinPlaybackSpeed(1f)
                            .setMaxPlaybackSpeed(1f)
                            // Where it starts if no position is given: the segment at the live point.
                            .setTargetOffsetMs(LIVE_DELAY_MS)
                            .build()
                    )
                    val src = hlsFactory.createMediaSource(builder.build())
                    if (p.startAtLive && startPositionMs == null) {
                        player.setMediaSource(src)
                        player.setPlaybackSpeed(1f)
                        val target = p
                        scope.launch {
                            if (awaitDuration() <= 0 || current.value != target) return@launch
                            // Normally it's already there (moving would download another segment).
                            if (behindLiveMs(player.currentPosition) in -1_000..15_000) atLive.value = true else goLive()
                        }
                    } else {
                        player.setMediaSource(src, startPositionMs ?: resumePosition(p))
                        player.setPlaybackSpeed(speed)
                    }
                } else {
                    player.setMediaSource(hlsFactory.createMediaSource(builder.build()))
                    player.setPlaybackSpeed(1f)
                }
                applyVideoDisabled()
                applyStartQuality()
                player.prepare()
                player.play()
                if (p.seekable && thumbsUrl != url) startThumbs(url, growing = p is Playable.Vod && p.growing)
                loading.value = false
            } catch (e: CancellationException) {
                throw e // whoever cancelled this owns the loading state now
            } catch (e: Exception) {
                ensureActive()
                Log.w(tag, "load failed", e)
                resumeWhenOnline = !isOnline()
                error.value = if (resumeWhenOnline) "No connection" else e.message ?: "Couldn't load stream"
                loading.value = false
            }
        }
    }

    private fun resumePosition(p: Playable.Vod): Long {
        val saved = store.positionFor(p.video)
        val dur = p.video.durationMs
        return if (dur > 0 && saved > dur - 15_000) 0L else saved
    }

    private var lastSaved: Triple<String, Long, Boolean>? = null

    fun saveProgress() {
        val p = current.value as? Playable.Vod ?: return
        if (player.mediaItemCount == 0) return
        val pos = player.currentPosition.coerceAtLeast(0)
        val live = p.growing && atLive.value
        // Paused or barely moved: nothing to write.
        val last = lastSaved
        if (last != null && last.first == p.video.id && abs(last.second - pos) < 2_000 && last.third == live) return
        store.savePosition(p.video.id, pos, live)
        lastSaved = Triple(p.video.id, pos, live)
    }

    /** Re-resolves the playlist URL and continues where we were (e.g. an expired signed URL). */
    fun reload(keepPosition: Boolean) {
        val p = current.value ?: return
        error.value = null
        ended.value = null
        if (player.mediaItemCount == 0) {
            load(p, null) // never got loaded: start it the normal way
        } else {
            val pos = if (keepPosition && p !is Playable.Live) player.currentPosition else null
            load(p, pos, player.playbackParameters.speed)
        }
    }

    private fun onEnded() {
        val p = current.value as? Playable.Vod ?: return
        if (!p.growing) return
        // A growing playlist only ends if the stream is over (or Kick sent a stale copy).
        refreshJob?.cancel()
        refreshJob = scope.launch {
            val wait = 15_000 - (System.currentTimeMillis() - lastRefreshAt)
            if (wait > 0) delay(wait)
            if (streamEnded(p)) onStreamOver(p) else reload(keepPosition = true)
        }
    }

    fun setSpeed(s: Float) {
        // Saved as your VOD speed by the playback-parameters listener.
        player.setPlaybackSpeed(s)
    }

    // ---------- Quality ----------

    private fun rebuildQualities(tracks: Tracks) {
        val list = mutableListOf<Quality>()
        for (g in tracks.groups) {
            if (g.type != C.TRACK_TYPE_VIDEO) continue
            for (i in 0 until g.length) {
                if (!g.isTrackSupported(i)) continue
                val f = g.getTrackFormat(i)
                val h = if (f.height > 0) f.height else 0
                val fps = if (f.frameRate > 0) f.frameRate.roundToInt() else 0
                val label = when {
                    h > 0 -> "${h}p" + if (fps >= 49) fps.toString() else ""
                    f.label != null -> f.label!!
                    else -> "${f.bitrate / 1000} kbps"
                }
                list += Quality(label, h, fps, g.mediaTrackGroup, i)
            }
        }
        val sorted = list.distinctBy { it.label }.sortedWith(compareByDescending<Quality> { it.height }.thenByDescending { it.fps })
        qualities.value = sorted
        if (!qualityAppliedForItem && sorted.isNotEmpty()) {
            qualityAppliedForItem = true
            applyPreferred(sorted)
        }
    }

    /**
     * Your saved quality, before the video's own list of qualities is known (then [applyPreferred]
     * picks the exact one). Otherwise the player would start downloading whatever Auto chose.
     */
    private fun applyStartQuality() {
        val height = store.preferredQuality.coerceAtLeast(0)
        picker.startHeight = height
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setMaxVideoSize(Int.MAX_VALUE, if (height > 0) height else Int.MAX_VALUE)
            .setForceHighestSupportedBitrate(height > 0)
            .build()
    }

    private fun applyPreferred(list: List<Quality>) {
        when (val pref = store.preferredQuality) {
            0 -> selectAuto(persist = false)
            -1 -> selectAudioOnly(persist = false)
            else -> {
                val pick = list.filter { it.height in 1..pref }.maxWithOrNull(compareBy<Quality> { it.height }.thenBy { it.fps })
                    ?: list.minByOrNull { abs(it.height - pref) }
                if (pick != null) selectQuality(pick, persist = false) else selectAuto(false)
            }
        }
    }

    fun selectQuality(q: Quality, persist: Boolean = true) {
        audioOnly = false
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setOverrideForType(TrackSelectionOverride(q.group, q.index))
            .build()
        applyVideoDisabled()
        selectedQuality.value = q.label
        if (persist) store.preferredQuality = q.height.coerceAtLeast(1)
    }

    fun selectAuto(persist: Boolean = true) {
        audioOnly = false
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .clearOverridesOfType(C.TRACK_TYPE_VIDEO)
            .setMaxVideoSize(Int.MAX_VALUE, Int.MAX_VALUE)
            .setForceHighestSupportedBitrate(false)
            .build()
        applyVideoDisabled()
        selectedQuality.value = "Auto"
        if (persist) store.preferredQuality = 0
    }

    fun selectAudioOnly(persist: Boolean = true) {
        audioOnly = true
        applyVideoDisabled()
        selectedQuality.value = "Audio only"
        if (persist) store.preferredQuality = -1
    }

    private fun applyVideoDisabled() {
        val disable = audioOnly || inBackground
        picker.soundOnly = disable
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, disable)
            .build()
    }

    // ---------- App lifecycle ----------

    /** App went to the background (not PiP): keep audio going without downloading video, or pause. */
    fun onBackground() {
        saveProgress()
        chatHidden = true
        if (current.value == null) return
        if (store.backgroundAudio && player.playWhenReady) {
            inBackground = true
            applyVideoDisabled()
        } else {
            player.pause()
            resumeWhenOnline = false
        }
    }

    private var floatJob: Job? = null

    /** The floating window (picture-in-picture) opened or closed. */
    fun onFloating(floating: Boolean) {
        picker.floating = floating
        // Don't ask the screen for the video's frame rate: another app is using it.
        player.videoChangeFrameRateStrategy =
            if (floating) C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_OFF else C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_ONLY_IF_SEAMLESS
        floatJob?.cancel()
        if (floating) {
            floatJob = scope.launch {
                delay(10_000) // not for a quick look at something else
                chatHidden = true
            }
        } else if (!inBackground) {
            chatHidden = false
        }
    }

    /** The screen went off with the floating window open: go on with just the sound. */
    fun onFloatingHidden() {
        if (current.value == null) return
        inBackground = true
        applyVideoDisabled()
    }

    fun onForeground() {
        if (inBackground) {
            inBackground = false
            applyVideoDisabled()
        }
        if (!picker.floating) chatHidden = false
    }

    // ---------- Seek bar ----------

    /**
     * A seek from letting go of the seek bar, where a pixel is worth [msPerPx]. On a long video a
     * finger can't aim to within several seconds, so start at the nearest segment instead: its
     * first picture can be shown as soon as it arrives. An exact spot needs the segment downloaded
     * up to there first (~5 MB on average at 1080p).
     */
    fun seekFromBar(positionMs: Long, msPerPx: Float) {
        val p = current.value
        val nearLive = p is Playable.Vod && p.growing && behindLiveMs(positionMs) < 2 * SEGMENT_REACH_MS
        if (msPerPx * 4 < SEGMENT_REACH_MS || nearLive || p !is Playable.Vod) {
            player.seekTo(positionMs)
            return
        }
        player.setSeekParameters(SeekParameters(SEGMENT_REACH_MS * 1000, SEGMENT_REACH_MS * 1000))
        player.seekTo(positionMs)
        player.setSeekParameters(SeekParameters.EXACT) // the 10s buttons and the rest stay exact
    }

    /** Preview pictures for the seek bar (null = none for this video). */
    val thumbs = MutableStateFlow<ScrubThumbs?>(null)
    private var thumbsUrl: String? = null

    private fun startThumbs(url: String, growing: Boolean) {
        clearThumbs()
        thumbsUrl = url
        thumbs.value = ScrubThumbs.forPlaylist(
            context, scope, url, growing, isMetered(),
            durationMs = { player.duration.coerceAtLeast(0) },
            // The video goes first: don't share the connection until it has a head start.
            ready = {
                isPlaying.first { it }
                while (player.isLoading && player.totalBufferedDuration < 20_000) delay(500)
            },
        )
    }

    private suspend fun awaitDuration(): Long {
        var dur = player.duration
        var tries = 0
        while (dur <= 0 && tries < 80) {
            delay(250)
            dur = player.duration
            tries++
        }
        return dur
    }

    private fun isMetered(): Boolean = runCatching { connectivity.isActiveNetworkMetered }.getOrDefault(true)

    private var currentIsHls = true

    private fun clearThumbs() {
        thumbs.value?.stop()
        thumbs.value = null
        thumbsUrl = null
    }

    fun stop() {
        clearThumbs()
        saveProgress()
        resolveJob?.cancel()
        loadJob?.cancel()
        refreshJob?.cancel()
        loading.value = false
        player.stop()
        player.clearMediaItems()
        current.value = null
        syncChat()
        error.value = null
        ended.value = null
        qualities.value = emptyList()
    }
}


/**
 * How much video to keep ready. Time-based (not capped by bytes) so high bitrates at 2-8x keep
 * enough runway, 60s at most. At 1x, 40s is plenty: 1080p is ~1.1 MB per second, and it's all
 * app memory.
 */
private class BufferControl : DefaultLoadControl(
    DefaultAllocator(true, C.DEFAULT_BUFFER_SEGMENT_SIZE),
    30_000, 30_000, // keep at least (network, local files)
    60_000, 60_000, // at most
    1_000, 1_000, // to start
    3_000, 3_000, // to carry on after running out
    C.LENGTH_UNSET, true, true, // time over bytes
    12_000, true, // kept behind the current position: the 10s back button doesn't download again
) {
    override fun shouldContinueLoading(parameters: LoadControl.Parameters): Boolean =
        super.shouldContinueLoading(parameters) &&
            (parameters.playbackSpeed > 1f || parameters.bufferedDurationUs < 40_000_000)
}

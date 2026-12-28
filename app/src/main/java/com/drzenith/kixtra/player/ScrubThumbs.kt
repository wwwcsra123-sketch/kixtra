package com.drzenith.kixtra.player

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.util.LruCache
import coil3.SingletonImageLoader
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.request.bitmapConfig
import coil3.toBitmap
import com.drzenith.kixtra.net.Http
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request

/** Kick's recordings get a thumbnail once a minute (checked across many VODs, Dec 2026). */
private const val INTERVAL_MS = 60_000L
private const val SHEET_COLS = 5
private const val SHEET_TILES = 250

/** Pictures spread over the video that are loaded ahead of time (Wi-Fi only). */
private const val SPREAD = 64

/**
 * The preview pictures shown while dragging the seek bar.
 *
 * Kick's recordings (Amazon IVS) come with a thumbnail every minute under …/media/thumbnails/:
 *  * One full 1080p JPEG per minute (thumb<n>.jpg, ~175 KB), live or finished. Loaded for wherever
 *    the finger is and kept small; until the exact minute is in, the nearest one loaded is shown.
 *  * Older finished VODs also have sprite sheets (thumbnail-sheet-<n>.webp): 250 small tiles in
 *    ~800 KB, so those are all downloaded and scrubbing never waits on the network. Newer VODs
 *    don't have them (none from the second half of Dec 2026 did).
 * Anything else (a signed playlist) gets no preview picture, just the time.
 *
 * Used from the main thread. [ready] suspends until the video has what it needs: it goes first.
 */
class ScrubThumbs private constructor(
    private val context: Context,
    private val scope: CoroutineScope,
    private val root: String,
    private val query: String,
    private val growing: Boolean,
    private val metered: Boolean,
    private val durationMs: () -> Long,
    private val ready: suspend () -> Unit,
) {
    /** Part of [bitmap] to show. */
    class Picture(val bitmap: Bitmap, val area: Rect)

    /** Changes when there may be a better picture for the same spot (0 = nothing to show yet). */
    val version = MutableStateFlow(0)

    /** The minute the finger is on (-1 = not scrubbed yet). */
    private val wanted = MutableStateFlow(-1)

    /** The video has what it needs, so pictures may be loaded ahead of time. */
    private val calm = MutableStateFlow(false)
    private var job: Job? = null

    private fun start() {
        job = scope.launch {
            launch { ready(); calm.value = true }
            if (!growing) {
                combine(calm, wanted) { calm, minute -> calm || minute >= 0 }.first { it }
                if (loadSheets()) return@launch
            }
            repeat(if (metered) 1 else 3) { launch { loadPictures() } }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
    }

    private fun lastMinute(): Int = (durationMs() / INTERVAL_MS - 1).coerceAtLeast(0).toInt()

    /** The best picture there is right now for a position; also asks for the exact one. */
    fun at(positionMs: Long): Picture? {
        val last = lastMinute()
        val i = (positionMs / INTERVAL_MS).toInt().coerceIn(0, last)
        wanted.value = i
        if (sheets.isNotEmpty()) return tile(i)
        // Close enough not to mislead: a couple of minutes, or a small step on a long video's bar.
        for (d in 0..maxOf(2, last / 50)) {
            val bmp = small[i - d] ?: small[i + d] ?: continue
            return Picture(bmp, Rect(0, 0, bmp.width, bmp.height))
        }
        return null
    }

    private fun url(name: String) = root + name + (if (query.isEmpty()) "" else "?$query")

    // ---------- One JPEG per minute ----------

    /** Shrunk pictures by minute: ~115 KB each, so about a hundred. */
    private val small = object : LruCache<Int, Bitmap>(12 * 1024 * 1024) {
        override fun sizeOf(key: Int, value: Bitmap) = value.allocationByteCount
    }
    private val loading = HashSet<Int>()

    /** Minutes that failed to load (e.g. too new to have a picture), and when. */
    private val failed = HashMap<Int, Long>()

    private fun missing(i: Int): Boolean =
        i in 0..lastMinute() && small[i] == null && i !in loading &&
            System.currentTimeMillis() - (failed[i] ?: 0L) > 30_000

    /** Where the finger is, then right next to it. */
    private fun nearFinger(): Int? {
        val w = wanted.value
        return when {
            w < 0 -> null
            missing(w) -> w
            metered -> null
            else -> intArrayOf(w + 1, w - 1).firstOrNull(::missing)
        }
    }

    /** Several of these run at once; each always goes for what matters most at that moment. */
    private suspend fun loadPictures() {
        while (true) {
            val minute = wanted.value
            val wasCalm = calm.value
            val i = nearFinger() ?: if (wasCalm && !metered) spread() else null
            if (i != null) {
                load(i)
            } else {
                // Nothing to do until the finger moves (or the video has what it needs).
                combine(calm, wanted) { c, w -> c != wasCalm || w != minute }.first { it }
            }
        }
    }

    private var spreadNext = 0

    /** The next picture of an even spread over the whole video, halving the gaps as it goes. */
    private fun spread(): Int? {
        val last = lastMinute()
        while (spreadNext < SPREAD) {
            // Bit-reversed order (0, 32, 16, 48, 8…).
            val k = Integer.reverse(spreadNext++) ushr (32 - Integer.numberOfTrailingZeros(SPREAD))
            val i = last * k / (SPREAD - 1)
            if (missing(i)) return i
        }
        return null
    }

    private suspend fun load(i: Int) {
        loading.add(i)
        try {
            val result = SingletonImageLoader.get(context).execute(
                ImageRequest.Builder(context).data(url("thumb$i.jpg"))
                    .size(320, 180) // the preview is 160x90 dp
                    .memoryCachePolicy(CachePolicy.DISABLED) // kept in [small]
                    .allowHardware(false).bitmapConfig(Bitmap.Config.RGB_565)
                    .build(),
            )
            if (result is SuccessResult) {
                failed.remove(i)
                small.put(i, result.image.toBitmap())
                version.value++
            } else {
                failed[i] = System.currentTimeMillis()
            }
        } finally {
            loading.remove(i)
        }
    }

    // ---------- Sprite sheets ----------

    /** Kept compressed, and decoded on demand: at most two at a time (~9 MB each). */
    private var sheets: List<ByteArray> = emptyList()
    private val decoded = LinkedHashMap<Int, Bitmap>()
    private val decoding = HashSet<Int>()

    private suspend fun loadSheets(): Boolean {
        val count = lastMinute() / SHEET_TILES + 1
        for (n in 0 until count) {
            // Each one can be used as soon as it's in.
            sheets = sheets + (fetch(url("thumbnail-sheet-$n.webp")) ?: break)
            version.value++
        }
        return sheets.isNotEmpty()
    }

    private suspend fun fetch(url: String): ByteArray? = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder().url(url).header("User-Agent", Http.BROWSER_UA).build()
            Http.client.newCall(req).execute().use { if (it.isSuccessful) it.body.bytes() else null }
        }.getOrNull()
    }

    private fun tile(minute: Int): Picture? {
        if (minute / SHEET_TILES >= sheets.size && job?.isActive == true) return null // still downloading
        val i = minute.coerceAtMost(sheets.size * SHEET_TILES - 1)
        val bmp = decoded[i / SHEET_TILES] ?: run { decode(i / SHEET_TILES); return null }
        val w = bmp.width / SHEET_COLS
        val h = (w * 9f / 16f).toInt()
        val x = (i % SHEET_TILES % SHEET_COLS) * w
        val y = (i % SHEET_TILES / SHEET_COLS) * h
        return if (y + h > bmp.height) null else Picture(bmp, Rect(x, y, x + w, y + h))
    }

    private fun decode(sheet: Int) {
        if (!decoding.add(sheet)) return
        val bytes = sheets[sheet]
        scope.launch {
            val bmp = withContext(Dispatchers.Default) {
                val opts = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.RGB_565 }
                runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) }.getOrNull()
            }
            decoding.remove(sheet)
            if (bmp == null || job == null) return@launch
            while (decoded.size >= 2) decoded.remove(decoded.keys.first())
            decoded[sheet] = bmp
            version.value++
        }
    }

    companion object {
        /** Null if this playlist has no thumbnails next to it. */
        fun forPlaylist(
            context: Context,
            scope: CoroutineScope,
            url: String,
            growing: Boolean,
            metered: Boolean,
            durationMs: () -> Long,
            ready: suspend () -> Unit,
        ): ScrubThumbs? {
            if (!url.contains("/media/hls/")) return null
            return ScrubThumbs(
                context, scope, url.substringBefore("/media/hls/") + "/media/thumbnails/", url.substringAfter('?', ""),
                growing, metered, durationMs, ready,
            ).also { it.start() }
        }
    }
}

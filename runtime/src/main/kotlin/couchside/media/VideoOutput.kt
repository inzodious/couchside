package couchside.media

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import kotlin.math.roundToInt
import androidx.compose.ui.layout.onSizeChanged
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo

/**
 * Where a Surface's pictures go (android.view.Surface): a decoder posts each one for the time the player wants it on
 * screen, and [VideoOutputView] draws the latest. Pictures are reused once they're off screen.
 */
class VideoOutput {
    @Volatile private var shown: FfDecoder.Picture? = null
    private var image: Image? = null
    private var imageOf: FfDecoder.Picture? = null
    private val spare = ConcurrentLinkedQueue<FfDecoder.Picture>()
    internal var tick by mutableLongStateOf(0L)

    /** The size it's drawn at on screen, in pixels: decoders scale pictures down to it. */
    @Volatile var viewWidth = 1920
    @Volatile var viewHeight = 1080

    /** A picture buffer to decode into (one that's been shown and replaced), or null to make a new one. */
    fun spare(): FfDecoder.Picture? = spare.poll()

    /** Shows [picture] at [atNanos] (System.nanoTime), or now. */
    fun show(picture: FfDecoder.Picture, atNanos: Long = 0) {
        val wait = atNanos - System.nanoTime()
        if (atNanos != 0L) stats.released(wait)
        if (wait > 1_000_000) clock.schedule({ swap(picture) }, wait, TimeUnit.NANOSECONDS) else swap(picture)
    }

    /** A picture the player decided not to show. */
    fun drop(picture: FfDecoder.Picture) { recycle(picture) }

    /** Nothing on screen (the player let go of this surface). */
    fun clear() {
        shown = null
        tick++
    }

    /** How each picture fared, logged every few seconds while video plays (COUCHSIDE_LOG=d shows it). */
    val stats = Stats()

    @Volatile var shownCount = 0L
        private set
    @Volatile var drawnCount = 0L
        internal set

    private fun swap(picture: FfDecoder.Picture) {
        shownCount++
        stats.shown()
        val before = shown
        shown = picture
        if (before != null && before !== picture && before !== imageOf) recycle(before)
        tick++
    }

    private fun recycle(picture: FfDecoder.Picture) { if (spare.size < 4) spare.add(picture) }

    private var bitmap: ImageBitmap? = null
    private var bitmapOf: Image? = null

    internal fun bitmap(image: Image): ImageBitmap {
        if (image !== bitmapOf) { bitmap = image.toComposeImageBitmap(); bitmapOf = image }
        return bitmap!!
    }

    internal fun current(): Image? {
        val picture = shown ?: return null
        if (picture !== imageOf) {
            image?.close()
            val old = imageOf
            image = Image.makeRaster(ImageInfo(picture.width, picture.height, ColorType.BGRA_8888, ColorAlphaType.OPAQUE), picture.pixels, picture.width * 4)
            imageOf = picture
            if (old != null && old !== shown) recycle(old)
        }
        return image
    }

    private companion object {
        val clock = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "video-clock").apply { isDaemon = true; priority = Thread.MAX_PRIORITY } }
    }
}

/** How a picture fits its view, as PlayerView's resize modes have it. */
enum class Fit { Fit, Fill, Zoom }

/** Draws [output]'s latest picture, letterboxed to keep its shape (or filling, or zoomed). */
@Composable
fun VideoOutputView(output: VideoOutput, modifier: Modifier = Modifier, fit: Fit = Fit.Fit) {
    Canvas(modifier.onSizeChanged { output.viewWidth = it.width; output.viewHeight = it.height }) {
        output.tick
        val started = System.nanoTime()
        val image = output.current() ?: return@Canvas
        output.drawnCount++
        val w = image.width.toFloat()
        val h = image.height.toFloat()
        val scale = when (fit) {
            Fit.Fit -> minOf(size.width / w, size.height / h)
            Fit.Zoom -> maxOf(size.width / w, size.height / h)
            Fit.Fill -> 0f
        }
        val dw = if (fit == Fit.Fill) size.width else w * scale
        val dh = if (fit == Fit.Fill) size.height else h * scale
        drawImage(
            output.bitmap(image),
            srcOffset = IntOffset.Zero,
            srcSize = IntSize(image.width, image.height),
            dstOffset = IntOffset(((size.width - dw) / 2).roundToInt(), ((size.height - dh) / 2).roundToInt()),
            dstSize = IntSize(dw.roundToInt(), dh.roundToInt()),
            filterQuality = FilterQuality.Medium,
        )
        output.stats.drawn(System.nanoTime() - started)
    }
}

/** Counts for one output: pictures decoded (and how long FFmpeg's decode, copy and scale took), dropped, shown and drawn. */
class Stats {
    private var since = System.nanoTime()
    private var decoded = 0; private var decodeNs = 0L; private var decodeMax = 0L
    private var dropped = 0; private var shown = 0; private var late = 0; private var earliest = Long.MAX_VALUE
    private var drawn = 0; private var drawNs = 0L; private var drawMax = 0L
    private var lastShown = 0L; private var shownGapMax = 0L; private var lastDrawn = 0L; private var drawnGapMax = 0L

    @Synchronized fun decoded(ns: Long) { decoded++; decodeNs += ns; decodeMax = maxOf(decodeMax, ns); maybeLog() }
    @Synchronized fun dropped() { dropped++ }
    @Synchronized fun shown() {
        val now = System.nanoTime(); if (lastShown != 0L) shownGapMax = maxOf(shownGapMax, now - lastShown); lastShown = now; shown++
    }
    @Synchronized fun drawn(ns: Long) {
        val now = System.nanoTime(); if (lastDrawn != 0L) drawnGapMax = maxOf(drawnGapMax, now - lastDrawn); lastDrawn = now
        drawn++; drawNs += ns; drawMax = maxOf(drawMax, ns)
    }
    /** A picture released for [aheadNs] from now (negative: already late). */
    @Synchronized fun released(aheadNs: Long) { if (aheadNs < -10_000_000) late++; earliest = minOf(earliest, aheadNs) }

    private fun maybeLog() {
        val now = System.nanoTime()
        val s = (now - since) / 1e9
        if (s < 5) return
        android.util.Log.d("CouchsideVideo", "%.1f s: decoded %d (%.1f ms avg, %.1f max), dropped %d, released late %d (least ahead %.1f ms), shown %d (gap max %.1f ms), drawn %d (%.1f ms avg, %.1f max, gap max %.1f ms)".format(
            s, decoded, decodeNs / 1e6 / maxOf(1, decoded), decodeMax / 1e6, dropped, late, earliest / 1e6, shown, shownGapMax / 1e6,
            drawn, drawNs / 1e6 / maxOf(1, drawn), drawMax / 1e6, drawnGapMax / 1e6))
        since = now; decoded = 0; decodeNs = 0; decodeMax = 0; dropped = 0; shown = 0; drawn = 0; drawNs = 0; drawMax = 0
        late = 0; earliest = Long.MAX_VALUE; shownGapMax = 0; drawnGapMax = 0
    }
}

package dev.caraalink.video

import android.app.Presentation
import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import dev.caraalink.diagnostics.DiagnosticLogger
import android.view.MotionEvent
import android.view.Surface
import android.view.WindowManager

/**
 * Owns what the car sees. One private virtual display (never seen by DeX)
 * renders into the encoder's surface and shows Android Auto or a status screen.
 * All work happens on the main thread.
 */
class CarDisplay(
    private val context: Context,
    private val onOpenAa: () -> Unit,
    /** Opens the streaming page; the default keeps older callers working. */
    private val onYouTube: () -> Unit = {},
    /** Long-pressed the swap button: leave Android Auto altogether. */
    private val onMenu: () -> Unit = {},
    /** True while the streaming page is on the car screen, so Android Auto's video can be paused. */
    private val onStreamMode: (Boolean) -> Unit = {},
) {
    enum class Mode { STATUS, AA, WEB }

    private val main = Handler(Looper.getMainLooper())
    private val logger = DiagnosticLogger(context, "car-display")
    private var carDisplay: VirtualDisplay? = null
    private var presentation: Presentation? = null
    @Volatile var mode = Mode.STATUS
        private set
    /** Last status screen shown; stays put while Android Auto is on screen. */
    @Volatile var screen = CarScreen.STARTING
        private set
    private var touchDownAt = 0L
    private var webUrl: String? = null

    /**
     * One streaming page for the whole session, lent to whichever screen is
     * showing. There used to be two -- one inside the Android Auto screen and
     * one standing on its own -- so the same site was open twice over, each
     * with its own place in the video, and switching between the two screens
     * swapped which one you were looking at.
     */
    private var webLayer: CarWebLayer? = null

    private fun lendWebLayer(): CarWebLayer {
        // Built against the car's own display, not the phone's. A view takes its density from the
        // context it was made with, and the page's viewport is worked out from that density, so a
        // page built with the phone's context lays itself out for the phone's screen and is then
        // drawn on the car's.
        val forCar = carDisplay?.display?.let { context.createDisplayContext(it) } ?: context
        val layer = webLayer ?: CarWebLayer(forCar).also { webLayer = it }
        // A view belongs to one parent; the screen that had it last is being dismissed.
        (layer.parent as? android.view.ViewGroup)?.removeView(layer)
        return layer
    }

    /** Point the car display at a (new) encoder surface of [w]x[h]. */
    fun attach(surface: Surface, w: Int, h: Int) = main.post {
        val dpi = (minOf(w, h) / 720f * 213).toInt().coerceIn(120, 320)
        val existing = carDisplay
        if (existing == null) {
            val dm = context.getSystemService(DisplayManager::class.java)
            carDisplay = dm.createVirtualDisplay("CarAALink", w, h, dpi, surface, 0)
            if (carDisplay == null) logger.log("createVirtualDisplay returned null -- the car gets no picture")
        } else {
            existing.resize(w, h, dpi)
            existing.surface = surface
        }
        showCurrent()
    }

    fun showStatus(screen: CarScreen) = main.post {
        this.screen = screen
        mode = Mode.STATUS
        showCurrent()
    }

    /**
     * Puts the streaming page on the car screen. Over a live Android Auto
     * session it goes on top: nothing is dismissed, so switching back is
     * instant. Android Auto's own video is paused while it is covered, which
     * is what stopped the page stuttering.
     */
    fun showWeb(url: String) = main.post {
        webUrl = url
        val aa = presentation as? AaCarPresentation
        if (aa != null) {
            aa.showWeb()
            mode = Mode.WEB
            return@post
        }
        mode = Mode.WEB
        showCurrent()
    }

    /**
     * Shows a live Android Auto session at [videoWidth]x[videoHeight] (the
     * resolution actually negotiated with the phone -- see
     * AaServiceDiscovery.configFromSettings()). [onSurface]/[onTouch] wire
     * the decoder and touch forwarding; the caller (CarSession) owns the
     * actual AaSessionProbe/AaVideoDecoder/AaAudioPlayer.
     */
    fun showAa(
        videoWidth: Int,
        videoHeight: Int,
        widthMargin: Int = 0,
        heightMargin: Int = 0,
        onSurface: (Surface?) -> Unit,
        onTouch: (pointers: List<Triple<Int, Int, Int>>, actionIndex: Int, action: Int) -> Unit,
    ) = main.post {
        aaVideoSize = videoWidth to videoHeight
        aaMargin = widthMargin to heightMargin
        aaOnSurface = onSurface
        aaOnTouch = onTouch
        mode = Mode.AA
        showCurrent()
    }

    private var aaVideoSize: Pair<Int, Int>? = null
    private var aaMargin: Pair<Int, Int> = 0 to 0
    private var aaOnSurface: ((Surface?) -> Unit)? = null
    private var aaOnTouch: ((pointers: List<Triple<Int, Int, Int>>, actionIndex: Int, action: Int) -> Unit)? = null

    private fun showCurrent() {
        val display = carDisplay?.display ?: return
        // The page leaves the old screen before that screen is torn down, never after.
        webLayer?.let { (it.parent as? android.view.ViewGroup)?.removeView(it) }
        presentation?.dismiss()
        presentation = try {
            when {
                mode == Mode.WEB && webUrl != null ->
                    CarWebPresentation(
                        context, display, webUrl!!, lendWebLayer(),
                        onNavigation = onOpenAa,
                        onHome = { showStatus(CarScreen.CLOSED) },
                    )
                mode == Mode.AA && aaVideoSize != null -> aaPresentation(display)
                else -> {
                    mode = Mode.STATUS
                    CarStatusPresentation(context, display, screen, onOpenAa, onYouTube)
                }
            }.also { it.show() }
        } catch (e: WindowManager.InvalidDisplayException) {
            logger.log("presentation failed: $e")
            null
        }
    }

    private fun aaPresentation(display: Display): Presentation {
        val (w, h) = aaVideoSize!!
        val (wm, hm) = aaMargin
        return AaCarPresentation(
            context, display, w, h, wm, hm,
            onSurface = { s -> aaOnSurface?.invoke(s) },
            onTouch = { pointers, actionIndex, action -> aaOnTouch?.invoke(pointers, actionIndex, action) },
            onMenu = onMenu,
            onStreamMode = onStreamMode,
            webUrl = webUrl ?: DEFAULT_WEB_URL,
            webLayer = lendWebLayer(),
        )
    }

    /** Car touch in car-display pixels, delivered to whatever is on screen. */
    fun touch(action: Int, x: Float, y: Float) = main.post {
        val view = presentation?.window?.decorView ?: return@post
        val now = SystemClock.uptimeMillis()
        if (action == MotionEvent.ACTION_DOWN) touchDownAt = now
        val ev = MotionEvent.obtain(touchDownAt, now, action, x, y, 0)
        view.dispatchTouchEvent(ev)
        ev.recycle()
    }

    /** Draws the current screen again, so a still picture still gives the encoder a fresh frame. */
    /** Back inside the page; out of it when there is nowhere left to go. */
    fun webBack() = main.post {
        when (val p = presentation) {
            is AaCarPresentation -> if (!p.webBack()) { p.showAa(); mode = Mode.AA }
            is CarWebPresentation -> if (!p.goBack()) showStatus(CarScreen.CLOSED)
            else -> showStatus(CarScreen.CLOSED)
        }
    }

    /** The car has gone: whatever the streaming page was playing stops with it. */
    fun pauseStream() = main.post { webLayer?.pausePlayback() }

    fun redraw() = main.post { presentation?.window?.decorView?.invalidate() }

    private companion object {
        /** Only used if the streaming page is opened from the strip before any URL has been set. */
        const val DEFAULT_WEB_URL = "https://m.youtube.com"
    }

    fun release() = main.post {
        presentation?.dismiss()
        presentation = null
        webLayer?.let { (it.parent as? android.view.ViewGroup)?.removeView(it); it.release() }
        webLayer = null
        carDisplay?.release()
        carDisplay = null
    }
}

package dev.caraalink.video

import android.annotation.SuppressLint
import android.app.Presentation
import android.content.Context
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.os.Bundle
import android.util.TypedValue
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView

/**
 * Car-side view for a live Android Auto session: the decoded video,
 * letterboxed to its real resolution, with touches forwarded live
 * (down/move/up) rather than replayed as a synthesized stroke -- AA expects
 * real-time touch, not a single gesture like phone mirroring does.
 */
class AaCarPresentation(
    context: Context,
    display: Display,
    private val videoWidth: Int,
    private val videoHeight: Int,
    /**
     * What we told AA to pad the frame with (see AaServiceDiscovery's
     * autoMargin()) -- confirmed from mrmees/open-android-auto's own docs
     * (docs/video-resolution.md, GPL-3.0, facts only): the phone renders
     * its UI into a CENTERED sub-region of the frame and fills the margin
     * itself with black, and the head unit is expected to crop that black
     * out, not just scale the whole (content+black) frame to fit. We were
     * doing the latter -- scaling the full frame shrinks the actual
     * content more than necessary, which is the "could be sized bigger"
     * extra black space reported live. Zero when autoCrop/margins aren't
     * in use (e.g. FILL mode, which sends no margin at all).
     */
    private val widthMargin: Int = 0,
    private val heightMargin: Int = 0,
    private val onSurface: (Surface?) -> Unit,
    private val onTouch: (pointers: List<Triple<Int, Int, Int>>, actionIndex: Int, action: Int) -> Unit,
    /** Leaves Android Auto altogether, back to the status screen. */
    private val onMenu: () -> Unit,
    /** The page the streaming layer should open the first time it is shown. */
    private val webUrl: String,
    /** True while the streaming page is on screen, so the encoder can be re-rated for video. */
    private val onStreamMode: (Boolean) -> Unit,
) : Presentation(context, display) {

    private var surface: Surface? = null
    private val touchLogger = dev.caraalink.diagnostics.DiagnosticLogger(context, "aa-touch")
    private lateinit var webLayer: CarWebLayer
    private lateinit var swapKey: TextView
    private lateinit var backKey: TextView
    private var welcome: View? = null
    private var chosen = false

    /** True while the streaming page covers Android Auto. Android Auto keeps running underneath. */
    val onWeb: Boolean get() = ::webLayer.isInitialized && webLayer.visibility == View.VISIBLE

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = FrameLayout(context).apply { setBackgroundColor(Color.BLACK) }
        val area = FrameLayout(context)
        val texture = TextureView(context)
        // The handshake takes a few seconds anyway, so the wait is spent asking what the driver
        // wants rather than showing a bare label. It stays until one of the two is chosen.
        val starting = buildWelcome().also { welcome = it }
        texture.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                st.setDefaultBufferSize(videoWidth, videoHeight)
                surface = Surface(st).also(onSurface)
            }
            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {}
            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                onSurface(null)
                surface?.release()
                surface = null
                return true
            }
            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {
                // Only a choice takes this down. It used to go on Android Auto's first frame,
                // which is why the chooser appeared for a moment and was then swept aside by
                // Android Auto before it could be read, let alone used.
                if (chosen && starting.visibility != View.GONE) starting.visibility = View.GONE
            }
        }
        // Multi-touch (pinch/rotate): AA's TouchEvent.touch_location is a
        // repeated field (confirmed from mrmees/open-android-auto's
        // docs/protocol-reference.md, GPL-3.0, field numbers only) -- every
        // currently-down finger goes in one message, with actionIndex saying
        // which one triggered this particular down/up/move.
        var lastMoveAt = 0L
        texture.setOnTouchListener { v, ev ->
            val action = when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> 0
                MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> 1
                MotionEvent.ACTION_MOVE -> {
                    val now = android.os.SystemClock.uptimeMillis()
                    if (now - lastMoveAt < 30) return@setOnTouchListener true
                    lastMoveAt = now
                    2
                }
                else -> return@setOnTouchListener true
            }
            // AA expects touch already remapped into the CONTENT region's
            // own coordinate space (0..contentWidth, 0..contentHeight), not
            // the full frame -- confirmed from mrmees/open-android-auto's
            // docs/video-resolution.md (GPL-3.0, facts only): "Touches in
            // the content region map to full AA coordinate space
            // (0-remoteWidth x 0-remoteHeight)", remoteWidth/Height being
            // the content dimensions, margins split evenly. We were sending
            // full-FRAME coordinates (margin baked in) unchanged -- off by
            // exactly half the margin on whichever axis has one, which is
            // exactly the "touch registers lower" symptom (half of a 360px
            // heightMargin = 180px low).
            val contentWidth = (videoWidth - widthMargin).coerceAtLeast(1)
            val contentHeight = (videoHeight - heightMargin).coerceAtLeast(1)
            val pointers = (0 until ev.pointerCount).map { i ->
                val fullX = (ev.getX(i) / v.width * videoWidth).toInt()
                val fullY = (ev.getY(i) / v.height * videoHeight).toInt()
                val x = (fullX - widthMargin / 2).coerceIn(0, contentWidth - 1)
                val y = (fullY - heightMargin / 2).coerceIn(0, contentHeight - 1)
                Triple(x, y, ev.getPointerId(i))
            }
            // Owner reports touch registering lower than where they press,
            // for AA specifically -- the render/crop math checks out on
            // paper (touch and render use the identical scale+offset), so
            // rather than guess again, log the actual numbers: raw view
            // coords, view size, and the resulting video-pixel coords. Next
            // capture, compare the logged (x,y) for a tap on a known AA
            // button against that button's real on-screen position.
            if (action == 0) {
                touchLogger.log("DOWN rawX=${ev.getX(0)} rawY=${ev.getY(0)} viewW=${v.width} viewH=${v.height} " +
                    "videoW=$videoWidth videoH=$videoHeight widthMargin=$widthMargin heightMargin=$heightMargin " +
                    "-> mappedX=${pointers[0].first} mappedY=${pointers[0].second}")
            }
            onTouch(pointers, ev.actionIndex, action)
            true
        }
        area.clipChildren = true
        area.addView(texture, FrameLayout.LayoutParams(0, 0, Gravity.CENTER))
        area.addOnLayoutChangeListener { _, l, t, r, b, _, _, _, _ ->
            val aw = r - l
            val ah = b - t
            if (aw <= 0 || ah <= 0) return@addOnLayoutChangeListener
            // AA has no resolution matching CarbitLink's 2.67:1 panel (confirmed:
            // the car reports 1920x720, AA only offers 16:9-family sizes), so one
            // of these two tradeoffs is unavoidable. FIT (min) letterboxes/
            // pillarboxes with nothing cropped; FILL (max) covers the whole
            // panel and relies on `area.clipChildren` to cut off the overflow.
            // With a margin in use, the real content region is smaller than
            // the full frame -- scale against THAT so the content (not the
            // content-plus-AA's-own-black-padding) fills the available
            // space; the margin portion then extends past the screen edge
            // and gets clipped by area.clipChildren, cropping the black out
            // exactly as the protocol doc describes.
            val contentWidth = (videoWidth - widthMargin).coerceAtLeast(1)
            val contentHeight = (videoHeight - heightMargin).coerceAtLeast(1)
            val scale = if (dev.caraalink.settings.AppSettings.aaFillMode(context) == dev.caraalink.settings.AppSettings.AaFillMode.FILL) {
                maxOf(aw.toFloat() / contentWidth, ah.toFloat() / contentHeight)
            } else {
                minOf(aw.toFloat() / contentWidth, ah.toFloat() / contentHeight)
            }
            val w = (videoWidth * scale).toInt()
            val h = (videoHeight * scale).toInt()
            val lp = texture.layoutParams as FrameLayout.LayoutParams
            if (lp.width != w || lp.height != h) {
                lp.width = w
                lp.height = h
                texture.post { texture.layoutParams = lp }
            }
        }
        root.addView(area, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        root.addView(starting, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        // The streaming page sits ON TOP of Android Auto rather than in place of it. Android Auto
        // keeps its socket, keeps decoding into the texture below and keeps playing; the car is
        // sent whatever this display shows, so covering the texture is all switching needs to do.
        // Nothing is torn down, so coming back is instant and the session never has to restart.
        webLayer = CarWebLayer(context).apply { visibility = View.GONE }
        root.addView(webLayer, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        // Always on screen, and added last so it stays above the streaming page too. The first
        // version hid this behind a dot that had to be found and tapped before anything appeared;
        // on a moving car screen that is one interaction too many, and in practice it was never used.
        // Both choices are now visible at all times and one tap apart.
        root.addView(buildSwitcher(), FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START,
        ).apply {
            topMargin = dp(6)
            marginStart = dp(6)
        })
        dev.caraalink.diagnostics.PerfStats.attachHud(context, root)
        setContentView(root)
    }

    /** Puts the streaming page over Android Auto, which keeps running underneath. */
    fun showWeb() {
        welcomeDone()
        webLayer.open(webUrl)
        webLayer.visibility = View.VISIBLE
        backKey.visibility = View.VISIBLE
        onStreamMode(true)
    }

    /** Uncovers Android Auto. The page stays loaded and signed in for next time. */
    fun showAa() {
        welcomeDone()
        webLayer.visibility = View.GONE
        webLayer.onHidden()
        backKey.visibility = View.GONE
        onStreamMode(false)
    }

    /** Stops the page playing, for when the car link has gone. */
    fun pauseStream() {
        if (::webLayer.isInitialized) webLayer.pausePlayback()
    }

    /** Back inside the page. False when it has nowhere to go, so the caller can uncover Android Auto. */
    fun webBack(): Boolean = ::webLayer.isInitialized && webLayer.goBack()

    /** One button that swaps between the two, plus Back once a page is up. */
    private fun buildSwitcher(): View {
        val row = android.widget.LinearLayout(context).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        // U+21C4: the two reversed arrows that mean "swap". A long press leaves Android Auto
        // entirely, back to the car's own menu.
        swapKey = switchKey("\u21C4", 22f) { if (onWeb) showAa() else showWeb() }
        swapKey.setOnLongClickListener { onMenu(); true }
        backKey = switchKey("\u2190", 22f) { if (!webBack()) showAa() }
        backKey.visibility = View.GONE
        row.addView(swapKey)
        row.addView(backKey)
        return row
    }

    /** The screen shown while the session comes up: pick where to start. */
    private fun buildWelcome(): View {
        val column = android.widget.LinearLayout(context).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(0xFF070B0E.toInt())
        }
        column.addView(TextView(context).apply {
            setText(dev.caraalink.R.string.car_welcome)
            textSize = 22f
            setTextColor(0xFF9FB2BD.toInt())
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(18))
        })
        val row = android.widget.LinearLayout(context).apply { gravity = Gravity.CENTER }
        row.addView(welcomeKey(dev.caraalink.R.string.car_tab_navigation, dev.caraalink.R.drawable.ic_navigation_arrow) { showAa() })
        row.addView(welcomeKey(dev.caraalink.R.string.car_tab_stream, dev.caraalink.R.drawable.ic_play_circle) { showWeb() })
        column.addView(row)
        return column
    }

    private fun welcomeKey(label: Int, icon: Int, onTap: () -> Unit) = TextView(context).apply {
        setText(label)
        textSize = 20f
        setTextColor(Color.WHITE)
        typeface = android.graphics.Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER
        setPadding(dp(26), dp(16), dp(26), dp(16))
        background = android.graphics.drawable.GradientDrawable().apply {
            setColor(IDLE)
            cornerRadius = dp(14).toFloat()
        }
        context.getDrawable(icon)?.let {
            it.setBounds(0, 0, dp(28), dp(28))
            setCompoundDrawables(it, null, null, null)
            compoundDrawablePadding = dp(12)
        }
        isClickable = true
        layoutParams = android.widget.LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { marginEnd = dp(14) }
        setOnClickListener { welcomeDone(); onTap() }
    }

    /** The welcome screen has done its job once either option is picked. */
    private fun welcomeDone() {
        chosen = true
        welcome?.visibility = View.GONE
    }

    private fun switchKey(label: String, size: Float, onTap: () -> Unit) = TextView(context).apply {
        text = label
        textSize = size
        setTextColor(Color.WHITE)
        typeface = android.graphics.Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER
        setPadding(dp(16), dp(8), dp(16), dp(8))
        background = android.graphics.drawable.GradientDrawable().apply {
            setColor(IDLE)
            cornerRadius = dp(8).toFloat()
        }
        isClickable = true
        layoutParams = android.widget.LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { marginEnd = dp(6) }
        setOnClickListener { onTap() }
    }

    override fun onStop() {
        super.onStop()
        if (::webLayer.isInitialized) webLayer.release()
    }

    private fun dp(v: Int) = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), context.resources.displayMetrics,
    ).toInt()

    private companion object {
        /** Dark enough to read over a map or a video, dim enough not to own the corner. */
        const val IDLE = 0xB3161C22.toInt()
    }
}

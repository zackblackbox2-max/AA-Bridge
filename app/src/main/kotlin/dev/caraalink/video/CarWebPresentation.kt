package dev.caraalink.video

import android.annotation.SuppressLint
import android.app.Presentation
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.util.TypedValue
import android.view.Display
import android.view.Gravity
import android.view.ViewGroup
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import dev.caraalink.R

/**
 * A web page on the car screen, for streaming video when Android Auto is not what the driver wants.
 *
 * It is an ordinary [WebView] on the same private virtual display everything else is drawn on, so
 * the encoder and the car see no difference -- the picture being sent happens to be a web page
 * rather than Android Auto. Touches arrive through CarDisplay.touch() exactly as they do for the
 * status screen's buttons.
 *
 * Sound does NOT travel over the mirror link: the page's audio follows the phone's usual output,
 * which in a car normally means Bluetooth to the stereo.
 */
class CarWebPresentation(
    context: Context,
    display: Display,
    private val url: String,
    private val onHome: () -> Unit,
) : Presentation(context, display) {

    private var web: WebView? = null

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
        }

        // A bar rather than an overlay: a floating button over video is the first thing a page
        // covers, and the driver then has no way back.
        val bar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(BAR)
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        bar.addView(barButton(R.string.car_home) { onHome() })
        bar.addView(barButton(R.string.car_back) { web?.takeIf { it.canGoBack() }?.goBack() })
        root.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val view = WebView(context).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            // Without this a page will not start playing until something taps it, and on a car
            // screen that tap is awkward to aim.
            settings.mediaPlaybackRequiresUserGesture = false
            settings.loadWithOverviewMode = true
            settings.useWideViewPort = true
            // Keep navigation inside this view rather than throwing the driver into a browser.
            webViewClient = WebViewClient()
            webChromeClient = WebChromeClient()
            setBackgroundColor(Color.BLACK)
        }
        web = view
        // Loaded out here on purpose: inside the apply block above, `url` would be WebView's own
        // url property (String?, the page currently loaded) rather than this class's, which
        // loadUrl does not accept.
        view.loadUrl(url)
        root.addView(view, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
    }

    /** One step back in the page's own history. False when there is none, so the caller can leave the page. */
    fun goBack(): Boolean {
        val view = web ?: return false
        if (!view.canGoBack()) return false
        view.goBack()
        return true
    }

    override fun onStop() {
        super.onStop()
        // Otherwise the page keeps playing audio after the car screen has moved on.
        web?.let {
            it.onPause()
            it.loadUrl("about:blank")
        }
        web = null
    }

    private fun barButton(label: Int, onTap: () -> Unit) = TextView(context).apply {
        setText(label)
        textSize = 18f
        setTextColor(Color.WHITE)
        typeface = Typeface.DEFAULT_BOLD
        setPadding(dp(28), dp(12), dp(28), dp(12))
        background = GradientDrawable().apply { setColor(SURFACE); cornerRadius = dp(12).toFloat() }
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { marginEnd = dp(12) }
        setOnClickListener { onTap() }
    }

    private fun dp(value: Int) =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()

    private companion object {
        const val BAR = 0xFF101418.toInt()
        const val SURFACE = 0xFF263238.toInt()
    }
}

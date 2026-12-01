package dev.caraalink.video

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
import android.widget.LinearLayout
import android.widget.TextView
import dev.caraalink.R

/**
 * The streaming page on its own, for when Android Auto is not running. With a
 * session up it is [AaCarPresentation] that hosts the page instead, stacked
 * over the live video so neither has to stop for the other.
 */
class CarWebPresentation(
    context: Context,
    display: Display,
    private val url: String,
    private val onHome: () -> Unit,
) : Presentation(context, display) {

    private var layer: CarWebLayer? = null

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
        bar.addView(barButton(R.string.car_back) { if (layer?.goBack() != true) onHome() })
        root.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val web = CarWebLayer(context)
        layer = web
        root.addView(web, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
        web.open(url)
    }

    /** One step back in the page's own history. */
    fun goBack(): Boolean = layer?.goBack() ?: false

    override fun onStop() {
        super.onStop()
        layer?.release()
        layer = null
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

package dev.caraalink.video

import android.annotation.SuppressLint
import android.app.Presentation
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Display
import android.view.Gravity
import android.view.ViewGroup
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebSettings
import android.webkit.WebViewClient
import android.view.View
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
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            // A WebView names itself with "; wv" and a "Version/4.0" token, and many sites serve
            // it a cut-down page. Without them it reads as the phone's ordinary Chrome.
            settings.userAgentString = browserUserAgent(settings.userAgentString)
            // Keep navigation inside this view rather than throwing the driver into a browser.
            webChromeClient = WebChromeClient()
            setBackgroundColor(Color.BLACK)
        }
        // Re-armed on every page, since each new document starts without our listeners.
        view.webViewClient = object : WebViewClient() {
            override fun onPageFinished(v: WebView, url: String?) = v.evaluateJavascript(FOCUS_SCRIPT, null)
        }
        // The page tells us when a text box has the cursor; that is all it can call.
        view.addJavascriptInterface(
            object {
                @android.webkit.JavascriptInterface
                fun editing(on: Boolean) {
                    main.post { showKeyboard(on) }
                }
            },
            "AABridge",
        )
        web = view
        root.addView(view, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        // Under the page rather than over it, so the page reflows and the box being typed in stays in view.
        keyboard = CarKeyboard(
            context,
            onText = { text -> js(insertTextScript(text)) },
            onBackspace = { js(DELETE_SCRIPT) },
            onEnter = { js(ENTER_SCRIPT) },
            onHide = { showKeyboard(false) },
        ).apply { visibility = View.GONE }
        root.addView(keyboard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        setContentView(root)
        // Last, so the keyboard exists before the page can ask for it. Written as `view.loadUrl`
        // rather than inside the apply block above, where `url` would be WebView's own url
        // property (String?, the page currently loaded) and loadUrl does not accept a null.
        view.loadUrl(url)
    }

    private val main = Handler(Looper.getMainLooper())
    private lateinit var keyboard: CarKeyboard

    private fun showKeyboard(show: Boolean) {
        if (::keyboard.isInitialized) keyboard.visibility = if (show) View.VISIBLE else View.GONE
    }

    private fun js(script: String) {
        web?.evaluateJavascript(script, null)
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

    companion object {
        private const val BAR = 0xFF101418.toInt()
        private const val SURFACE = 0xFF263238.toInt()

        /**
         * Watches the page for a text box taking the cursor and says so, so the
         * keyboard appears by itself. `AABridge.editing` is the only thing the
         * page can call back into; nothing else of ours is exposed to it.
         */
        const val FOCUS_SCRIPT = """(function(){if(window.__aab)return;window.__aab=1;
function ed(e){if(!e)return false;var t=e.tagName;if(t==='TEXTAREA')return true;
if(t==='INPUT'){var k=(e.type||'text').toLowerCase();return ['text','search','email','url','tel','password','number'].indexOf(k)>=0;}
return !!e.isContentEditable;}
document.addEventListener('focusin',function(ev){if(ed(ev.target))AABridge.editing(true);},true);
document.addEventListener('click',function(ev){if(ed(ev.target))AABridge.editing(true);},true);
document.addEventListener('focusout',function(){setTimeout(function(){if(!ed(document.activeElement))AABridge.editing(false);},200);},true);
if(ed(document.activeElement))AABridge.editing(true);})()"""

        /** Deletes the character before the cursor, as Backspace would. */
        const val DELETE_SCRIPT = "document.execCommand('delete',false,null)"

        /** Enter: the key events a page listens for, then the form's own submit for pages that only watch that. */
        const val ENTER_SCRIPT = """(function(){var e=document.activeElement;if(!e)return;
var keep=['keydown','keypress','keyup'].map(function(t){return e.dispatchEvent(new KeyboardEvent(t,{key:'Enter',code:'Enter',keyCode:13,which:13,bubbles:true,cancelable:true}));});
if(keep[0]&&e.form){if(e.form.requestSubmit)e.form.requestSubmit();else e.form.submit();}})()"""

        /** Types [text] at the cursor the way the page's own input would, so the page sees a real edit. */
        fun insertTextScript(text: String): String = "document.execCommand('insertText',false,${jsString(text)})"

        /** [text] as a JavaScript string literal. */
        fun jsString(text: String): String = buildString {
            append('"')
            for (c in text) when {
                c == '"' -> append("\\\"")
                c == '\\' -> append("\\\\")
                c == '\n' -> append("\\n")
                c < ' ' || c == '\u2028' || c == '\u2029' || c == '<' -> append("\\u%04x".format(c.code))
                else -> append(c)
            }
            append('"')
        }

        /**
         * The embedded browser names itself with "; wv" and a "Version/4.0"
         * token, and many sites serve it a cut-down page or none. Without them
         * it reads as the phone's ordinary Chrome.
         */
        fun browserUserAgent(webViewUserAgent: String): String =
            webViewUserAgent.replace("; wv)", ")").replace(Regex(" Version/\\d+\\.\\d+"), "")
    }
}

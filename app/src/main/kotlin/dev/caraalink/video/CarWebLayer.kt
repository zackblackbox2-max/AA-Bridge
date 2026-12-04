package dev.caraalink.video

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout

/**
 * The streaming page as a view rather than a screen of its own, so it can sit
 * on top of a live Android Auto session instead of replacing it.
 *
 * It keeps its page and its sign-ins: cookies go to disk, and hiding the layer
 * only hides it -- the page is never unloaded, so switching back lands where
 * the driver left off, still signed in and still playing.
 *
 * Sound does not travel over the mirror link; the page's audio follows the
 * phone's usual output, which in a car normally means Bluetooth to the stereo.
 */
@SuppressLint("SetJavaScriptEnabled")
class CarWebLayer(context: Context) : LinearLayout(context) {

    private val main = Handler(Looper.getMainLooper())
    private val web: WebView
    private val webHost: android.widget.FrameLayout
    /** Read once: changing it in Settings takes effect on the next connection, not mid-page. */
    private val pageWidthCss = dev.caraalink.settings.AppSettings.webPageWidthCss(context)
    private val keyboard: CarKeyboard
    private var loaded: String? = null
    private val logger = dev.caraalink.diagnostics.DiagnosticLogger(context, "web")
    /**
     * CSS pixels per layout pixel, as the WebView itself reports it rather than as the context
     * claims. Zero until a page has been asked; see [measureViewport].
     */
    @Volatile private var deviceScale = 0f
    private var lastHost = 0 to 0

    init {
        orientation = VERTICAL
        setBackgroundColor(Color.BLACK)

        web = WebView(context).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            // Signing in is the point of keeping this page; without storage the account is
            // forgotten the moment the car disconnects.
            settings.databaseEnabled = true
            // A page will not start playing until something taps it otherwise, and on a car screen
            // that tap is awkward to aim.
            settings.mediaPlaybackRequiresUserGesture = false
            settings.loadWithOverviewMode = true
            settings.useWideViewPort = true
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            // A WebView names itself with "; wv" and a "Version/4.0" token, and many sites serve it
            // a cut-down page. Without them it reads as the phone's ordinary Chrome.
            settings.userAgentString = browserUserAgent(settings.userAgentString)
            webChromeClient = WebChromeClient()
            setBackgroundColor(Color.BLACK)
        }
        // Sign-in flows hand off between accounts.google.com and the site, so both the site's own
        // cookies and the ones set along the way have to be kept, and written to disk rather than
        // held for the life of the process.
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)
        // Re-armed per page: a new document starts without our listeners.
        web.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView, url: String?) {
                view.evaluateJavascript(FOCUS_SCRIPT, null)
                CookieManager.getInstance().flush()
                measureViewport()
            }
        }
        // The page can tell us one thing: that a text box has the cursor.
        web.addJavascriptInterface(
            object {
                @android.webkit.JavascriptInterface
                fun editing(on: Boolean) {
                    main.post { showKeyboard(on) }
                }
            },
            "AABridge",
        )
        // Laid out small and drawn big; see fitWeb.
        webHost = android.widget.FrameLayout(context).apply { clipChildren = true }
        webHost.addView(web, android.widget.FrameLayout.LayoutParams(1, 1))
        webHost.addOnLayoutChangeListener { _, l, t, r, b, _, _, _, _ -> fitWeb(r - l, b - t) }
        addView(webHost, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        // Under the page, not over it, so the page reflows and the box being typed in stays in view.
        keyboard = CarKeyboard(
            context,
            onText = { text -> js(insertTextScript(text)) },
            onBackspace = { js(DELETE_SCRIPT) },
            onEnter = { js(ENTER_SCRIPT) },
            onHide = { showKeyboard(false) },
        ).apply { visibility = View.GONE }
        addView(keyboard, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    /**
     * Gives the page the viewport it is asked for, then scales it to fill the panel.
     *
     * The page's viewport is its layout width divided by a scale factor, and three builds in a
     * row went the wrong way because each assumed a different value for that factor -- the
     * phone's density, then the car display's. Neither is reliably what the WebView uses, so it
     * is no longer assumed: the first guess only has to be close, and [measureViewport] then
     * asks the page how wide it actually came out and corrects from the answer. Touches go
     * through the same transform on the way in, so taps still land where they look.
     */
    private fun fitWeb(hostWidth: Int, hostHeight: Int, force: Boolean = false) {
        if (hostWidth <= 0 || hostHeight <= 0) return
        lastHost = hostWidth to hostHeight
        val scale = deviceScale.takeIf { it > 0f }
            ?: resources.displayMetrics.density.takeIf { it > 0f }
            ?: 1f
        // The layout width that yields exactly pageWidthCss CSS pixels.
        val wantPx = (pageWidthCss * scale).coerceAtLeast(1f)
        val zoom = (hostWidth / wantPx).coerceIn(0.25f, 6f)
        val w = (hostWidth / zoom).toInt()
        val h = (hostHeight / zoom).toInt()
        val lp = web.layoutParams ?: return
        if (!force && lp.width == w && lp.height == h) return
        post {
            lp.width = w
            lp.height = h
            web.pivotX = 0f
            web.pivotY = 0f
            web.scaleX = zoom
            web.scaleY = zoom
            web.layoutParams = lp
            logger.log("fit: host=${hostWidth}x$hostHeight scale=$scale zoom=$zoom layout=${w}x$h want=$pageWidthCss")
        }
    }

    /**
     * Asks the page how wide it actually came out, and corrects the layout if that is not the
     * width that was asked for.
     *
     * This is the part that was missing. Every previous attempt computed the layout from a scale
     * factor it had no way to check, so a wrong factor produced a wrong viewport and the only
     * evidence was a photo of the car screen. The page knows the answer exactly: window.innerWidth
     * is the viewport in CSS pixels, so the real factor is simply the layout width divided by it.
     * One round trip per page, and only the first one usually changes anything.
     */
    private fun measureViewport() {
        val laidOut = web.layoutParams?.width ?: return
        if (laidOut <= 1) return
        web.evaluateJavascript("(function(){return window.innerWidth||document.documentElement.clientWidth||0})()") { value ->
            val css = value?.trim()?.removeSurrounding("\"")?.toFloatOrNull() ?: return@evaluateJavascript
            if (css < 1f) return@evaluateJavascript
            val measured = laidOut / css
            val known = deviceScale
            logger.log("viewport: layout=$laidOut css=$css -> scale=$measured (was ${if (known > 0f) known else resources.displayMetrics.density})")
            // Within a few per cent is the rounding in a page's own layout, not a wrong factor.
            if (known > 0f && kotlin.math.abs(measured - known) / known < 0.05f) return@evaluateJavascript
            deviceScale = measured
            val (hw, hh) = lastHost
            fitWeb(hw, hh, force = true)
            // Confirms the correction landed. The check above stops this going round again once
            // the measured factor and the one in use agree.
            main.postDelayed({ measureViewport() }, 600L)
        }
    }

    /**
     * Re-measures after the page has been moved to another screen. A view carries the size it had
     * in its old parent until something asks it to measure again, and the two screens here are
     * different shapes -- one full-bleed, one under a bar -- so the page was laid out for the
     * wrong height and drew off the bottom of the car's screen.
     */
    fun refit() {
        requestLayout()
        post {
            fitWeb(webHost.width, webHost.height, force = true)
            web.invalidate()
        }
    }

    /** Opens [url] the first time; later calls leave the page where the driver left it. */
    fun open(url: String) {
        if (loaded == url) return
        loaded = url
        web.loadUrl(url)
    }

    /** One step back in the page's history. False when there is none, so the host can leave the page. */
    fun goBack(): Boolean {
        if (!web.canGoBack()) return false
        web.goBack()
        return true
    }

    /**
     * Called when the layer is hidden. The page is deliberately NOT paused:
     * whatever is playing keeps playing, so the driver can listen to it with
     * Android Auto's map on screen and switch back to the picture at will.
     * Only the keyboard goes away, and the cookies are written out while we
     * have a quiet moment.
     */
    fun onHidden() {
        showKeyboard(false)
        CookieManager.getInstance().flush()
    }

    /**
     * Stops whatever is playing. Hiding the layer deliberately leaves it running so the driver can
     * listen with the map up, but once the car is gone there is nothing to listen on and the phone
     * would otherwise carry on playing to itself.
     */
    fun pausePlayback() {
        js("document.querySelectorAll('video,audio').forEach(function(m){try{m.pause();}catch(e){}})")
        web.onPause()
    }

    fun release() {
        CookieManager.getInstance().flush()
        web.destroy()
    }

    private fun showKeyboard(show: Boolean) {
        keyboard.visibility = if (show) View.VISIBLE else View.GONE
    }

    private fun js(script: String) = web.evaluateJavascript(script, null)

    companion object {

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
                c < ' ' || c == ' ' || c == ' ' || c == '<' -> append("\\u%04x".format(c.code))
                else -> append(c)
            }
            append('"')
        }

        /**
         * The embedded browser names itself with "; wv" and a "Version/4.0"
         * token, and many sites serve it a cut-down page or none at all.
         * Without them it reads as the phone's ordinary Chrome.
         */
        fun browserUserAgent(webViewUserAgent: String): String =
            webViewUserAgent.replace("; wv)", ")").replace(Regex(" Version/\\d+\\.\\d+"), "")
    }
}

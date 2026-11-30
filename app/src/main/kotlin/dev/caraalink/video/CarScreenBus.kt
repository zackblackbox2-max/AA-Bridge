package dev.caraalink.video

/**
 * Lets the phone drive what the car's screen shows while a session is up.
 *
 * The car screen's menu and streaming page only draw when Android Auto isn't
 * on screen, and the only way out of Android Auto from the car itself is its
 * Home key. A head unit that sends no key events therefore offers the driver
 * no way in at all, so the phone has to.
 *
 * The live [dev.caraalink.link.CarSession] fills these in when it starts and
 * clears them when it ends; null means no car is connected.
 */
object CarScreenBus {
    @Volatile
    var onShowMenu: (() -> Unit)? = null

    @Volatile
    var onShowYouTube: (() -> Unit)? = null

    val connected: Boolean get() = onShowMenu != null

    fun clear() {
        onShowMenu = null
        onShowYouTube = null
    }
}

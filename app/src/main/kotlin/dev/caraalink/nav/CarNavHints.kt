package dev.caraalink.nav

import android.app.Notification
import android.content.Context
import android.graphics.drawable.Drawable
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationManagerCompat
import dev.caraalink.settings.AppSettings
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The next turn, taken from the navigation app's own ongoing notification.
 *
 * While the streaming page covers Android Auto, Android Auto's video is dropped on the floor --
 * that is what stopped the page stuttering -- so the map underneath cannot be seen even in part.
 * Its directions are still spoken, but a turn coming up in 200 m is worth seeing as well as
 * hearing. Reading the notification costs nothing: it is posted whether or not anyone looks at
 * it, carries the manoeuvre arrow as its icon, and needs no second session or second decoder.
 */
object CarNavHints {

    /** A manoeuvre as the navigation app describes it; [icon] is the app's own arrow. */
    data class Hint(val title: String, val detail: String?, val icon: Drawable?)

    /** The apps whose ongoing notification is a set of directions rather than an advert. */
    private val NAV_PACKAGES = setOf(
        "com.google.android.apps.maps",
        "com.waze",
        "com.google.android.apps.navlite",
    )

    internal fun isNavigator(packageName: String) = packageName in NAV_PACKAGES

    @Volatile
    var current: Hint? = null
        private set

    private val watchers = CopyOnWriteArrayList<(Hint?) -> Unit>()

    /** Called straight away with what is current, then on every change. Never on the main thread. */
    fun watch(watcher: (Hint?) -> Unit) {
        watchers += watcher
        watcher(current)
    }

    fun unwatch(watcher: (Hint?) -> Unit) {
        watchers -= watcher
    }

    internal fun post(hint: Hint?) {
        if (hint?.title == current?.title && hint?.detail == current?.detail) return
        current = hint
        watchers.forEach { runCatching { it(hint) } }
    }

    /** Whether the driver has given us notification access; without it the service is never bound. */
    fun hasAccess(context: Context): Boolean =
        NotificationManagerCompat.getEnabledListenerPackages(context).contains(context.packageName)

    fun enabled(context: Context) = AppSettings.navBanner(context) && hasAccess(context)
}

/**
 * Reads the navigation app's ongoing notification and nothing else. Every other notification is
 * dropped on the line it arrives on, and none of them is stored, logged or sent anywhere.
 */
class CarNavListener : NotificationListenerService() {

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        if (!CarNavHints.isNavigator(sbn.packageName)) return
        // Ongoing means a drive in progress. The rest -- trip ratings, offers, traffic alerts --
        // are not directions and have no business on the car screen.
        if (!sbn.isOngoing) return
        val extras = sbn.notification.extras
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        if (title.isEmpty()) return
        val detail = listOfNotNull(
            extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim(),
            extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()?.trim(),
        ).filter { it.isNotEmpty() }.joinToString("  ·  ").ifEmpty { null }
        val icon = runCatching { sbn.notification.smallIcon?.loadDrawable(this) }.getOrNull()
        CarNavHints.post(CarNavHints.Hint(title, detail, icon))
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        if (CarNavHints.isNavigator(sbn.packageName)) CarNavHints.post(null)
    }

    override fun onListenerDisconnected() {
        CarNavHints.post(null)
    }
}

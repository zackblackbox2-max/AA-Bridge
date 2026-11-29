package dev.caraalink.wireless

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import androidx.annotation.RequiresApi
import dev.caraalink.diagnostics.DiagnosticLogger

/**
 * Asks Android to join the car's hotspot now, rather than waiting for it to decide.
 *
 * A phone sitting on a network it likes will not leave it quickly: a log from a car with the house
 * Wi-Fi still in range showed seventeen seconds between the car's Bluetooth connecting and the
 * phone joining the car's network. [WifiNetworkSpecifier] is the only way an app may ask for a
 * named network since Android 10. The driver approves it once in a system dialog; Android 12 and
 * newer remember that approval for the same app and network.
 *
 * The request only forces the association. Everything after it -- the gateway, the hello, the
 * car connecting back -- runs exactly as it does when the phone joined on its own, so this adds
 * no new path through the transport.
 *
 * Off unless the driver turns it on, because on a phone with one Wi-Fi radio this drops whatever
 * network it was using for as long as the session lasts.
 */
object CarWifi {

    private var callback: ConnectivityManager.NetworkCallback? = null

    /** Android 10 is where [WifiNetworkSpecifier] arrived; the app's minimum is 10. */
    fun isAvailable(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q

    private fun manager(context: Context): ConnectivityManager? =
        runCatching { context.applicationContext.getSystemService(ConnectivityManager::class.java) }.getOrNull()

    /**
     * Asks for [ssid] and calls [onReady] once Android has joined it. Safe to call when already
     * joined: the request completes immediately. Releases any previous request first.
     */
    @RequiresApi(Build.VERSION_CODES.Q)
    fun request(context: Context, ssid: String, logger: DiagnosticLogger, onReady: () -> Unit) {
        release(context)
        val cm = manager(context) ?: return logger.log("car Wi-Fi: no connectivity service")
        val specifier = WifiNetworkSpecifier.Builder().setSsid(ssid).build()
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            // A head unit's hotspot has no internet, and Android would otherwise hold the request open.
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(specifier)
            .build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                val iface = runCatching { cm.getLinkProperties(network)?.interfaceName }.getOrNull()
                logger.log("car Wi-Fi: joined '$ssid'${if (iface != null) " on $iface" else ""}")
                onReady()
            }

            override fun onUnavailable() {
                // Declined in the dialog, out of range, or the timeout ran out. The ordinary scan
                // loop keeps running either way, so this costs nothing but the wait.
                logger.log("car Wi-Fi: '$ssid' not joined")
            }

            override fun onLost(network: Network) = logger.log("car Wi-Fi: '$ssid' lost")
        }
        callback = cb
        logger.log("car Wi-Fi: asking Android to join '$ssid'")
        runCatching { cm.requestNetwork(request, cb, REQUEST_TIMEOUT_MS) }
            .onFailure {
                callback = null
                logger.log("car Wi-Fi: request refused ($it)")
            }
    }

    /** Drops the request, which is what lets Android go back to its usual network. */
    fun release(context: Context) {
        val cb = callback ?: return
        callback = null
        runCatching { manager(context)?.unregisterNetworkCallback(cb) }
    }

    /** Long enough for the driver to answer the dialog the first time. */
    private const val REQUEST_TIMEOUT_MS = 60_000
}

package dev.caraalink.wireless

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import dev.caraalink.MainActivity
import dev.caraalink.R
import dev.caraalink.connection.ConnectionStateHolder
import dev.caraalink.diagnostics.DiagnosticLogger
import dev.caraalink.service.UsbLinkForegroundService
import dev.caraalink.settings.AppSettings
import dev.caraalink.ui.NEARBY_PERMISSION
import dev.caraalink.ui.shouldAutoConnect

/**
 * The car's Bluetooth as the cue that the driver just got in. The phone joins
 * it by itself on every drive, long before anyone opens an app, so that is
 * when the wireless link to the car screen is started.
 */
object CarBluetooth {

    data class Paired(val name: String, val address: String, val deviceClass: Int?)

    // BluetoothClass.Device.AUDIO_VIDEO_CAR_AUDIO and AUDIO_VIDEO_HANDSFREE.
    private const val CLASS_CAR_AUDIO = 0x0420
    private const val CLASS_HANDSFREE = 0x0408

    internal fun isCar(deviceClass: Int?): Boolean = deviceClass == CLASS_CAR_AUDIO || deviceClass == CLASS_HANDSFREE

    /** Car kits first, then everything else, each by name. */
    internal fun carsFirst(devices: List<Paired>): List<Paired> =
        devices.sortedWith(compareBy<Paired> { !isCar(it.deviceClass) }.thenBy { it.name.lowercase() })

    /** Only the chosen car's Bluetooth starts a connect, and only when one could be started by hand. */
    internal fun shouldStart(carAddress: String?, connectedAddress: String?, canConnect: Boolean): Boolean =
        carAddress != null && carAddress.equals(connectedAddress, ignoreCase = true) && canConnect

    /**
     * Whether a search started from the background can find the car. Up to
     * Android 12L a Wi-Fi Direct scan counts as location access, and from
     * Android 11 a service started from the background gets none, so on 11
     * to 12L the scan would run for nothing: there the driver is asked for a
     * tap instead.
     */
    internal fun canSearchFromBackground(sdk: Int): Boolean = sdk < Build.VERSION_CODES.R || sdk >= Build.VERSION_CODES.TIRAMISU

    /**
     * Starts the wireless search for a car that just turned up. Called from the ACL_CONNECTED
     * receiver and from [CarCompanionService]; only the latter is normally allowed to start a
     * foreground service from the background, so the refusal here is the expected path for the
     * receiver and falls back to a notification.
     */
    fun startSearch(context: Context, carName: String) {
        val log = DiagnosticLogger(context, "wireless")
        val start = Intent(context, UsbLinkForegroundService::class.java)
            .setAction(UsbLinkForegroundService.ACTION_START_WIRELESS)
            .putExtra(UsbLinkForegroundService.EXTRA_AUTO, true)
        try {
            context.startForegroundService(start)
            log.log("wireless search started for '$carName'")
        } catch (e: Exception) {
            log.log("background start refused ($e) -- asking for a tap")
            notifyTapToConnect(context, carName)
        }
    }

    /**
     * Whether the car's Bluetooth is connected to the phone right now.
     *
     * Null when it cannot be told -- no car chosen, Bluetooth off, the Connect permission not
     * granted, or the profile proxy not answering in time. Null is not "no": a check of mine
     * being wrong must never be what stops the app connecting, so callers treat it as a yes.
     */
    @SuppressLint("MissingPermission")
    fun carConnected(context: Context): Boolean? {
        val car = AppSettings.carBluetooth(context) ?: CarCompanion.associated(context) ?: return null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) {
            return null
        }
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter ?: return null
        if (!adapter.isEnabled) return false
        // A2DP and headset are the profiles a car kit joins; either one up means the driver is in it.
        for (profile in intArrayOf(android.bluetooth.BluetoothProfile.A2DP, android.bluetooth.BluetoothProfile.HEADSET)) {
            val connected = connectedOn(context, adapter, profile) ?: continue
            if (connected.any { it.address.equals(car.address, ignoreCase = true) }) return true
        }
        return false
    }

    /** The proxy arrives on a callback, so this waits briefly for it rather than guessing. */
    @SuppressLint("MissingPermission")
    private fun connectedOn(
        context: Context,
        adapter: android.bluetooth.BluetoothAdapter,
        profile: Int,
    ): List<BluetoothDevice>? {
        val done = java.util.concurrent.CountDownLatch(1)
        val found = java.util.concurrent.atomic.AtomicReference<List<BluetoothDevice>?>(null)
        val listener = object : android.bluetooth.BluetoothProfile.ServiceListener {
            override fun onServiceConnected(p: Int, proxy: android.bluetooth.BluetoothProfile) {
                found.set(runCatching { proxy.connectedDevices }.getOrNull())
                runCatching { adapter.closeProfileProxy(p, proxy) }
                done.countDown()
            }
            override fun onServiceDisconnected(p: Int) = done.countDown()
        }
        if (!runCatching { adapter.getProfileProxy(context, listener, profile) }.getOrDefault(false)) return null
        runCatching { done.await(600, java.util.concurrent.TimeUnit.MILLISECONDS) }
        return found.get()
    }

    /**
     * Tells a running service to give up a search that has not reached the car. Started only if
     * the service is already up: nothing is woken to be told to stop.
     */
    fun stopSearch(context: Context) {
        val stop = Intent(context, UsbLinkForegroundService::class.java)
            .setAction(UsbLinkForegroundService.ACTION_STOP_WIRELESS_SEARCH)
        runCatching { context.startService(stop) }
    }

    /** One tap opens the app, which connects by itself, for when Android refuses the background start. */
    fun notifyTapToConnect(context: Context, carName: String) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(
            NotificationChannel(TAP_CHANNEL_ID, context.getString(R.string.fgs_channel), NotificationManager.IMPORTANCE_DEFAULT),
        )
        val open = PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val n = NotificationCompat.Builder(context, TAP_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_bridge)
            .setContentTitle(context.getString(R.string.app_name))
            .setContentText(context.getString(R.string.wireless_open_to_reconnect, carName))
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        runCatching { manager.notify(TAP_NOTIFICATION_ID, n) }
    }

    private const val TAP_CHANNEL_ID = "car_nearby"
    private const val TAP_NOTIFICATION_ID = 6

    /** Paired devices can be read without asking up to Android 11; from 12 it takes Nearby devices. */
    fun hasPermission(context: Context): Boolean = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
        context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    /**
     * Records the car's Bluetooth device the first time a wireless session works, so the
     * ACL_CONNECTED broadcast has something to match on later.
     *
     * Installing a new build clears this along with every other setting, and until it is set the
     * receiver returns on its first line -- which is why auto-connect kept going missing after an
     * update. Only acts when exactly one paired device reports itself as a car kit; with none or
     * several there is nothing to infer and Settings stays the way to say which.
     */
    @SuppressLint("MissingPermission")
    fun rememberCarIfUnset(context: Context) {
        if (AppSettings.carBluetooth(context) != null) return
        if (!hasPermission(context)) return
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter ?: return
        val cars = runCatching {
            adapter.bondedDevices.orEmpty()
                .filter { isCar(it.bluetoothClass?.deviceClass) }
                .map { RememberedCar(it.name ?: it.address, it.address) }
        }.getOrDefault(emptyList())
        val log = DiagnosticLogger(context, "wireless")
        if (cars.size != 1) {
            log.log("no car Bluetooth device remembered: ${cars.size} paired car kits, needs choosing in Settings")
            return
        }
        AppSettings.setCarBluetooth(context, cars[0])
        log.log("remembered '${cars[0].name}' as the car's Bluetooth device")
    }

    /** The phone's paired Bluetooth devices, for choosing which one is the car. */
    @SuppressLint("MissingPermission")
    fun paired(context: Context): List<RememberedCar> {
        if (!hasPermission(context)) return emptyList()
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter ?: return emptyList()
        val devices = runCatching {
            adapter.bondedDevices.orEmpty().map { Paired(it.name ?: it.address, it.address, it.bluetoothClass?.deviceClass) }
        }.getOrDefault(emptyList())
        return carsFirst(devices).map { RememberedCar(it.name, it.address) }
    }
}

/**
 * Starts the wireless search when the phone connects to the Bluetooth device chosen in Settings,
 * and gives it up again when that device disconnects.
 */
class CarBluetoothReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        // Protected broadcasts: only the system can send these, so they can't be faked by another app.
        val connected = when (intent.action) {
            BluetoothDevice.ACTION_ACL_CONNECTED -> true
            BluetoothDevice.ACTION_ACL_DISCONNECTED -> false
            else -> return
        }
        @Suppress("DEPRECATION")
        val device = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)
        // Settings' own choice first, then the companion association's device. Associating a car
        // never set the Settings value, so without this fallback the association was the only thing
        // that could wake us -- and on a phone where its callback never arrives, nothing did.
        val car = AppSettings.carBluetooth(context)
            ?: (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) CarCompanion.associated(context) else null)
            ?: return
        if (!connected) {
            // Only our own car: every other device disconnects all day and is none of our business.
            if (car.address.equals(device?.address, ignoreCase = true)) CarBluetooth.stopSearch(context)
            return
        }
        val wirelessCar = AppSettings.wirelessCar(context)
        val canScan = context.checkSelfPermission(NEARBY_PERMISSION) == PackageManager.PERMISSION_GRANTED
        val snapshot = ConnectionStateHolder.snapshot
        val canConnect = canScan && shouldAutoConnect(snapshot, wirelessCar != null)
        val log = DiagnosticLogger(context, "wireless")
        if (!CarBluetooth.shouldStart(car.address, device?.address, canConnect)) {
            // Only for our own car: other Bluetooth devices connect all day and are none of our business.
            if (car.address.equals(device?.address, ignoreCase = true)) {
                log.log(
                    "car Bluetooth connected but not starting: remembered=${wirelessCar != null} " +
                        "nearby=$canScan link=${snapshot.link} phase=${snapshot.phase} wireless=${snapshot.wireless}",
                )
            }
            return
        }

        // This used to stand aside whenever an association existed, on the grounds that
        // CarCompanionService does the job properly and acting here too would race it. That made
        // the association a single point of failure: where its callback never arrives -- which is
        // what this car's logs show -- nothing started at all. Both now fire, and the service
        // ignores the second trigger for a search it is already running.
        if (!CarBluetooth.canSearchFromBackground(Build.VERSION.SDK_INT)) {
            log.log("car Bluetooth connected -- this Android version can't scan from the background, asking for a tap")
            CarBluetooth.notifyTapToConnect(context, wirelessCar?.name ?: car.name)
            return
        }
        log.log("car Bluetooth connected -- starting the wireless search")
        CarBluetooth.startSearch(context, wirelessCar?.name ?: car.name)
    }
}

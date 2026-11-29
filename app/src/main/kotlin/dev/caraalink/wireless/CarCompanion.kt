package dev.caraalink.wireless

import android.annotation.SuppressLint
import android.companion.AssociationInfo
import android.companion.AssociationRequest
import android.companion.BluetoothDeviceFilter
import android.companion.CompanionDeviceManager
import android.content.Context
import android.content.IntentSender
import android.os.Build
import androidx.annotation.RequiresApi
import dev.caraalink.diagnostics.DiagnosticLogger

/**
 * The car as a *companion device*.
 *
 * An ordinary ACL_CONNECTED receiver can see the car connect but cannot act on it: since Android 12
 * a background receiver may not start a foreground service, so the best it manages is a notification
 * asking for a tap. An association changes that. The system itself calls
 * [CarCompanionService.onDeviceAppeared] when the associated device turns up, and an app holding
 * REQUEST_COMPANION_START_FOREGROUND_SERVICES_FROM_BACKGROUND is allowed to start the service from
 * there -- so the car comes up with nothing touched.
 *
 * Associating needs Android 13, where [CompanionDeviceManager.associate] reports the finished
 * association straight to its callback. Below that the receiver in CarBluetooth.kt still runs.
 */
object CarCompanion {

    /** Whether this phone can associate at all. */
    fun isSupported(context: Context): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            context.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_COMPANION_DEVICE_SETUP)

    private fun manager(context: Context): CompanionDeviceManager? =
        runCatching { context.getSystemService(CompanionDeviceManager::class.java) }.getOrNull()

    /** The associated car, or null. Its name is what Settings shows. */
    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    @SuppressLint("MissingPermission")
    fun associated(context: Context): RememberedCar? = runCatching {
        manager(context)?.myAssociations?.firstOrNull()?.let { info ->
            RememberedCar(info.displayName?.toString() ?: info.deviceMacAddress?.toString() ?: "car", macOf(info) ?: return@let null)
        }
    }.getOrNull()

    private fun macOf(info: AssociationInfo): String? = info.deviceMacAddress?.toString()

    /**
     * Associates one already-chosen device, by address.
     *
     * An unfiltered request makes the system scan, and a head unit that is paired but not in
     * pairing mode never shows up in that scan -- so the driver picks from the paired list first
     * and this only confirms that one device.
     *
     * [onPending] gets the dialog to launch; [onCreated] arrives once the driver confirms.
     */
    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    fun associate(
        context: Context,
        address: String,
        onPending: (IntentSender) -> Unit,
        onCreated: (RememberedCar) -> Unit,
        onFailed: (CharSequence?) -> Unit,
    ) {
        val cdm = manager(context) ?: return onFailed("no companion service")
        val request = AssociationRequest.Builder()
            .addDeviceFilter(BluetoothDeviceFilter.Builder().setAddress(address).build())
            .setSingleDevice(true)
            .build()
        DiagnosticLogger(context, "wireless").log("companion: asking to associate $address")
        runCatching {
            cdm.associate(request, context.mainExecutor, object : CompanionDeviceManager.Callback() {
            override fun onAssociationPending(intentSender: IntentSender) = onPending(intentSender)

            override fun onAssociationCreated(associationInfo: AssociationInfo) {
                val mac = macOf(associationInfo)
                if (mac == null) {
                    onFailed("no address")
                    return
                }
                observe(context, mac)
                onCreated(RememberedCar(associationInfo.displayName?.toString() ?: mac, mac))
            }

            override fun onFailure(error: CharSequence?) {
                DiagnosticLogger(context, "wireless").log("companion: association failed ($error)")
                onFailed(error)
            }
            })
        }.onFailure {
            DiagnosticLogger(context, "wireless").log("companion: associate threw ($it)")
            onFailed(it.message)
        }
    }

    /**
     * Asks the system to watch for the car and wake [CarCompanionService] when it appears.
     * Without this the association exists but nothing is ever called.
     */
    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    @SuppressLint("MissingPermission")
    fun observe(context: Context, address: String) {
        val log = DiagnosticLogger(context, "wireless")
        runCatching { manager(context)?.startObservingDevicePresence(address) }
            .onSuccess { log.log("companion: watching for $address") }
            .onFailure { log.log("companion: can't watch $address ($it)") }
    }

    /** Re-arms the watch after a reboot or a reinstall; harmless when already watching. */
    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    fun observeAssociated(context: Context) {
        val car = associated(context)
        if (car == null) DiagnosticLogger(context, "wireless").log("companion: no association yet")
        else observe(context, car.address)
    }

    /** Drops every association, which also stops the watch. */
    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    @SuppressLint("MissingPermission")
    fun forget(context: Context) {
        val cdm = manager(context) ?: return
        runCatching {
            for (info in cdm.myAssociations) {
                // Pulled out of the lambda: Kotlin treats `continue` inside an inline lambda as experimental.
                val mac = info.deviceMacAddress?.toString()
                if (mac != null) runCatching { cdm.stopObservingDevicePresence(mac) }
                cdm.disassociate(info.id)
            }
        }
    }
}

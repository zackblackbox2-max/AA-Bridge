package dev.caraalink.wireless

import android.companion.AssociationInfo
import android.companion.CompanionDeviceService
import android.os.Build
import androidx.annotation.RequiresApi
import dev.caraalink.diagnostics.DiagnosticLogger

/**
 * The system wakes this when the associated car turns up, and an app holding
 * REQUEST_COMPANION_START_FOREGROUND_SERVICES_FROM_BACKGROUND may start a foreground service from
 * here -- the one place a background start is allowed. [CarBluetooth.startSearch] still falls back
 * to a notification if the start is refused anyway.
 */
@RequiresApi(Build.VERSION_CODES.TIRAMISU)
class CarCompanionService : CompanionDeviceService() {

    override fun onDeviceAppeared(associationInfo: AssociationInfo) {
        val name = associationInfo.displayName?.toString() ?: associationInfo.deviceMacAddress?.toString() ?: "car"
        DiagnosticLogger(this, "wireless").log("companion: '$name' appeared")
        dev.caraalink.settings.AppSettings.setCarBtConnected(this, true)
        CarBluetooth.startSearch(this, name)
    }

    override fun onDeviceDisappeared(associationInfo: AssociationInfo) {
        // A search that has not reached the car yet is called off: the car is out of range, so
        // there is nothing for a Wi-Fi Direct scan every eight seconds to find. A session that is
        // already streaming is left alone -- the link's own reconnect window covers a car that
        // drops out briefly, which happens often enough while parked.
        DiagnosticLogger(this, "wireless").log("companion: device disappeared")
        dev.caraalink.settings.AppSettings.setCarBtConnected(this, false)
        CarBluetooth.stopSearch(this)
    }
}

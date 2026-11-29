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
        CarBluetooth.startSearch(this, name)
    }

    override fun onDeviceDisappeared(associationInfo: AssociationInfo) {
        // Nothing: the link's own watchdog ends the session, and the car often drops out of range
        // briefly while parked.
    }
}

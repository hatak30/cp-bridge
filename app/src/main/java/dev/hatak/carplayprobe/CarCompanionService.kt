package dev.hatak.carplayprobe

import android.companion.AssociationInfo
import android.companion.CompanionDeviceService
import android.os.Build
import androidx.annotation.RequiresApi

/**
 * The OS binds this when the associated car appears/disappears on Bluetooth (see [CarCompanion]). On
 * appear, [AutoStart.trigger] starts a session. API 33+ (gated by the feature being Android-13-only).
 */
@RequiresApi(Build.VERSION_CODES.TIRAMISU)
class CarCompanionService : CompanionDeviceService() {
    // onDeviceAppeared(AssociationInfo) is the API 33 callback; API 35 deprecates it for
    // onDevicePresenceEvent, but this one is correct and present through API 36.
    @Suppress("OVERRIDE_DEPRECATION")
    override fun onDeviceAppeared(associationInfo: AssociationInfo) {
        LogBus.init(applicationContext)
        LogBus.log("autostart: car appeared (association ${associationInfo.id})")
        AutoStart.trigger(applicationContext)
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun onDeviceDisappeared(associationInfo: AssociationInfo) {
        LogBus.log("autostart: car disappeared (association ${associationInfo.id})")
    }
}

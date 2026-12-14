package dev.hatak.carplayprobe

import android.annotation.SuppressLint
import android.companion.AssociationInfo
import android.companion.AssociationRequest
import android.companion.BluetoothDeviceFilter
import android.companion.CompanionDeviceManager
import android.content.Context
import android.content.IntentSender
import android.os.Build
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.IntentSenderRequest

/**
 * CompanionDeviceManager wrapper for [AutoStart]. Associating the car once (a one-time system dialog)
 * lets the OS wake the app and start a foreground service when that car connects over Bluetooth. We then
 * observe the car's presence so [CarCompanionService.onDeviceAppeared] fires. Android 13+ (the dialog and
 * the AssociationInfo callbacks are API 33); below that the feature is hidden.
 */
object CarCompanion {
    fun supported(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU

    private fun cdm(ctx: Context) = ctx.getSystemService(CompanionDeviceManager::class.java)

    @SuppressLint("NewApi")
    fun isAssociated(ctx: Context): Boolean {
        if (!supported()) return false
        return runCatching { cdm(ctx)?.myAssociations?.isNotEmpty() == true }.getOrDefault(false)
    }

    /**
     * Begin the one-time association for the paired [carMac]. The car must be connected/nearby so the
     * system chooser can find it. The chooser is launched through [launcher]; on confirm the association
     * is created and we start observing. [onError] reports a user-facing message.
     */
    @SuppressLint("NewApi")
    fun associate(ctx: Context, carMac: String, launcher: ActivityResultLauncher<IntentSenderRequest>,
                  onError: (String) -> Unit) {
        if (!supported()) { onError("Auto-start needs Android 13 or newer."); return }
        val mgr = cdm(ctx) ?: run { onError("This phone has no companion-device service."); return }
        val filter = BluetoothDeviceFilter.Builder().setAddress(carMac).build()
        val request = AssociationRequest.Builder().addDeviceFilter(filter).setSingleDevice(true).build()
        mgr.associate(request, ctx.mainExecutor, object : CompanionDeviceManager.Callback() {
            override fun onAssociationPending(intentSender: IntentSender) {
                runCatching { launcher.launch(IntentSenderRequest.Builder(intentSender).build()) }
                    .onFailure { onError("Couldn't open the pairing dialog: ${it.message}") }
            }
            override fun onAssociationCreated(associationInfo: AssociationInfo) { onAssociated(ctx, associationInfo) }
            override fun onFailure(error: CharSequence?) {
                onError(error?.toString() ?: "Couldn't find the car — connect it first, then try again.")
            }
        })
    }

    /** Fallback when the result arrives as an Activity result rather than onAssociationCreated. */
    fun onAssociationResultOk(ctx: Context) {
        val car = CarPairing.pairedCar(ctx) ?: return
        startObserving(ctx, car)
        AutoStart.setEnabled(ctx, true)
        LogBus.log("autostart: association complete; observing the car's Bluetooth presence")
    }

    @SuppressLint("NewApi")
    private fun onAssociated(ctx: Context, info: AssociationInfo) {
        AutoStart.setAssociationId(ctx, info.id)
        val mac = runCatching { info.deviceMacAddress?.toString() }.getOrNull() ?: CarPairing.pairedCar(ctx)
        if (mac != null) startObserving(ctx, mac)
        AutoStart.setEnabled(ctx, true)
        LogBus.log("autostart: association ${info.id} created; observing presence of $mac")
    }

    @SuppressLint("NewApi", "MissingPermission")
    fun startObserving(ctx: Context, carMac: String) {
        if (!supported()) return
        @Suppress("DEPRECATION")
        runCatching { cdm(ctx)?.startObservingDevicePresence(carMac) }
            .onFailure { LogBus.log("autostart: startObservingDevicePresence failed: ${it.message}") }
    }

    /** Turn the feature off: stop observing and drop the association(s). */
    @SuppressLint("NewApi", "MissingPermission")
    fun stop(ctx: Context) {
        AutoStart.setEnabled(ctx, false)
        if (!supported()) return
        val mgr = cdm(ctx) ?: return
        runCatching {
            @Suppress("DEPRECATION")
            CarPairing.pairedCar(ctx)?.let { mgr.stopObservingDevicePresence(it) }
            mgr.myAssociations.forEach { a -> runCatching { mgr.disassociate(a.id) } }
        }.onFailure { LogBus.log("autostart: stop failed: ${it.message}") }
        LogBus.log("autostart: disabled; association removed")
    }
}

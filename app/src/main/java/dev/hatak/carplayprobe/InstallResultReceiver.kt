package dev.hatak.carplayprobe

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller

/**
 * Receives the status of a [PackageInstaller] session started by [Updater.install]. On the first callback
 * the system asks for user confirmation (STATUS_PENDING_USER_ACTION) and hands us the confirm Intent to
 * launch — this is the normal install dialog, with no app chooser. Later it reports success/failure.
 */
class InstallResultReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        when (val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, Int.MIN_VALUE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                confirm?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                runCatching { ctx.startActivity(confirm) }
            }
            PackageInstaller.STATUS_SUCCESS ->
                android.util.Log.i("CarPlayProbe", "update: install SUCCESS")
            else ->
                android.util.Log.w("CarPlayProbe", "update: install status=$status msg=" +
                    intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE))
        }
    }

    companion object { const val ACTION = "dev.hatak.carplayprobe.INSTALL_RESULT" }
}

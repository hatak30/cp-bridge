package dev.hatak.carplayprobe

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat

/**
 * "Auto-start in the car": when on, the app starts a session by itself the moment the paired car connects
 * over Bluetooth. Opt-in, off by default. It leans on a one-time CompanionDeviceManager association (see
 * [CarCompanion]) that both wakes the app in the background and grants it the foreground-service-start
 * permission Android needs.
 *
 * It is a best-effort, no-toggle attempt (the [AppRestart.EXTRA_AUTO_START] path, which skips the Bluetooth
 * off/on dance): on phones where CarPlay sits inside the car's first-15 SDP window it just comes up; where
 * it doesn't, nothing streams and the user falls back to the manual Start button (which does the BT
 * toggle re-roll). So the manual button always stays as the fallback —(manual pairing stays as the fallback).
 */
object AutoStart {
    private const val PREFS = "autostart"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_ASSOC = "association_id"

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun enabled(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_ENABLED, false)
    fun setEnabled(ctx: Context, on: Boolean) = prefs(ctx).edit().putBoolean(KEY_ENABLED, on).apply()

    fun associationId(ctx: Context): Int = prefs(ctx).getInt(KEY_ASSOC, -1)
    fun setAssociationId(ctx: Context, id: Int) = prefs(ctx).edit().putInt(KEY_ASSOC, id).apply()

    @Volatile private var lastTriggerMs = 0L

    /** The paired car appeared on Bluetooth: start a session once (debounced), unless one is already up.
     *  Reuses the proven auto-start path (via [ProbeService.ACTION_AUTO_START] -> MainActivity). */
    fun trigger(ctx: Context) {
        if (!enabled(ctx)) return
        if (CarStatus.serverRunning) { LogBus.log("autostart: a session is already running — ignoring"); return }
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastTriggerMs < 15_000) return   // one start per connect (the car may reconnect a few times)
        lastTriggerMs = now
        LogBus.log("autostart: car connected — starting a session (no toggle; press Start if nothing appears)")
        runCatching {
            ContextCompat.startForegroundService(ctx, Intent(ctx, ProbeService::class.java)
                .setAction(ProbeService.ACTION_AUTO_START))
        }.onFailure { LogBus.log("autostart: couldn't start from the background (${it.message}) — open the app and press Start") }
    }
}

package dev.hatak.carplayprobe

import android.content.Context
import android.media.AudioManager

/**
 * While media audio goes to the car, mute the phone's own media volume: playback capture is taken
 * before the phone volume is applied (desk-measured: full level with volume 0), so the car still gets
 * full sound while the phone speaker stays silent; the car's volume knob controls loudness. The
 * saved level is persisted so it's restored even if the app died mid-session.
 */
object PhoneVolume {
    private const val PREFS = "phone_volume"
    private const val KEY = "saved_music_volume"

    fun muteForCar(ctx: Context) {
        val am = ctx.getSystemService(AudioManager::class.java) ?: return
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!prefs.contains(KEY)) prefs.edit().putInt(KEY, am.getStreamVolume(AudioManager.STREAM_MUSIC)).apply()
        try { am.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0) } catch (e: Throwable) { LogBus.log("audio: mute failed: $e") }
        LogBus.log("audio: phone media volume muted while playing in the car (saved ${prefs.getInt(KEY, -1)})")
    }

    /** Restore the saved level if we muted it (safe to call any time). */
    fun restore(ctx: Context) {
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!prefs.contains(KEY)) return
        val v = prefs.getInt(KEY, -1)
        val am = ctx.getSystemService(AudioManager::class.java)
        if (am != null && v >= 0) try { am.setStreamVolume(AudioManager.STREAM_MUSIC, v, 0) } catch (_: Throwable) {}
        prefs.edit().remove(KEY).apply()
        LogBus.log("audio: phone media volume restored to $v")
    }
}

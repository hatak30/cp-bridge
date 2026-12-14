package dev.hatak.carplayprobe

import android.content.Context

/**
 * Which CarPlay audio channel carries the phone's sound to the car: 1 = media (AAC-LC, type 102),
 * 4 = navigation/"default" channel (AAC-ELD). The W app (box wireless libs) always uses media — the
 * BMW media SETUP the box sends, the one that works (2026-10-14). The current app (wired libs, which
 * can't build that SETUP) keeps its old default, the default channel.
 */
object CarAudioPref {
    const val NAVI_PCM = 4
    const val MEDIA_AAC = 1
    private const val PREFS = "car_audio"
    private const val KEY = "channel3"

    fun get(ctx: Context): Int = if (BuildConfig.BOX_WIRELESS_LIBS) MEDIA_AAC
        else ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY, NAVI_PCM)
}

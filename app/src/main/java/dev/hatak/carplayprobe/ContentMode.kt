package dev.hatak.carplayprobe

import android.content.Context

/** What the car screen shows: the CarPlay video source, and where car touches are delivered. */
enum class ContentMode {
    MIRROR,          // the phone's own screen (MediaProjection) + touches via MirrorTouchService (the default)
    ANDROID_AUTO,    // Android Auto's car UI
    TEST_PATTERN;    // our animated test pattern + touches into our own window

    companion object {
        private const val PREFS = "car_content"
        private const val KEY = "mode"
        @Volatile private var cached: ContentMode? = null

        fun get(ctx: Context?): ContentMode {
            cached?.let { return it }
            val name = ctx?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)?.getString(KEY, null)
            return (name?.let { runCatching { valueOf(it) }.getOrNull() } ?: MIRROR).also { cached = it }
        }

        fun set(ctx: Context, mode: ContentMode) {
            cached = mode
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, mode.name).apply()
        }
    }
}

package dev.hatak.carplayprobe

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.service.notification.NotificationListenerService
import androidx.core.app.NotificationManagerCompat

/**
 * Track info on the car's own displays. The BMW asks for "now playing" at every connection (iAP2
 * StartNowPlayingUpdates); we answer from the phone's active media session (Spotify, YouTube Music, …), in
 * Mirror and Android Auto modes alike. Reading other apps' sessions needs notification access
 * ([MediaNotificationListener]), which the user grants once.
 */
object NowPlaying {
    private val main = Handler(Looper.getMainLooper())
    private var app: Context? = null
    private var manager: MediaSessionManager? = null
    private var controller: MediaController? = null
    private var onChange: ((Iap2Control.Track?) -> Unit)? = null
    private var last: Iap2Control.Track? = null
    private var lastAt = 0L

    fun hasAccess(ctx: Context): Boolean =
        NotificationManagerCompat.getEnabledListenerPackages(ctx).contains(ctx.packageName)

    /** Android's notification-access screen, on our entry where the phone supports that. */
    fun openAccessSettings(ctx: Context) {
        val component = ComponentName(ctx, MediaNotificationListener::class.java).flattenToString()
        val tries = listOf(
            Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
                .putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, component),
            Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS),
        )
        for (i in tries) {
            if (runCatching { ctx.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess) return
        }
        LogBus.log("nowplaying: couldn't open notification access settings")
    }

    /** Follow the phone's media and report every change (and the current state at once). Any thread. */
    fun start(ctx: Context, onChange: (Iap2Control.Track?) -> Unit) {
        val app = ctx.applicationContext
        main.post {
            stopNow()
            this.app = app
            this.onChange = onChange
            if (!hasAccess(app)) {
                LogBus.log("nowplaying: no notification access, the car gets no track info")
                return@post
            }
            val m = app.getSystemService(MediaSessionManager::class.java)
            val me = ComponentName(app, MediaNotificationListener::class.java)
            try {
                m.addOnActiveSessionsChangedListener(sessionsListener, me, main)
                manager = m
                pick(m.getActiveSessions(me))
            } catch (e: SecurityException) {
                LogBus.log("nowplaying: media sessions not readable: ${e.message}")
            }
        }
    }

    fun stop() { main.post { stopNow() } }

    private fun stopNow() {
        manager?.let { runCatching { it.removeOnActiveSessionsChangedListener(sessionsListener) } }
        manager = null
        controller?.unregisterCallback(controllerCallback)
        controller = null
        onChange = null
        last = null; lastAt = 0L
    }

    private val sessionsListener = MediaSessionManager.OnActiveSessionsChangedListener { pick(it ?: emptyList()) }

    /** Follow the session that's playing, else the most recent one. */
    private fun pick(sessions: List<MediaController>) {
        val next = sessions.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING } ?: sessions.firstOrNull()
        if (next?.sessionToken != controller?.sessionToken) {
            controller?.unregisterCallback(controllerCallback)
            controller = next
            next?.registerCallback(controllerCallback, main)
            LogBus.log("nowplaying: following ${next?.packageName ?: "nothing"}")
        }
        report()
    }

    private val controllerCallback = object : MediaController.Callback() {
        override fun onMetadataChanged(metadata: MediaMetadata?) = report()
        override fun onPlaybackStateChanged(state: PlaybackState?) {
            // Another app may have started playing: re-pick on every play/pause, not only on session changes.
            val m = manager; val a = app
            val sessions = if (m != null && a != null)
                runCatching { m.getActiveSessions(ComponentName(a, MediaNotificationListener::class.java)) }.getOrNull() else null
            if (sessions != null) pick(sessions) else report()
        }
        override fun onSessionDestroyed() { controller = null; report() }
    }

    private fun report() {
        val t = controller?.let { track(it) }
        val prev = last
        // Skip what the car can work out itself: same track and state, position where it would be by now.
        if (prev != null && t != null && prev.copy(elapsedMs = 0) == t.copy(elapsedMs = 0)) {
            val expected = prev.elapsedMs + if (prev.status == Iap2Control.NP_PLAYING) SystemClock.elapsedRealtime() - lastAt else 0
            if (kotlin.math.abs(expected - t.elapsedMs) < 2000) return
        }
        if (prev == null && t == null && lastAt != 0L) return
        last = t; lastAt = SystemClock.elapsedRealtime()
        LogBus.log("nowplaying: ${t?.let { "'${it.title}' by '${it.artist}' status ${it.status} at ${it.elapsedMs / 1000}s" } ?: "nothing playing"}")
        onChange?.invoke(t)
    }

    private fun track(c: MediaController): Iap2Control.Track {
        val md = c.metadata
        val ps = c.playbackState
        val status = when (ps?.state) {
            PlaybackState.STATE_PLAYING, PlaybackState.STATE_BUFFERING, PlaybackState.STATE_FAST_FORWARDING,
            PlaybackState.STATE_REWINDING -> Iap2Control.NP_PLAYING
            PlaybackState.STATE_PAUSED -> Iap2Control.NP_PAUSED
            else -> Iap2Control.NP_STOPPED
        }
        var pos = ps?.position ?: 0L
        if (ps != null && ps.state == PlaybackState.STATE_PLAYING && ps.lastPositionUpdateTime > 0)
            pos += ((SystemClock.elapsedRealtime() - ps.lastPositionUpdateTime) * ps.playbackSpeed).toLong()
        val appName = runCatching {
            val pm = app?.packageManager
            pm?.getApplicationLabel(pm.getApplicationInfo(c.packageName, 0))?.toString()
        }.getOrNull()
        return Iap2Control.Track(
            title = md?.getString(MediaMetadata.METADATA_KEY_TITLE) ?: md?.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE),
            artist = md?.getString(MediaMetadata.METADATA_KEY_ARTIST) ?: md?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST),
            album = md?.getString(MediaMetadata.METADATA_KEY_ALBUM),
            durationMs = md?.getLong(MediaMetadata.METADATA_KEY_DURATION)?.takeIf { it > 0 },
            status = status,
            elapsedMs = pos.coerceAtLeast(0),
            appName = appName,
            appPackage = c.packageName,
        )
    }
}

/**
 * Exists only so the user can grant notification access, which is what lets [NowPlaying] read other
 * apps' media sessions. We never read or touch notifications.
 */
class MediaNotificationListener : NotificationListenerService()

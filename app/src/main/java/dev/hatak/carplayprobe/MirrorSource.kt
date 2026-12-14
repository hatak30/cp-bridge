package dev.hatak.carplayprobe

import android.content.Context
import android.graphics.PointF
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.Surface

/**
 * Mirror mode video source: the phone's own screen via MediaProjection, rendered into the
 * encoder's input surface at the car's resolution (the system letterboxes it, keeping aspect).
 *
 * Android 14+: a projection may create only ONE VirtualDisplay, and consent is per session. So we
 * create the display once and, when a new encoder starts (car reconnect), just point the same
 * display at the new surface with setSurface().
 */
object MirrorSource {
    @Volatile var projection: MediaProjection? = null
        private set
    @Volatile private var display: VirtualDisplay? = null
    @Volatile private var vdWidth = 0
    @Volatile private var vdHeight = 0

    val ready: Boolean get() = projection != null

    private fun log(m: String) = LogBus.log("mirror: $m")

    fun setProjection(mp: MediaProjection) {
        release()
        mp.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                log("screen capture stopped (user/system) — car falls back to the test pattern next session")
                display = null
                projection = null
            }
        }, Handler(Looper.getMainLooper()))
        projection = mp
        log("screen capture granted — ready to mirror")
    }

    /** Render the phone screen into [surface] at [w]x[h]. Main thread. False if no consent. */
    fun attach(ctx: Context, surface: Surface, w: Int, h: Int): Boolean {
        val mp = projection ?: return false
        val vd = display
        return try {
            if (vd == null) {
                val dpi = ctx.resources.displayMetrics.densityDpi
                display = mp.createVirtualDisplay(
                    "carplay-mirror", w, h, dpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surface, null, null)
                log("mirroring phone screen -> ${w}x$h")
            } else {
                if (vdWidth != w || vdHeight != h) vd.resize(w, h, ctx.resources.displayMetrics.densityDpi)
                vd.surface = surface
                log("mirror display re-attached to new encoder surface")
            }
            vdWidth = w; vdHeight = h
            true
        } catch (e: Throwable) {
            log("attach failed: $e"); false
        }
    }

    /** Encoder is going away: stop rendering into its (soon dead) surface, keep the display. */
    fun detach() {
        try { display?.surface = null } catch (_: Throwable) {}
    }

    fun release() {
        try { display?.release() } catch (_: Throwable) {}
        try { projection?.stop() } catch (_: Throwable) {}
        display = null; projection = null
    }

    /**
     * Car-screen point (normalized 0..1 of the w x h mirror) -> phone screen pixels, undoing the
     * aspect-fit letterbox. Null if it lands in the black bars.
     */
    fun toPhone(ctx: Context, nx: Float, ny: Float): PointF? {
        val dm = ctx.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        val d = dm.getDisplay(Display.DEFAULT_DISPLAY) ?: return null
        val mode = d.mode
        // Physical mode size is in natural orientation; swap for the current rotation.
        val rot = d.rotation
        val pw = (if (rot == Surface.ROTATION_90 || rot == Surface.ROTATION_270) mode.physicalHeight else mode.physicalWidth).toFloat()
        val ph = (if (rot == Surface.ROTATION_90 || rot == Surface.ROTATION_270) mode.physicalWidth else mode.physicalHeight).toFloat()
        val w = (if (vdWidth > 0) vdWidth else ScreenEncoder.width).toFloat()
        val h = (if (vdHeight > 0) vdHeight else ScreenEncoder.height).toFloat()
        val scale = minOf(w / pw, h / ph)
        val offX = (w - pw * scale) / 2f
        val offY = (h - ph * scale) / 2f
        val px = (nx * w - offX) / scale
        val py = (ny * h - offY) / scale
        if (px < 0f || py < 0f || px > pw || py > ph) return null
        return PointF(px, py)
    }
}

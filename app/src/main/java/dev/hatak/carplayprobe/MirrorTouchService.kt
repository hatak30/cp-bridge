package dev.hatak.carplayprobe

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.graphics.Path
import android.graphics.PointF
import android.os.SystemClock
import android.provider.Settings
import android.view.MotionEvent
import android.view.accessibility.AccessibilityEvent
import kotlin.math.hypot

/**
 * Mirror mode touch: replays car touches on the phone as accessibility gestures (no root).
 * The user enables it once in Settings > Accessibility.
 *
 * First version: a press is collected from DOWN to UP and replayed as a tap, long-press or swipe
 * along the recorded path (enough for buttons, lists and map pans).
 */
class MirrorTouchService : AccessibilityService() {
    override fun onServiceConnected() { instance = this; LogBus.log("mirror-touch: accessibility service connected") }
    override fun onDestroy() { if (instance === this) instance = null; super.onDestroy() }
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    companion object {
        @Volatile var instance: MirrorTouchService? = null
            private set

        private val points = ArrayList<PointF>()
        private var downAt = 0L
        private var warned = false

        /**
         * Open the phone's assistant (Google Assistant / Gemini). Started from this
         * system-bound AccessibilityService, which is exempt from Android's background
         * activity-start restriction; falls back to the app context.
         */
        fun launchAssistant() {
            val ctx: Context = instance ?: AppRestart.appContext ?: return
            // VOICE_ASSIST = the user's default voice assistant (Google on this phone). Plain
            // VOICE_COMMAND goes to Bixby on Samsung and ASSIST shows a chooser, so they're fallbacks
            // (VOICE_COMMAND pinned to Google = its hands-free mode).
            val candidates = listOf(
                android.content.Intent("android.intent.action.VOICE_ASSIST"),
                android.content.Intent(android.content.Intent.ACTION_VOICE_COMMAND).setPackage("com.google.android.googlequicksearchbox"),
                android.content.Intent(android.content.Intent.ACTION_ASSIST),
            )
            for (intent in candidates) {
                try {
                    ctx.startActivity(intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                    LogBus.log("mirror-touch: assistant launched (${intent.action}${intent.`package`?.let { " -> $it" } ?: ""}, from ${if (instance != null) "accessibility service" else "app"})")
                    return
                } catch (e: Throwable) {
                    LogBus.log("mirror-touch: ${intent.action} failed: $e")
                }
            }
        }

        /**
         * Samsung turns accessibility services off when an app is force-stopped or updated. With
         * WRITE_SECURE_SETTINGS granted once over adb (no root):
         *   adb shell pm grant dev.hatak.carplayprobe android.permission.WRITE_SECURE_SETTINGS
         * the app switches its own touch service back on. Returns true if it is (now) enabled.
         */
        fun ensureEnabled(ctx: Context): Boolean {
            if (isEnabled(ctx)) return true
            if (ctx.checkSelfPermission(android.Manifest.permission.WRITE_SECURE_SETTINGS) !=
                android.content.pm.PackageManager.PERMISSION_GRANTED) return false
            return try {
                val me = android.content.ComponentName(ctx, MirrorTouchService::class.java).flattenToString()
                val cur = Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
                    ?.takeIf { it.isNotBlank() }
                Settings.Secure.putString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                    if (cur == null) me else "$cur:$me")
                Settings.Secure.putInt(ctx.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
                LogBus.log("mirror-touch: touch service was off — switched it back on")
                isEnabled(ctx)
            } catch (e: Throwable) {
                LogBus.log("mirror-touch: couldn't re-enable touch service: $e"); false
            }
        }

        fun isEnabled(ctx: Context): Boolean {
            val on = Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
            return on.contains("${ctx.packageName}/") && on.contains("MirrorTouchService")
        }

        // Live mode: one continued stroke per car press (finger stays down; MOVEs extend it), so
        // maps pan and lists scroll in real time and long-press works. Falls back to replaying the
        // recorded path on UP if the platform rejects continued strokes.
        @Volatile private var liveOk = true
        private var stroke: GestureDescription.StrokeDescription? = null
        private var strokeEnd: PointF? = null
        private var lastMoveAt = 0L
        private var liveFailedThisPress = false

        /** Car touch in normalized mirror coordinates. */
        fun onCarTouch(ctx: Context, action: Int, nx: Float, ny: Float) {
            val svc = instance
            if (svc == null) {
                if (!warned) { warned = true; LogBus.log("mirror-touch: accessibility service not enabled — car touches ignored") }
                return
            }
            val p = MirrorSource.toPhone(ctx, nx, ny)
            if (liveOk && svc.live(action, p)) {
                // Keep the recording too, in case live mode fails mid-press.
                recordOnly(action, p)
                return
            }
            when (action) {
                MotionEvent.ACTION_DOWN -> {
                    points.clear(); downAt = SystemClock.uptimeMillis()
                    p?.let { points.add(it) }
                }
                MotionEvent.ACTION_MOVE -> p?.let { last ->
                    val prev = points.lastOrNull()
                    if (prev == null || hypot(last.x - prev.x, last.y - prev.y) > 6f) points.add(last)
                }
                MotionEvent.ACTION_UP -> {
                    p?.let { points.add(it) }
                    if (points.isEmpty()) return
                    val dur = (SystemClock.uptimeMillis() - downAt).coerceIn(1L, 5000L)
                    svc.replay(ArrayList(points), dur)
                    points.clear()
                }
            }
        }

        private fun recordOnly(action: Int, p: PointF?) {
            when (action) {
                MotionEvent.ACTION_DOWN -> { points.clear(); downAt = SystemClock.uptimeMillis(); p?.let { points.add(it) } }
                MotionEvent.ACTION_MOVE -> p?.let { points.add(it) }
                MotionEvent.ACTION_UP -> points.clear()
            }
        }
    }

    private fun clampToScreen(p: PointF): PointF {
        val dm = resources.displayMetrics
        return PointF(p.x.coerceIn(0f, dm.widthPixels - 1f), p.y.coerceIn(0f, dm.heightPixels - 1f))
    }

    /** Live continued-stroke handling. Returns false to let the caller use replay instead. */
    private fun live(action: Int, raw: PointF?): Boolean {
        val now = SystemClock.uptimeMillis()
        when (action) {
            MotionEvent.ACTION_DOWN -> {
                val p = clampToScreen(raw ?: return false)
                liveFailedThisPress = false
                val path = Path().apply { moveTo(p.x, p.y); lineTo(p.x + 0.5f, p.y + 0.5f) }
                val s = GestureDescription.StrokeDescription(path, 0, 20, true)
                if (!send(s, "down")) return false
                stroke = s; strokeEnd = PointF(p.x + 0.5f, p.y + 0.5f); lastMoveAt = now
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (liveFailedThisPress) return false
                val s = stroke ?: return true            // press started in the letterbox bars: ignore
                val end = strokeEnd ?: return true
                val p = clampToScreen(raw ?: return true)
                if (hypot(p.x - end.x, p.y - end.y) < 3f || now - lastMoveAt < 16) return true
                val path = Path().apply { moveTo(end.x, end.y); lineTo(p.x, p.y) }
                val next = s.continueStroke(path, 0, (now - lastMoveAt).coerceIn(10, 200), true)
                if (!send(next, null)) { liveFailedThisPress = true; return false }
                stroke = next; strokeEnd = p; lastMoveAt = now
                return true
            }
            MotionEvent.ACTION_UP -> {
                if (liveFailedThisPress) return false
                val s = stroke ?: return true
                val end = strokeEnd ?: return true
                val p = raw?.let { clampToScreen(it) } ?: end
                val tx = if (hypot(p.x - end.x, p.y - end.y) < 0.5f) end.x + 0.5f else p.x
                val ty = if (hypot(p.x - end.x, p.y - end.y) < 0.5f) end.y + 0.5f else p.y
                val path = Path().apply { moveTo(end.x, end.y); lineTo(tx, ty) }
                val last = s.continueStroke(path, 0, (now - lastMoveAt).coerceIn(10, 200), false)
                stroke = null; strokeEnd = null
                return send(last, "up")
            }
        }
        return true
    }

    private fun send(s: GestureDescription.StrokeDescription, label: String?): Boolean {
        val ok = try {
            dispatchGesture(GestureDescription.Builder().addStroke(s).build(), null, null)
        } catch (e: Throwable) {
            LogBus.log("mirror-touch: live gesture threw $e"); false
        }
        if (!ok) {
            liveOk = false
            LogBus.log("mirror-touch: live (continued) gestures rejected — falling back to tap/swipe replay")
        } else if (label != null) {
            LogBus.log("mirror-touch: live $label")
        }
        return ok
    }

    private fun replay(pts: List<PointF>, durationMs: Long) {
        val first = pts.first()
        val travel = pts.zipWithNext { a, b -> hypot(b.x - a.x, b.y - a.y) }.sum()
        val path = Path().apply { moveTo(first.x, first.y) }
        val kind: String
        val dur: Long
        if (travel < 24f) {
            // Tap or long-press in place.
            path.lineTo(first.x + 0.5f, first.y + 0.5f)
            dur = if (durationMs >= 450) durationMs.coerceAtMost(2500) else 60
            kind = if (durationMs >= 450) "long-press" else "tap"
        } else {
            pts.drop(1).forEach { path.lineTo(it.x, it.y) }
            dur = durationMs.coerceIn(80, 2000)
            kind = "swipe"
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, dur))
            .build()
        val ok = dispatchGesture(gesture, null, null)
        LogBus.log("mirror-touch: $kind at ${first.x.toInt()},${first.y.toInt()} (${pts.size} pts, ${dur}ms) dispatched=$ok")
    }
}

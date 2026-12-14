package dev.hatak.carplayprobe

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent

/**
 * The steering-wheel phone button. The BMW sends one CarPlay "requestUI mobilephone:" per press — no
 * press/release, so a long press can't be told from a short one — and presses are counted instead:
 * 2 = next track, 3 = the dialer (Android Auto's, or the phone's while mirroring).
 *
 * The car swallows the first press after a few seconds without one (car test 2026-10-16: both presses of
 * a double click arrived only when the previous request was <= 4.1 s earlier; after >= 6 s one went
 * missing, with no trace of it in the session). So a series starting after [IDLE_MS] counts one extra.
 */
object PhoneButton {
    private const val TAG = "phone-button"
    /**
     * Gap that ends a series of presses. Car test 2026-10-16: doubles arrived 135-434 ms apart, and the
     * car merges presses quicker than that into one request (most fast double clicks came as a single).
     */
    private const val WINDOW_MS = 1000L
    private const val IDLE_MS = 5000L

    private val main = Handler(Looper.getMainLooper())
    private var count = 0
    private var lastMs = 0L
    private val resolve = Runnable { val n = count; count = 0; act(n) }

    fun press() = main.post {
        val now = SystemClock.elapsedRealtime()
        val gap = if (lastMs == 0L) Long.MAX_VALUE else now - lastMs
        val swallowed = count == 0 && gap > IDLE_MS
        if (swallowed) count = 1   // the press the car didn't send
        lastMs = now
        count++
        LogBus.log("$TAG: press $count" + if (swallowed) " (after a pause: +1 for the press the car swallowed)" else " (+$gap ms)")
        main.removeCallbacks(resolve)
        if (count >= 3) resolve.run() else main.postDelayed(resolve, WINDOW_MS)
    }

    private fun act(n: Int) {
        when (n) {
            1 -> LogBus.log("$TAG: 1 press -> nothing (2 = next track, 3 = dialer)")
            2 -> CarTouch.sendMediaKey(KeyEvent.KEYCODE_MEDIA_NEXT)
            else -> openDialer()
        }
    }

    private fun openDialer() {
        if (ContentMode.get(ScreenEncoder.appContext) == ContentMode.ANDROID_AUTO && AndroidAutoHU.started) {
            // KEYCODE_CALL: a head unit's phone key — Android Auto opens its own dialer.
            AndroidAutoHU.key(KeyEvent.KEYCODE_CALL, true)
            AndroidAutoHU.key(KeyEvent.KEYCODE_CALL, false)
            LogBus.log("$TAG: 3 presses -> Android Auto dialer (KEYCODE_CALL)")
            return
        }
        val ctx = MirrorTouchService.instance ?: AppRestart.appContext ?: return
        val ok = runCatching {
            ctx.startActivity(android.content.Intent(android.content.Intent.ACTION_DIAL)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
        }.isSuccess
        LogBus.log("$TAG: 3 presses -> phone dialer (${if (ok) "opened" else "failed"})")
    }
}

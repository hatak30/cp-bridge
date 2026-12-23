package dev.hatak.carplayprobe

import android.view.KeyEvent

/**
 * Press handling for a knob that can't tilt (iDrive 5): a short press selects, holding it moves between
 * Android Auto's bar and the app. Android Auto doesn't report where the focus is, so [toBar] is a guess.
 */
internal class KnobHold(
    private val barAtSide: () -> Boolean,
    private val tap: (keyCode: Int) -> Unit,
    private val schedule: (delayMs: Long, task: Runnable) -> Unit,
    private val cancel: (task: Runnable) -> Unit,
) {
    private var pending: Runnable? = null
    private var down = false
    private var toBar = false   // where the next hold goes; Android Auto starts in the bar

    @Synchronized fun press(pressed: Boolean) {
        if (pressed == down) return
        down = pressed
        if (pressed) {
            val task = object : Runnable { override fun run() = held(this) }
            pending = task
            schedule(HOLD_MS, task)
        } else {
            val task = pending ?: return   // was a hold
            pending = null
            cancel(task)
            tap(SELECT)
            toBar = true   // opening an app from the bar moves the focus into it
        }
    }

    @Synchronized fun reset() {
        pending?.let(cancel); pending = null
        down = false; toBar = false
    }

    @Synchronized private fun held(task: Runnable) {
        if (pending !== task) return
        pending = null
        val side = barAtSide()
        if (toBar) repeat(TO_BAR_STEPS) { tap(if (side) LEFT else DOWN) } else tap(if (side) RIGHT else UP)
        toBar = !toBar
    }

    companion object {
        const val HOLD_MS = 500L
        const val TO_BAR_STEPS = 4   // an app can have several areas on the way; extra steps do nothing

        /** Android Auto's bar is on the left from 11:6, else at the bottom (measured with Google's Desktop Head Unit). */
        fun barAtSide(width: Int, height: Int) = width * 6 >= height * 11

        const val UP = KeyEvent.KEYCODE_DPAD_UP
        const val DOWN = KeyEvent.KEYCODE_DPAD_DOWN
        const val LEFT = KeyEvent.KEYCODE_DPAD_LEFT
        const val RIGHT = KeyEvent.KEYCODE_DPAD_RIGHT
        const val SELECT = KeyEvent.KEYCODE_DPAD_CENTER
    }
}

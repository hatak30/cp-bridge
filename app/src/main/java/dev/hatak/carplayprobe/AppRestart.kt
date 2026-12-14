package dev.hatak.carplayprobe

/**
 * End-of-session cleanup. The old box CarPlay library kept zombie threads after a session and crashed
 * ~2 s later, and couldn't run a second session in one process — so every session used to end by killing
 * the process. Our own in-process engine tears down cleanly ([CpEngineSession.stop]), so that's gone:
 *  - the car leaving at the end of a drive now pauses the service ([ProbeService.pauseSession], keeping the
 *    Bluetooth listener up for the next drive);
 *  - a user Stop (or anything else) just releases the per-session components here.
 */
object AppRestart {
    // Still read by MainActivity to press Start on launch (used by "Auto-start in the car").
    const val EXTRA_AUTO_START = "auto_start_after_session"

    @Volatile var appContext: android.content.Context? = null   // set by MainActivity / ProbeService

    /** Release the per-session components (screen capture, audio, phone volume). No process kill. */
    fun afterSessionCleanup() {
        val ctx = appContext ?: ScreenEncoder.appContext
        try { ScreenEncoder.stop() } catch (_: Throwable) {}
        try { AudioCapture.stop() } catch (_: Throwable) {}
        ctx?.let { PhoneVolume.restore(it) }
        MirrorSource.release()
    }
}

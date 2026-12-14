package dev.hatak.carplayprobe

/**
 * Kotlin surface for our CarPlay engine (app/src/main/oss32/carplay), running in this 64-bit process as
 * libcarplay_engine64.so (direct JNI). The engine upcalls the `on*` methods here (signatures must match cp_jni.c).
 */
object NativeEngine {
    /** PCM rate the engine's media stream encodes (AAC-LC 44.1 kHz stereo, format 0x400000 in cp_session.c). */
    const val MEDIA_RATE = 44_100

    init { System.loadLibrary("carplay_engine64") }

    @JvmStatic private external fun nativeCreate(deviceId: String, model: String): Long
    @JvmStatic private external fun nativeConnect(h: Long, host: String, port: Int): Int
    @JvmStatic private external fun nativeSendVideo(h: Long, data: ByteArray, isConfig: Int): Int
    @JvmStatic private external fun nativeSendAudio(h: Long, pcm: ByteArray, frames: Int): Int
    @JvmStatic private external fun nativeStartMic(h: Long): Int
    @JvmStatic private external fun nativeStopMic(h: Long): Int
    @JvmStatic private external fun nativeTakeScreen(h: Long): Int
    @JvmStatic private external fun nativeTakeAudio(h: Long): Int
    @JvmStatic private external fun nativeReleaseAudio(h: Long): Int
    @JvmStatic private external fun nativeReadMic(h: Long, out: ByteArray): Int
    @JvmStatic private external fun nativeCarMicFormat(h: Long): IntArray
    @JvmStatic private external fun nativeSendIap(h: Long, data: ByteArray): Int
    @JvmStatic private external fun nativeNotifyIapReady(h: Long)
    @JvmStatic private external fun nativeShutdown(h: Long)
    @JvmStatic private external fun nativeSetLog(on: Boolean)
    @JvmStatic private external fun nativeDestroy(h: Long)

    // Every call holds the gate's read lock and only uses a handle that is still live; destroy shuts the engine
    // down (blocked calls return), then takes the write lock — so the engine is never freed under a thread still
    // inside it (in-process, that was a crash of the whole app). A destroyed handle just reads as "failed".
    private val gate = java.util.concurrent.locks.ReentrantReadWriteLock()
    private val live = java.util.concurrent.ConcurrentHashMap.newKeySet<Long>()
    private inline fun <T> call(h: Long, dead: T, f: () -> T): T {
        val r = gate.readLock()
        r.lock()
        try { return if (h != 0L && h in live) f() else dead } finally { r.unlock() }
    }

    /** Create an engine with our pairing identity; returns an opaque handle (0 on failure). */
    @JvmStatic fun create(deviceId: String, model: String): Long {
        nativeSetLog(LogBus.enabled)
        val h = nativeCreate(deviceId, model)
        if (h != 0L) live.add(h)
        return h
    }

    /** Connect, pair and bring the session up through RECORD. 0 = started, negative = failed. */
    @JvmStatic fun connect(h: Long, host: String, port: Int): Int = call(h, -1) { nativeConnect(h, host, port) }

    /** One H.264 unit. isConfig=1: "00000001 SPS 00000001 PPS"; otherwise one Annex-B access unit. */
    @JvmStatic fun sendVideo(h: Long, data: ByteArray, isConfig: Int): Int = call(h, -1) { nativeSendVideo(h, data, isConfig) }

    /** Interleaved 16-bit PCM bytes (44.1 kHz stereo for media); `frames` is samples per channel. */
    @JvmStatic fun sendAudio(h: Long, pcm: ByteArray, frames: Int): Int = call(h, -1) { nativeSendAudio(h, pcm, frames) }

    @JvmStatic fun startMic(h: Long): Int = call(h, -1) { nativeStartMic(h) }

    /** End the voice session: tear the speech stream down; media audio resumes on the next PCM block. */
    @JvmStatic fun stopMic(h: Long): Int = call(h, -1) { nativeStopMic(h) }

    /** Take the car's main screen back (modesChanged screen -> phone). */
    @JvmStatic fun takeScreen(h: Long): Int = call(h, -1) { nativeTakeScreen(h) }

    /** Claim main audio back: the media stream restarts with the next audio (0 = done). */
    @JvmStatic fun takeAudio(h: Long): Int = call(h, -1) { nativeTakeAudio(h) }

    /** The car took main audio: stop our media stream and confirm it to the car (0 = done). */
    @JvmStatic fun releaseAudio(h: Long): Int = call(h, -1) { nativeReleaseAudio(h) }

    /** Pull one decrypted AAC-ELD mic frame; returns bytes written to [out]. */
    @JvmStatic fun readMic(h: Long, out: ByteArray): Int = call(h, 0) { nativeReadMic(h, out) }

    /** Car mic format as [formatMask, sampleRate, channels] (AAC-ELD 24k mono). */
    @JvmStatic fun carMicFormat(h: Long): IntArray = call(h, IntArray(3)) { nativeCarMicFormat(h) }

    @JvmStatic fun sendIap(h: Long, data: ByteArray): Int = call(h, -1) { nativeSendIap(h, data) }

    /** Tell the engine iAP2-over-Wi-Fi is established; it then opens the screen/audio streams. */
    @JvmStatic fun notifyIapReady(h: Long) = call(h, Unit) { nativeNotifyIapReady(h) }

    /** Make every call on [h] return and fail from now on (blocked sends included), without freeing it. */
    @JvmStatic fun shutdown(h: Long) = call(h, Unit) { nativeShutdown(h) }


    /** Experiment: whether to send the CarPlay `disableBluetooth` command before the screen SETUP.
     *  [send] = false leaves the car's Bluetooth up (to try HFP calls alongside CarPlay). Default true.
     *  Set right after create(), before the session brings the screen up. */

    @JvmStatic fun destroy(h: Long) {
        if (h == 0L || h !in live) return
        shutdown(h)                       // blocked sends / round trips return now
        live.remove(h)                    // new calls see it as gone
        val w = gate.writeLock()
        if (!w.tryLock(5, java.util.concurrent.TimeUnit.SECONDS)) {
            // A thread is still inside the engine after the shutdown: keep the engine (a small leak) rather than
            // free it under that thread.
            LogBus.log("cp: engine still in use 5 s after shutdown — not freeing it"); return
        }
        try { nativeDestroy(h) } finally { w.unlock() }
    }

    // ---- callbacks the engine upcalls (keep the signatures in sync with cp_jni.c) -----------------

    @JvmStatic fun onLog(line: String?) { LogBus.log("cp: $line") }
    @JvmStatic fun onDisplay(w: Int, h: Int, uuid: String?) {
        LogBus.log("cp: display ${w}x$h uuid=$uuid")
        CpEngineSession.carDisplay = w to h
    }
    @JvmStatic fun onStarted() { LogBus.log("cp: session started") }
    // The car is gone (control connection lost): end the session like the old engine did — a clean app restart,
    // ready for the next drive — instead of streaming into the dead link.
    @JvmStatic fun onEnded() { LogBus.log("cp: session ended"); CarTouch.onSessionEnded() }

    private val cmdExec = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "cp-commands").apply { isDaemon = true } }

    // cmd values mirror cp_command in carplay_engine.h.
    @JvmStatic fun onCommand(cmd: Int, arg: Long, str: String?, data: ByteArray?) {
        when (cmd) {
            1 -> if (data != null) runCatching { CarTouch.onHidReport(str ?: "", data) }           // HID report
            2 -> if (data != null) runCatching { CpEngineSession.onCarIap(data) }                   // Wi-Fi iAP2
            // Off the engine's event thread: the voice button starts the car mic (control round trips), and the
            // event thread must keep reading car commands, touch and iAP2 meanwhile.
            3 -> cmdExec.execute { runCatching { CarTouch.onVoiceButton() } }                       // requestSiri
            5 -> if (str == "audio") cmdExec.execute { runCatching { CarTouch.onCarAudioOwner(arg == 2L) } }   // main audio owner
            4 -> { val u = str ?: ""; cmdExec.execute { runCatching { CarTouch.onRequestUI(u, carOwnsScreen = arg == 2L) } } }  // requestUI
            8 -> if (data != null) runCatching {                                                    // HID device
                val p = (str ?: "").split('\n')   // "uuid\nname\ndisplayUUID"
                CarTouch.onHidDevice(p.getOrElse(0) { "" }, p.getOrElse(1) { "" }, data, p.getOrElse(2) { "" })
            }
            else -> LogBus.log("cp: command $cmd arg=$arg ${str ?: ""}")
        }
    }
}

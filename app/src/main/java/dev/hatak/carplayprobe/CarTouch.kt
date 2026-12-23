package dev.hatak.carplayprobe

import android.view.MotionEvent
import java.util.concurrent.ConcurrentHashMap

/**
 * Car touchscreen -> our virtual display.
 *
 * The car registers its HID devices with the session (native slot 26: uuid, name, HID report
 * descriptor) and then streams HID input reports via control_f("hidSendReport", {uuid, hidReport}).
 * We parse each descriptor to learn where tip-switch / X / Y live in the report, decode reports,
 * and inject MotionEvents into the Presentation that ScreenEncoder streams (our own window, so
 * no root and no INJECT_EVENTS needed).
 */
object CarTouch {
    private const val TAG = "touch"

    private class Field(
        val page: Int, val usage: Int, val reportId: Int,
        val bitOffset: Int, val bitSize: Int, val logMin: Long, val logMax: Long,
    ) {
        override fun toString() =
            "id=$reportId page=0x%x usage=0x%x bits=$bitOffset+$bitSize range=$logMin..$logMax".format(page, usage)
    }

    private class Device(val uuid: String, val name: String, val fields: List<Field>, val usesIds: Boolean) {
        // A touchscreen has ABSOLUTE X/Y (logical min >= 0). The iDrive knob also has X/Y but they are
        // relative (-127..127) — it must not be treated as a touch surface.
        val isPointer get() = fields.any { it.page == 0x01 && it.usage == 0x30 && it.logMin >= 0 && it.logMax > 1 } &&
            fields.any { it.page == 0x01 && it.usage == 0x31 && it.logMin >= 0 && it.logMax > 1 }
        val canTilt get() = fields.any { it.page == 0x01 && (it.usage == 0x30 || it.usage == 0x31) }
    }

    private val devices = ConcurrentHashMap<String, Device>()
    private var reportCount = 0
    private var wasDown = false

    /** Native: the car's voice (push-to-talk) button -> the phone's assistant (Google Assistant). */
    @JvmStatic
    fun onVoiceButton() {
        if (ContentMode.get(ScreenEncoder.appContext) == ContentMode.ANDROID_AUTO && AndroidAutoHU.started) {
            AndroidAutoHU.voiceButton()   // Assistant inside the projection, not a phone app
            return
        }
        LogBus.log("$TAG: car voice button -> opening the phone's assistant")
        android.os.Handler(android.os.Looper.getMainLooper()).post { MirrorTouchService.launchAssistant() }
    }

    /**
     * Native: the car's "requestUI" (open an app). The steering-wheel phone button sends "mobilephone:",
     * once per press; choosing CarPlay in the car's menu sends no URL; picking CarPlay as the audio source
     * sends "nowplaying:". See PhoneButton: 2 quick presses = next track, 3 = dialer. If the car has the screen
     * (its own menu is showing), this is the driver choosing CarPlay again: take the screen back, as an iPhone
     * does, instead of treating it as a phone-button press.
     */
    @JvmStatic
    fun onRequestUI(url: String, carOwnsScreen: Boolean = false) {
        LogBus.log("$TAG: car requestUI '$url'" + if (carOwnsScreen) " while the car has the screen" else "")
        val h = AudioCapture.engineHandle
        if (url.startsWith("nowplaying")) {
            // The driver picked CarPlay as the audio source in the car's media menu (e.g. coming back from
            // the radio): take main audio back, as an iPhone does, so the car plays our stream again.
            takeAudioBack("car chose CarPlay audio")
            if (carOwnsScreen && h != 0L) NativeEngine.takeScreen(h)
            return
        }
        if (url.isEmpty() || carOwnsScreen) {
            // No URL: the driver chose CarPlay in the car's menu. It used to count as a phone-button press,
            // and after a pause PhoneButton adds one for the press the car swallows -> 2 = next track every
            // time CarPlay was reopened (car test 2026-10-29). Show our UI instead, as an iPhone does.
            if (h != 0L) LogBus.log("$TAG: car chose CarPlay -> taking the screen ${NativeEngine.takeScreen(h)}")
            return
        }
        if (url.startsWith("mobilephone")) PhoneButton.press()
    }

    /** The car has main audio for its own source (radio, USB...): our stream is muted until we take it back. */
    @Volatile var carHasAudio = false
        private set

    @Volatile private var carTookAudioAt = 0L

    /**
     * Native: who has main audio now (true = the car). The car switching to its own source (radio...) takes
     * main audio and sends nothing else, so pause the phone like an iPhone (car log 2026-10-29 20:10: the
     * music kept playing under the radio).
     */
    @JvmStatic
    fun onCarAudioOwner(carOwns: Boolean) {
        carHasAudio = carOwns
        LogBus.log("$TAG: main audio -> " + if (carOwns) "the car (its own source)" else "the phone")
        if (carOwns) {
            carTookAudioAt = android.os.SystemClock.uptimeMillis()
            android.os.Handler(android.os.Looper.getMainLooper()).post { sendMediaKey(android.view.KeyEvent.KEYCODE_MEDIA_PAUSE) }
            val h = AudioCapture.engineHandle
            if (h != 0L) LogBus.log("$TAG: handing main audio to the car -> ${NativeEngine.releaseAudio(h)}")
        }
    }

    /** Claim main audio back (the media stream restarts with the next audio). True if claimed or ours. */
    fun takeAudioBack(why: String): Boolean {
        if (!carHasAudio) return true
        val h = AudioCapture.engineHandle
        if (h == 0L) return false
        val rc = NativeEngine.takeAudio(h)
        LogBus.log("$TAG: $why -> claiming main audio: $rc")
        if (rc == 0) carHasAudio = false
        return rc == 0
    }

    /** The phone started playing: if the car still has main audio, ask for it back (an iPhone does this). */
    fun onPhonePlaying() { takeAudioBack("phone plays while the car has main audio") }

    /**
     * The car's play/pause while the car has main audio: choosing CarPlay as the source in the car's media
     * menu sends just this (car log 2026-10-29 20:10:54; the toggle paused the music, and ~15 s later the car
     * fell back to the radio). Play (not toggle) and take main audio. Returns true if handled.
     */
    private fun onCarPlayPauseWhileCarHasAudio(): Boolean {
        if (!carHasAudio) return false
        // Right after the car took audio (its fallback to the radio also toggles, 20:11:09), the toggle
        // belongs to that switch: we already paused, so drop it rather than resume under the radio.
        if (android.os.SystemClock.uptimeMillis() - carTookAudioAt < 1500) {
            LogBus.log("$TAG: car play/pause right after it took main audio -> ignored (already paused)")
            return true
        }
        if (takeAudioBack("car play/pause while on its own source")) sendMediaKey(android.view.KeyEvent.KEYCODE_MEDIA_PLAY)
        return true
    }

    /** Native: the CarPlay session was finalized (car left / closed it). */
    @JvmStatic
    fun onSessionEnded() {
        val svc = ProbeService.instance
        if (CarStatus.serverRunning && svc != null) {
            // End of a drive (the car left): pause and keep the Bluetooth listener up for the next drive
            // instead of killing the process. Our own engine tears down cleanly (the old box library didn't,
            // which is why this used to force a fresh process). A short delay lets the engine settle.
            LogBus.log("session: car session ended — pausing, ready for the next drive")
            CarStatus.set("Car disconnected — waiting for the next drive")
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ svc.pauseSession() }, 300)
        } else {
            // Stopped by the user (long-press Stop), or no running service: just release the components.
            LogBus.log("session: ended (stopped) — cleaning up")
            AppRestart.afterSessionCleanup()
        }
    }

    @JvmStatic
    fun onHidDevice(uuid: String, name: String, descriptor: ByteArray, displayUuid: String) {
        val (fields, usesIds) = try { parseDescriptor(descriptor) } catch (e: Throwable) {
            LogBus.log("$TAG: descriptor parse failed for '$name': $e"); Pair(emptyList<Field>(), false)
        }
        val dev = Device(uuid, name, fields, usesIds)
        devices[uuid] = dev
        if (dev.fields.any { it.page == 0x01 && it.usage == 0x38 }) knobHold.reset()
        val lines = ArrayList<String>()
        lines.add("$TAG: HID device '$name' uuid=$uuid display=$displayUuid desc=${descriptor.size}B pointer=${dev.isPointer} reportIds=$usesIds")
        HexDump.lines(descriptor, descriptor.size).forEach { lines.add("$TAG:   desc $it") }
        fields.take(24).forEach { lines.add("$TAG:   field $it") }
        LogBus.logLines(lines)
    }

    // Screen-lag diagnostics (debug builds): touch reports per second as Kotlin receives them, and the largest
    // gap — compare with the engine's own "lag: ... touch" line to see whether bursts come from the car or us.
    private var touchStatN = 0; private var touchStatGap = 0L; private var touchStatLast = 0L; private var touchStatAt = 0L
    private fun touchStats() {
        if (!BuildConfig.DEBUG) return
        val now = System.nanoTime()
        if (touchStatLast != 0L) { val g = (now - touchStatLast) / 1_000_000; if (g < 1000 && g > touchStatGap) touchStatGap = g }
        touchStatLast = now; touchStatN++
        if (touchStatAt == 0L) touchStatAt = now
        if (now - touchStatAt >= 1_000_000_000L) {
            LogBus.log("touch lag: $touchStatN reports in the last ${(now - touchStatAt) / 1_000_000} ms, max gap $touchStatGap ms")
            touchStatAt = now; touchStatN = 0; touchStatGap = 0
        }
    }

    @JvmStatic
    fun onHidReport(uuid: String, report: ByteArray) {
        touchStats()
        reportCount++
        val known = devices[uuid]
        LogBus.hid(known?.name ?: "?", uuid, report)
        if (known != null && !known.isPointer) { onButtons(known, report); return }   // media keys, phone keys, ...
        val dev = known ?: devices.values.firstOrNull { it.isPointer }
        val decoded = if (dev != null && dev.isPointer) decode(dev, report) else fallbackDecode(report)
        val transition = decoded != null && decoded.first != wasDown
        if (LogBus.enabled && (reportCount <= 30 || reportCount % 50 == 0 || transition)) {
            val hex = report.joinToString(" ") { "%02x".format(it.toInt() and 0xff) }
            LogBus.log("$TAG: report #$reportCount uuid=$uuid [$hex] -> ${decoded ?: "undecoded"}" +
                (if (dev == null) " (no registered device: fallback layout)" else ""))
        }
        decoded ?: return
        val (down, nx, ny) = decoded
        val action = when {
            down && !wasDown -> MotionEvent.ACTION_DOWN
            down -> MotionEvent.ACTION_MOVE
            wasDown -> MotionEvent.ACTION_UP
            else -> return   // hover / idle report
        }
        wasDown = down
        val ctx = ScreenEncoder.appContext
        if (ContentMode.get(ctx) == ContentMode.ANDROID_AUTO && AndroidAutoHU.started) {
            // AA takes touches in its UI coordinates = the area we gave it (the car screen minus the
            // optional phone panel). A touch belongs to whichever side it went down on until it lifts.
            val x = nx * ScreenEncoder.width
            if (action == MotionEvent.ACTION_DOWN) AaPanel.touchInPanel = AaPanel.inPanel(x)
            if (AaPanel.touchInPanel && ctx != null) {
                MirrorTouchService.onCarTouch(ctx, action, ((x - AaPanel.panelX) / AaPanel.panelW).coerceIn(0f, 1f), ny)
            } else {
                val ax = (x - AaPanel.aaX).toInt().coerceIn(0, (AaPanel.aaW.takeIf { it > 0 } ?: ScreenEncoder.width) - 1)
                AndroidAutoHU.touch(ax, (ny * ScreenEncoder.height).toInt(), action)
            }
        } else if (ContentMode.get(ctx) == ContentMode.MIRROR && MirrorSource.ready && ctx != null) {
            MirrorTouchService.onCarTouch(ctx, action, nx, ny)       // tap/swipe on the phone itself
        } else {
            ScreenEncoder.injectTouch(action, nx * ScreenEncoder.width, ny * ScreenEncoder.height)
        }
    }

    // Last pressed state per (device, usage), so keys fire once on press.
    private val buttonState = HashMap<String, Boolean>()
    // The BMW sends each wheel PLAY press as two press/release pairs ~20 ms apart (car log 2026-10-29
    // 19:54:51), which toggled play then pause: a repeat of the same media key this soon is dropped.
    private const val KEY_REPEAT_MS = 300L
    private var lastKey = 0
    private var lastKeyAt = 0L

    /** Non-pointer devices: car media keys -> Android media keys; others logged. */
    // Raw reports of the knob / wheel buttons, so a car test shows exactly what the car sends.
    private val lastRaw = HashMap<String, String>()
    private var rawLogged = 0

    private fun onButtons(dev: Device, r: ByteArray) {
        val hexRaw = r.joinToString(" ") { "%02x".format(it.toInt() and 0xff) }
        if (lastRaw.put(dev.uuid, hexRaw) != hexRaw && rawLogged++ < 400) LogBus.log("$TAG: '${dev.name}' report [$hexRaw]")
        if (dev.fields.any { it.page == 0x01 && it.usage == 0x38 }) onKnob(dev, r)
        val pressed = ArrayList<String>()
        for (f in dev.fields) {
            if (f.bitSize != 1) continue
            val key = "${dev.uuid}/${f.page}/${f.usage}"
            val down = extract(r, f) != 0L
            val was = buttonState.put(key, down) ?: false
            if (!down || was) continue
            pressed.add("page=0x%x usage=0x%x".format(f.page, f.usage))
            val keyCode = when {
                f.page == 0x0C && f.usage == 0xB5 -> android.view.KeyEvent.KEYCODE_MEDIA_NEXT       // Scan Next Track
                f.page == 0x0C && f.usage == 0xB6 -> android.view.KeyEvent.KEYCODE_MEDIA_PREVIOUS   // Scan Previous Track
                f.page == 0x0C && (f.usage == 0xB0 || f.usage == 0xCD) -> android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
                else -> null
            }
            if (keyCode != null) {
                val now = android.os.SystemClock.uptimeMillis()
                if (keyCode == lastKey && now - lastKeyAt < KEY_REPEAT_MS) {
                    LogBus.log("$TAG: repeat of ${android.view.KeyEvent.keyCodeToString(keyCode)} ${now - lastKeyAt} ms later — dropped")
                } else if (keyCode != android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE || !onCarPlayPauseWhileCarHasAudio()) {
                    sendMediaKey(keyCode)
                }
                lastKey = keyCode; lastKeyAt = now
            }
            if (f.page == 0x0C && f.usage == 0x224 && AndroidAutoHU.started &&
                ContentMode.get(ScreenEncoder.appContext) == ContentMode.ANDROID_AUTO) {   // AC Back -> Android Auto's back
                AndroidAutoHU.key(android.view.KeyEvent.KEYCODE_BACK, true)
                AndroidAutoHU.key(android.view.KeyEvent.KEYCODE_BACK, false)
                LogBus.log("$TAG: car BACK -> Android Auto back")
            } else if (f.page == 0x0C && f.usage == 0x224) {   // AC Back (iDrive BACK) -> Android Back while mirroring
                val ok = MirrorTouchService.instance?.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
                LogBus.log("$TAG: car BACK -> Android back (${ok ?: "touch service off"})")
            }
        }
        if (pressed.isNotEmpty()) {
            val hex = r.joinToString(" ") { "%02x".format(it.toInt() and 0xff) }
            LogBus.log("$TAG: '${dev.name}' pressed $pressed [$hex]")
        }
    }

    // iDrive knob (KnobInput): 4-byte report — bit0 press, bit1 Back, X / Y tilt (absolute, -127..127,
    // 0 at rest), wheel = turn (relative detents). In Android Auto mode: turn -> rotary controller,
    // press -> DPAD_CENTER, tilt -> DPAD left/right/up/down (once per push, like a d-pad). Back is
    // handled with the other buttons. iDrive 5's knob reports no X / Y: see KnobHold.
    private val knobTimer = android.os.Handler(android.os.Looper.getMainLooper())
    private val knobHold = KnobHold(
        barAtSide = { KnobHold.barAtSide(AaPanel.aaW.takeIf { it > 0 } ?: ScreenEncoder.width, ScreenEncoder.height) },
        tap = { code ->
            AndroidAutoHU.tap(code)
            LogBus.log("$TAG: knob (no tilt) -> Android Auto ${android.view.KeyEvent.keyCodeToString(code)}")
        },
        schedule = { ms, task -> knobTimer.postDelayed(task, ms) },
        cancel = { knobTimer.removeCallbacks(it) },
    )
    private var knobPressDown = false
    private var tiltDir = 0   // the d-pad key the knob is currently tilted to (0 = centred)

    private fun onKnob(dev: Device, r: ByteArray) {
        if (ContentMode.get(ScreenEncoder.appContext) != ContentMode.ANDROID_AUTO || !AndroidAutoHU.started) return
        fun field(page: Int, usage: Int) = dev.fields.firstOrNull { it.page == page && it.usage == usage }?.let { extract(r, it) } ?: 0L
        val turn = field(0x01, 0x38).toInt()
        if (turn != 0) {
            AndroidAutoHU.knob(turn)
            LogBus.log("$TAG: knob turn $turn -> Android Auto rotary")
        }
        val press = field(0x09, 0x01) != 0L
        if (!dev.canTilt) { knobHold.press(press); return }
        if (press != knobPressDown) {
            knobPressDown = press
            AndroidAutoHU.key(android.view.KeyEvent.KEYCODE_DPAD_CENTER, press)
            if (press) LogBus.log("$TAG: knob press -> Android Auto select")
        }
        val x = field(0x01, 0x30).toInt(); val y = field(0x01, 0x31).toInt()
        val dir = when {
            x >= TILT -> android.view.KeyEvent.KEYCODE_DPAD_RIGHT
            x <= -TILT -> android.view.KeyEvent.KEYCODE_DPAD_LEFT
            y >= TILT -> android.view.KeyEvent.KEYCODE_DPAD_DOWN
            y <= -TILT -> android.view.KeyEvent.KEYCODE_DPAD_UP
            else -> 0
        }
        if (dir != tiltDir) {
            if (tiltDir != 0) AndroidAutoHU.key(tiltDir, false)
            if (dir != 0) {
                AndroidAutoHU.key(dir, true)
                LogBus.log("$TAG: knob tilt x=$x y=$y -> Android Auto ${android.view.KeyEvent.keyCodeToString(dir)}")
            }
            tiltDir = dir
        }
    }
    private const val TILT = 40

    internal fun sendMediaKey(code: Int) {
        val ctx = ScreenEncoder.appContext ?: return
        val am = ctx.getSystemService(android.content.Context.AUDIO_SERVICE) as android.media.AudioManager
        am.dispatchMediaKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, code))
        am.dispatchMediaKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, code))
        LogBus.log("$TAG: media key ${android.view.KeyEvent.keyCodeToString(code)}")
    }

    /** (down, normalized x, normalized y) for the first contact, or null. */
    private fun decode(dev: Device, r: ByteArray): Triple<Boolean, Float, Float>? {
        val rid = if (dev.usesIds && r.isNotEmpty()) r[0].toInt() and 0xff else 0
        val fs = dev.fields.filter { it.reportId == rid }
        val fx = fs.firstOrNull { it.page == 0x01 && it.usage == 0x30 } ?: return null
        val fy = fs.firstOrNull { it.page == 0x01 && it.usage == 0x31 } ?: return null
        // Press bit: Digitizer Tip Switch (0x42) or Touch (0x33 — what the BMW sends), else Button 1.
        val tip = fs.firstOrNull { it.page == 0x0D && (it.usage == 0x42 || it.usage == 0x33) }
            ?: fs.firstOrNull { it.page == 0x09 && it.usage == 0x01 }
        val down = tip?.let { extract(r, it) != 0L } ?: true
        return Triple(down, norm(extract(r, fx), fx), norm(extract(r, fy), fy))
    }

    /** Apple's single touchscreen layout (HIDTouchScreenSingle): [buttons][x u16 LE][y u16 LE]. */
    private fun fallbackDecode(r: ByteArray): Triple<Boolean, Float, Float>? {
        if (r.size < 5) return null
        val x = (r[1].toInt() and 0xff) or ((r[2].toInt() and 0xff) shl 8)
        val y = (r[3].toInt() and 0xff) or ((r[4].toInt() and 0xff) shl 8)
        return Triple((r[0].toInt() and 1) != 0, x / ScreenEncoder.width.toFloat(), y / ScreenEncoder.height.toFloat())
    }

    private fun norm(v: Long, f: Field): Float {
        val span = (f.logMax - f.logMin).toFloat()
        return if (span <= 0f) 0f else ((v - f.logMin) / span).coerceIn(0f, 1f)
    }

    private fun extract(r: ByteArray, f: Field): Long {
        var v = 0L
        for (i in 0 until f.bitSize) {
            val bit = f.bitOffset + i
            val byte = bit / 8
            if (byte >= r.size) break
            if (((r[byte].toInt() shr (bit % 8)) and 1) == 1) v = v or (1L shl i)
        }
        if (f.logMin < 0 && f.bitSize in 1..63 && ((v shr (f.bitSize - 1)) and 1L) == 1L) v -= (1L shl f.bitSize)
        return v
    }

    /** Minimal HID report-descriptor parser: input fields with page/usage/bit layout/logical range. */
    private fun parseDescriptor(d: ByteArray): Pair<List<Field>, Boolean> {
        class G(var page: Int = 0, var lmin: Long = 0, var lmax: Long = 0, var rsize: Int = 0, var rcount: Int = 0, var rid: Int = 0) {
            fun copy() = G(page, lmin, lmax, rsize, rcount, rid)
        }
        var g = G()
        val stack = ArrayDeque<G>()
        val fields = ArrayList<Field>()
        val usages = ArrayList<Int>()
        var umin = -1; var umax = -1
        val bitPos = HashMap<Int, Int>()
        var usesIds = false
        var i = 0
        while (i < d.size) {
            val b = d[i].toInt() and 0xff
            if (b == 0xFE) { i += 3 + (if (i + 1 < d.size) d[i + 1].toInt() and 0xff else 0); continue }  // long item
            val sz = when (b and 3) { 0 -> 0; 1 -> 1; 2 -> 2; else -> 4 }
            val type = (b shr 2) and 3
            val tag = b shr 4
            var u = 0L
            for (k in 0 until sz) if (i + 1 + k < d.size) u = u or ((d[i + 1 + k].toLong() and 0xff) shl (8 * k))
            val s = if (sz > 0 && ((u shr (8 * sz - 1)) and 1L) == 1L) u - (1L shl (8 * sz)) else u
            when (type) {
                0 -> {   // main
                    if (tag == 0x8) {   // Input
                        val start = bitPos[g.rid] ?: (if (usesIds) 8 else 0)
                        val constant = (u and 1L) != 0L
                        if (!constant) for (k in 0 until g.rcount) {
                            val full = when {
                                k < usages.size -> usages[k]
                                usages.isNotEmpty() -> usages.last()
                                umin >= 0 -> minOf(umin + k, umax)
                                else -> 0
                            }
                            val page = if ((full ushr 16) != 0) full ushr 16 else g.page
                            fields.add(Field(page, full and 0xffff, g.rid, start + k * g.rsize, g.rsize, g.lmin, g.lmax))
                        }
                        bitPos[g.rid] = start + g.rcount * g.rsize
                    }
                    usages.clear(); umin = -1; umax = -1
                }
                1 -> when (tag) {   // global
                    0x0 -> g.page = u.toInt()
                    0x1 -> g.lmin = s
                    0x2 -> g.lmax = if (g.lmin < 0) s else u
                    0x7 -> g.rsize = u.toInt()
                    0x8 -> { g.rid = u.toInt(); usesIds = true }
                    0x9 -> g.rcount = u.toInt()
                    0xA -> stack.addLast(g.copy())
                    0xB -> stack.removeLastOrNull()?.let { g = it }
                }
                2 -> when (tag) {   // local
                    0x0 -> usages.add(if (sz == 4) u.toInt() else u.toInt() and 0xffff)
                    0x1 -> umin = u.toInt()
                    0x2 -> umax = u.toInt()
                }
            }
            i += 1 + sz
        }
        return Pair(fields, usesIds)
    }
}

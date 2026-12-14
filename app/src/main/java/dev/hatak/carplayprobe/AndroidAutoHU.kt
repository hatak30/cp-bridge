package dev.hatak.carplayprobe

import android.content.Context
import java.net.InetSocketAddress

/**
 * Android Auto mode: our app is the Android Auto HEAD UNIT (what a car normally is), with our own AAP head
 * unit (aa/AapHeadUnit) talking to Android Auto's developer "head unit server" on this same phone
 * (127.0.0.1:5277). This object adapts it to the rest of the app (CarPlay screen, audio, input, car mic).
 *
 * Video frames (H.264 Annex-B) arrive in [onVideo]; car touches go in with [touch].
 */
object AndroidAutoHU {
    private const val AA_HU_SERVER_PORT = 5277   // Android Auto developer "Start head unit server"

    @Volatile var status = 0; private set
    @Volatile var videoWidth = 0; private set
    @Volatile var videoHeight = 0; private set
    @Volatile var marginX = 0; private set
    @Volatile var marginY = 0; private set
    /** Told when AA (re)reports its frame size + margins (UI thread work is the listener's job). */
    @Volatile var videoListener: ((Int, Int, Int, Int) -> Unit)? = null
    /** Called on the head unit's reader thread for each H.264 access unit (SPS/PPS first). */
    @Volatile var videoSink: ((ByteArray) -> Unit)? = null

    @Volatile var started = false; private set

    // The head unit; needs the bundled head-unit certificate + key (aa/HeadUnitIdentity).
    @Volatile private var own: dev.hatak.carplayprobe.aa.AapHeadUnit? = null
    @Volatile private var ownDump: java.io.OutputStream? = null   // desk tests: raw AA video
    private var ownDumped = 0L
    val usingOwnHeadUnit get() = own != null
    /** Video rate asked of Android Auto and used by our CarPlay encoder in AA mode: 30 (default) or 60.
     *  60 only costs anything while the picture moves (AA sends frames on change). Main screen "Smooth motion"; DebugActivity `--ei aafps 60`. */
    fun fps(ctx: Context): Int = if (ctx.getSharedPreferences("aa_hu", Context.MODE_PRIVATE).getInt("fps", 30) >= 60) 60 else 30
    fun setFps(ctx: Context, fps: Int) = ctx.getSharedPreferences("aa_hu", Context.MODE_PRIVATE).edit().putInt("fps", if (fps >= 60) 60 else 30).apply()
    /** Desk test (DebugActivity `--ez aadrop true`): cut our head unit's connection; it reconnects. */
    fun dropOwnSession() { own?.dropConnection() }
    private val ownEvents = object : dev.hatak.carplayprobe.aa.AapHeadUnit.Events {
        override fun status(code: Int) {
            if (code == 8) ownDump?.let { d -> runCatching { d.close() }; ownDump = null }   // desk dump: one session
            onStatus(code)
        }
        override fun videoInit(w: Int, h: Int, marginX: Int, marginY: Int) = onVideoInit(w, h, marginX, marginY)
        override fun video(annexB: ByteArray) {
            ownDump?.let { d -> runCatching { d.write(annexB); ownDumped += annexB.size; if (ownDumped > (40 shl 20)) { d.close(); ownDump = null } } }
            onVideo(0, annexB)
        }
        override fun audioInit(type: Int, rate: Int, ch: Int, bits: Int) = onAudioInit(type, rate, ch, bits)
        override fun audioUninit(type: Int) = onAudioUninit(type, 0, 0, 0)
        override fun audio(type: Int, pcm: ByteArray) = onAudio(type, pcm)
        override fun mic(open: Boolean, rate: Int, ch: Int, bits: Int) = onMic(if (open) 1 else 0, rate, ch, bits)
        override fun mediaStatus(state: Int) = onMediaStatus(state, 0, 0, 0)
    }

    @Synchronized fun start(ctx: Context, width: Int, height: Int, fps: Int = 30, dpi: Int = 160, dumpVideo: Boolean = false): Boolean {
        if (own != null) return true
        val identity = dev.hatak.carplayprobe.aa.HeadUnitStore.load(ctx)
        if (identity == null) {
            LogBus.log("aa: no head-unit certificate imported — Android Auto can't start (main screen: Head-unit certificate > Import)")
            return false
        }
        LogBus.log("aa: our own head unit ${width}x$height@$fps dpi $dpi")
        if (dumpVideo && BuildConfig.DEBUG) ownDump = ctx.getExternalFilesDir(null)?.let { java.io.BufferedOutputStream(java.io.FileOutputStream(java.io.File(it, "aa.h264")), 256 * 1024) }
        own = dev.hatak.carplayprobe.aa.AapHeadUnit(identity, width, height, fps, dpi, ownEvents).also { it.start() }
        started = true
        return true
    }

    /** Tear our head unit down (end of a drive, or Stop): drop the Android Auto connection, release the
     *  audio tracks and mic, and reset state so a later [start] builds a fresh one. Without this the head
     *  unit used to be cleaned only by the process dying; now a session can end without that. */
    @Synchronized fun stop() {
        if (own == null && !started) return
        LogBus.log("aa: stopping our head unit")
        runCatching { own?.stop() }; own = null
        runCatching { CarMic.stop() }
        tracks.values.forEach { runCatching { it.stop(); it.release() } }; tracks.clear()
        runCatching { ownDump?.close() }; ownDump = null
        status = 0; inputOpen = false; started = false
    }

    /**
     * Is Android Auto's head unit server running? Checked WITHOUT connecting (a connection would look
     * like a car to AA): briefly try to bind its port; "address in use" means AA is listening.
     * Blocking but fast; call off the main thread.
     */
    fun isHeadUnitServerRunning(): Boolean = try {
        java.net.ServerSocket().use { s ->
            s.reuseAddress = false
            s.bind(InetSocketAddress("127.0.0.1", AA_HU_SERVER_PORT))
        }
        false
    } catch (_: java.net.BindException) {
        true
    } catch (_: Exception) {
        false
    }

    // Input only while Android Auto's session is up (connected / video ready). With libSdAuto, input after a drop crashed in
    // InputSource::sendInputReport on the next car button press (Honor car test, 2026-10-15).
    @Volatile private var inputOpen = false
    private fun inputOk(): Boolean {
        if (inputOpen) return true
        if (inputDropped++ % 20 == 0) LogBus.log("aa: input ignored, Android Auto session not up (status $status)")
        return false
    }
    private var inputDropped = 0
    fun touch(x: Int, y: Int, action: Int) { if (inputOk()) own?.touch(x, y, action) }
    fun key(keycode: Int, down: Boolean) { if (inputOk()) own?.key(keycode, down) }
    fun tap(keycode: Int) { key(keycode, true); key(keycode, false) }
    /** Rotary controller turn: [delta] detents, + = clockwise (AA KEYCODE_ROTARY_CONTROLLER). */
    fun knob(delta: Int) { if (inputOk()) own?.knob(KEYCODE_ROTARY_CONTROLLER, delta) }
    private const val KEYCODE_ROTARY_CONTROLLER = 65536

    // --- events from the head unit (AapHeadUnit.Events -> ownEvents) ---
    @JvmStatic fun onStatus(code: Int) {
        status = code
        when (code) { 4, 17 -> inputOpen = true; 5, 8 -> inputOpen = false }
        val what = when (code) { 3 -> "starting"; 4 -> "connected"; 5 -> "failed"; 8 -> "removed"; 9 -> "phone connected"; 17 -> "video ready"; else -> "" }
        LogBus.log("aa: status $code $what")
    }
    @JvmStatic fun onVideoInit(w: Int, h: Int, mx: Int, my: Int) {
        videoWidth = w; videoHeight = h; marginX = mx; marginY = my
        videoListener?.invoke(w, h, mx, my)
        LogBus.log("aa: video ${w}x$h (margins $mx,$my)")
    }
    @JvmStatic fun onVideo(type: Int, data: ByteArray) { videoSink?.invoke(data) }
    // Android Auto sends its audio to the head unit (us) instead of playing it on the phone. Until the
    // car's CarPlay audio works (see docs/SOUND_STATUS.md), play it on the phone so it isn't lost.
    // One AudioTrack per AA stream: type 0 = media, others = navigation guidance / system sounds.
    private val tracks = java.util.concurrent.ConcurrentHashMap<Int, android.media.AudioTrack>()

    // W app: the car plays Android Auto's audio, so nothing is played on the phone; a real-time pacer
    // takes over the phone player's other job (its blocking writes kept AA's delivery at real-time
    // speed). The current app still plays on the phone (there the car stays silent).
    private val phonePlayback = !BuildConfig.BOX_WIRELESS_LIBS

    /** An AA voice stream (Assistant reply, prompts — any type but 0) is open. */
    // Open AA voice streams by type (one boolean was cleared by any type's uninit — review finding 7).
    private val openVoice = java.util.concurrent.ConcurrentHashMap.newKeySet<Int>()
    val voiceStreamActive get() = openVoice.isNotEmpty()
    @Volatile private var voiceInitsSinceMicClose = 0
    @JvmStatic fun onAudioUninit(type: Int, a: Int, b: Int, c: Int) { if (type != 0) openVoice.remove(type) }

    // Events run on the head unit's threads: every body is guarded so one failure can't end the session.
    @JvmStatic fun onAudioInit(type: Int, rate: Int, ch: Int, bits: Int) {
        try { audioInit(type, rate, ch, bits) } catch (e: Throwable) { LogBus.log("aa: audio init $type failed: $e") }
    }
    private fun audioInit(type: Int, rate: Int, ch: Int, bits: Int) {
        if (rate <= 0 || ch <= 0 || bits <= 0) { LogBus.log("aa: ignoring audio stream $type with $rate Hz x$ch $bits-bit"); return }
        if (type != 0) { openVoice.add(type); voiceInitsSinceMicClose++ }
        streamRates[type] = rate
        streamChannels[type] = ch
        pacers[type] = Pacer(rate, ch * (bits / 8))
        LogBus.log("aa: audio stream ${if (type == 0) "media" else "type $type"} $rate Hz x$ch $bits-bit -> " +
            if (phonePlayback) "phone speaker" else "car")
        tracks.remove(type)?.let { runCatching { it.stop(); it.release() } }
        if (!phonePlayback) return
        try {
            val chMask = if (ch == 1) android.media.AudioFormat.CHANNEL_OUT_MONO else android.media.AudioFormat.CHANNEL_OUT_STEREO
            val enc = if (bits == 8) android.media.AudioFormat.ENCODING_PCM_8BIT else android.media.AudioFormat.ENCODING_PCM_16BIT
            // NOT USAGE_MEDIA / NAVIGATION_GUIDANCE: while projecting, Android Auto's audio policy reroutes
            // MEDIA+GAME and ASSISTANT+NAVIGATION_GUIDANCE into a remote submix it sends to the head unit
            // (us) — our own playback was swallowed and looped back, never reaching the speaker.
            // USAGE_UNKNOWN isn't captured and still follows the media volume.
            val usage = android.media.AudioAttributes.USAGE_UNKNOWN
            val min = android.media.AudioTrack.getMinBufferSize(rate, chMask, enc)
            val t = android.media.AudioTrack.Builder()
                .setAudioAttributes(android.media.AudioAttributes.Builder().setUsage(usage)
                    .setContentType(if (type == 0) android.media.AudioAttributes.CONTENT_TYPE_MUSIC
                                    else android.media.AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setAudioFormat(android.media.AudioFormat.Builder().setSampleRate(rate)
                    .setChannelMask(chMask).setEncoding(enc).build())
                .setBufferSizeInBytes(maxOf(min * 4, rate * ch * (bits / 8) / 5))   // >= 200 ms
                .setTransferMode(android.media.AudioTrack.MODE_STREAM)
                .build()
            t.play()
            tracks[type] = t
        } catch (e: Throwable) {
            LogBus.log("aa: can't play audio stream $type on the phone: $e")
        }
    }
    @JvmStatic fun onAudio(type: Int, pcm: ByteArray) {
        try { audio(type, pcm) } catch (e: Throwable) { if (audioWarned.add(type + 200)) LogBus.log("aa: audio on stream $type failed: $e") }
    }
    private fun audio(type: Int, pcm: ByteArray) {
        if (phonePlayback) {
            val t = tracks[type]
            if (t == null) { if (audioWarned.add(type)) LogBus.log("aa: audio for stream $type but no player for it"); return }
            val rc = runCatching { t.write(pcm, 0, pcm.size) }.getOrElse { -1000 }   // blocking: paces AA
            if (rc < 0 && audioWarned.add(type + 100)) LogBus.log("aa: phone player write failed rc=$rc (stream $type)")
            if (audioFirst.add(type)) LogBus.log("aa: first audio on stream $type: ${pcm.size} B -> phone player rc=$rc, state ${t.playState}")
        } else {
            pacers[type]?.hold(pcm.size)
            if (audioFirst.add(type)) LogBus.log("aa: first audio on stream $type: ${pcm.size} B -> car (paced in real time)")
        }
        // To the car: music (type 0), and Assistant replies / navigation prompts (other types, mono) —
        // voice takes the car stream while it plays (AA ducks or pauses its music then anyway). Not while
        // the car-mic session holds the stream (that one is the 24 kHz speech stream).
        val now = android.os.SystemClock.elapsedRealtime()
        if (type == 0) {
            if (now - lastVoiceMs > 300 && !CarMic.running) runCatching { toCar.push(pcm, streamRates[type] ?: 48_000) }
        } else {
            lastVoiceMs = now
            // While the car-mic session holds the speech stream: the reply goes out on it (CarMic).
            val ch = streamChannels[type] ?: 1; val rate = streamRates[type] ?: 48_000
            if (!CarMic.pushReply(pcm, rate, ch) && !CarMic.running) runCatching { toCar.push(toStereo(pcm, ch), rate, holdIfRefused = true) }
        }
    }

    /** Holds the AA audio callback so chunks are taken at real-time speed (up to [LEAD_MS] early). */
    private class Pacer(private val rate: Int, private val bytesPerFrame: Int) {
        private var startNs = 0L; private var frames = 0L
        fun hold(bytes: Int) {
            val now = System.nanoTime()
            if (startNs == 0L) startNs = now
            frames += bytes / maxOf(bytesPerFrame, 1)
            val due = startNs + frames * 1_000_000_000L / rate - LEAD_MS * 1_000_000L
            when {
                due > now -> Thread.sleep((due - now) / 1_000_000L, ((due - now) % 1_000_000L).toInt())
                now - due > 500_000_000L -> {   // after a pause: restart the clock (and the count: no overflow on long drives)
                    frames = bytes / maxOf(bytesPerFrame, 1).toLong()
                    startNs = now - frames * 1_000_000_000L / rate + LEAD_MS * 1_000_000L
                }
            }
        }
        companion object { const val LEAD_MS = 120L }
    }
    private val pacers = java.util.concurrent.ConcurrentHashMap<Int, Pacer>()
    @Volatile private var lastVoiceMs = 0L
    private val streamChannels = java.util.concurrent.ConcurrentHashMap<Int, Int>()
    private fun toStereo(pcm: ByteArray, ch: Int): ByteArray {
        if (ch == 2) return pcm
        val out = ByteArray(pcm.size * 2)
        var i = 0; var o = 0
        while (i + 1 < pcm.size) { out[o] = pcm[i]; out[o + 1] = pcm[i + 1]; out[o + 2] = pcm[i]; out[o + 3] = pcm[i + 1]; i += 2; o += 4 }
        return out
    }
    private val streamRates = java.util.concurrent.ConcurrentHashMap<Int, Int>()

    /**
     * AA media PCM (s16 stereo) -> the car's CarPlay audio stream, the same native path mirror mode
     * feeds from AudioPlaybackCapture: resampled to the car's rate and sent in 10 ms blocks.
     */
    private object toCar {
        private var outRate = 0
        private var pos = 0.0                       // fractional read position into `pend` (frames)
        private var pend = ShortArray(0)            // carried-over input frames (interleaved L,R)
        private var block = ByteArray(0); private var fill = 0
        private var sent = 0L

        // Audio refused while the music stream is (re)set up — e.g. the chime/reply right after the car-mic
        // session ends — is held (max 2 s old) and sent once the stream takes it again: by a 10 ms ticker,
        // not only when new audio arrives (it sat there 2.5 s once — review finding 3). During the Assistant
        // window (mic closed -> reply over) the ticker also keeps the stream fed with silence whenever AA
        // sends nothing, so the freshly set-up stream never runs dry (review finding 5).
        private val backlog = ArrayDeque<Pair<Long, ByteArray>>()
        @Volatile private var window = false
        private var silence = ByteArray(0)
        // When the audio sent so far runs out if the car plays it in real time. Silence is filled only once
        // this has passed (the stream really ran dry) — filling whenever AA was quiet for 30 ms put silence
        // between every 43 ms reply chunk (AA hands voice over in 4096 B pieces) and chopped the reply up.
        // It must follow the stream exactly: the car times our audio by the samples sent, not by the clock.
        // It used to restart from "now" whenever a send came late, so each block the ticker sent a little late
        // (every tick takes a bit over 10 ms) was silently lost from the stream's timeline — about 5-13 % while
        // only silence was sent (car test 2026-10-16: pauses left the stream 0.2-0.7 s further behind each
        // time, until past the car's 1000 ms buffer the music went silent). Now only a real gap (the stream
        // set up again, sends refused for a while) restarts it; small lateness is caught up by the ticker.
        private var playEndNs = 0L
        private const val REANCHOR_NS = 200_000_000L
        // Where the last Assistant voice audio (reply, prompt) ends on the stream's timeline. The car plays it
        // CAR_OUTPUT_MS later: its media buffer (setup-audio "audioLatencyMs" 1000) + output latency (131 ms).
        // Voice only: music doesn't delay the car mic (the AA screen's mic button while music plays).
        @Volatile private var voiceEndNs = 0L
        private const val CAR_OUTPUT_MS = 1_150L
        /** ms until the car has played the voice audio sent so far (0 = already played). */
        fun msUntilVoicePlayedOut(): Long = (CAR_OUTPUT_MS + (voiceEndNs - System.nanoTime()) / 1_000_000L).coerceIn(0L, 2_500L)
        private var fills = 0L
        private fun send(b: ByteArray, voice: Boolean = false): Int {
            val rc = AudioCapture.nativeSendAudio(b, b.size, b.size / 4)
            if (rc == 0 && outRate != 0) {
                val now = System.nanoTime()
                playEndNs = (if (playEndNs < now - REANCHOR_NS) now else playEndNs) + (b.size / 4) * 1_000_000_000L / outRate
                if (voice) voiceEndNs = playEndNs
            }
            return rc
        }

        fun assistantWindow(on: Boolean) {
            window = on
            if (on) ensureTicker()
        }

        private var ticker: Thread? = null
        @Synchronized private fun ensureTicker() {
            if (ticker != null) return
            ticker = Thread({
                while (true) {
                    Thread.sleep(10)
                    runCatching { tick() }
                }
            }, "aa-car-ticker").apply { isDaemon = true; start() }
        }

        @Synchronized private fun tick() {
            val now = System.nanoTime()
            while (backlog.isNotEmpty() && now - backlog.first().first > 2_000_000_000L) backlog.removeFirst()
            if (backlog.isNotEmpty()) {
                repeat(2) {
                    if (backlog.isNotEmpty() && send(backlog.first().second, voice = true) == 0) {
                        backlog.removeFirst()
                        if (backlog.isEmpty()) LogBus.log("aa: held audio delivered to the car")
                    }
                }
            } else if (!CarMic.running && outRate != 0 && now >= playEndNs) {
                // Always once music has been forwarded — while it plays, in the Assistant window, and paused.
                // A stall in Android Auto's audio (about 1 s at the start of a session under qemu, ~0.4 s after
                // the car mic) otherwise left the stream that much behind real time for good, and so did a pause
                // (nothing sent while paused: car test 2026-10-16, music inaudible after play until an Assistant
                // episode set up a new stream). The car buffers 1000 ms: choppy, or nothing at all past that.
                // Up to 3 blocks per tick: one per 10 ms, plus what the tick came late (see playEndNs).
                if (silence.size != block.size) silence = ByteArray(block.size)
                var n = 0
                while (n < 3 && System.nanoTime() >= playEndNs) {
                    if (send(silence) != 0) break
                    n++
                    if (fills++ % 3000 == 0L) LogBus.log("aa: car stream ran dry — filling silence (${fills} blocks so far)")
                }
            }
        }

        @Synchronized fun push(pcm: ByteArray, inRate: Int, holdIfRefused: Boolean = false) {
            if (outRate == 0) {
                outRate = AudioCapture.nativeAudioRate()
                block = ByteArray(outRate / 100 * 4)
                LogBus.log("aa: forwarding media to the car $inRate Hz -> $outRate Hz")
                ensureTicker()   // keeps the stream fed through stalls (see tick())
            }
            val inFrames = pcm.size / 4
            val src = ShortArray(pend.size + inFrames * 2)
            System.arraycopy(pend, 0, src, 0, pend.size)
            for (i in 0 until inFrames * 2) src[pend.size + i] = ((pcm[2 * i + 1].toInt() shl 8) or (pcm[2 * i].toInt() and 0xff)).toShort()
            val total = src.size / 2
            val step = inRate.toDouble() / outRate
            while (pos + 1 < total) {
                val i = pos.toInt(); val f = pos - i
                for (c in 0..1) {
                    val a = src[2 * i + c]; val b = src[2 * (i + 1) + c]
                    val v = (a + (b - a) * f).toInt()
                    block[fill++] = v.toByte(); block[fill++] = (v shr 8).toByte()
                }
                if (fill == block.size) {
                    val rc: Int
                    if (backlog.isNotEmpty()) {
                        backlog.addLast(System.nanoTime() to block.copyOf()); if (backlog.size > 400) backlog.removeFirst()
                        rc = 0
                    } else {
                        rc = send(block, voice = holdIfRefused)
                        if (rc != 0 && holdIfRefused) {
                            backlog.addLast(System.nanoTime() to block.copyOf()); ensureTicker()
                            LogBus.log("aa: car stream not ready (rc=$rc) — holding the voice audio")
                        }
                    }
                    if (sent++ % 500 == 0L) LogBus.log("aa: media block $sent -> car rc=$rc" + if (rc != 0) " (not forwarded)" else "")
                    fill = 0
                }
                pos += step
            }
            val keep = pos.toInt()
            pend = src.copyOfRange(2 * keep, src.size)
            pos -= keep
        }
    }
    private val audioWarned = java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<Int, Boolean>())
    private val audioFirst = java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<Int, Boolean>())

    /**
     * Car voice button in Android Auto mode: send AA's voice key so Assistant opens INSIDE the
     * projection (on the car screen) instead of as a phone app. AA then opens our head-unit mic.
     */
    // Android Auto pauses its music while Assistant runs and doesn't resume it on this head unit. Like a
    // car head unit, resume it when Assistant is done — only if music was playing when it started.
    @Volatile private var mediaStatus = 0              // 2 playing, 3 paused (AA media_status)
    @JvmStatic fun onMediaStatus(status: Int, a: Int, b: Int, c: Int) { mediaStatus = status }

    // One Assistant "episode" = from the voice press until the reply is over (follow-ups included). Whether
    // music was playing is decided once at its start (it used to stick across episodes — review finding 6).
    @Volatile private var inEpisode = false
    @Volatile private var resumeAfterAssistant = false
    @Volatile private var episodeGen = 0
    private fun assistantStarting() {
        if (inEpisode) return
        inEpisode = true
        resumeAfterAssistant = mediaStatus == 2
        episodeGen++
    }

    // Called when AA closes its mic. The car-mic session ends at once (music stream set up again; the reply
    // plays on it — the car doesn't play it on the speech stream). AA then plays a short "done listening"
    // chime (the 1st voice stream) and — once Google answered, 0.8-4.5 s later — the reply (the 2nd). The
    // old check took the chime for the reply and sent PLAY 3.5 s after it, cutting slow replies (review
    // finding 2). Now: done after the 2nd voice stream closes + 1.5 s quiet, or 15 s with no reply, or as soon
    // as AA resumes its music by itself (its Assistant is over). Then PLAY only if AA hasn't resumed after 2 s.
    // The no-reply limit was 8 s: twice Google took longer (car test 2026-10-16, 15:05 and 15:06 — AA's voice
    // session still open, no reply yet) and our PLAY 10 s after the mic closed cancelled the Assistant.
    @Volatile private var finisherGen = 0
    private fun assistantFinished() {
        val closedAt = android.os.SystemClock.elapsedRealtime()
        val myFinisher = ++finisherGen   // only the newest finisher closes the window / ends the episode
        voiceInitsSinceMicClose = if (voiceStreamActive) 1 else 0   // a chime may already be playing
        val gen = episodeGen
        toCar.assistantWindow(true)
        Thread({
            while (true) {
                Thread.sleep(200)
                if (myFinisher != finisherGen) return@Thread   // a later mic close took over
                if (CarMic.running || gen != episodeGen) { toCar.assistantWindow(false); return@Thread }   // a follow-up / new episode took over
                val t = android.os.SystemClock.elapsedRealtime()
                if (t - closedAt > 60_000) break
                if (voiceStreamActive) continue
                if (mediaStatus == 2) break   // AA resumed its music itself
                if (voiceInitsSinceMicClose >= 2 && t - lastVoiceMs > 1_500) break
                if (voiceInitsSinceMicClose < 2 && t - closedAt > 15_000) break
            }
            if (myFinisher != finisherGen) return@Thread
            toCar.assistantWindow(false)
            val resume = resumeAfterAssistant
            inEpisode = false; resumeAfterAssistant = false
            if (!resume) return@Thread
            Thread.sleep(2_000)
            if (mediaStatus != 2 && !CarMic.running) {
                LogBus.log("aa: Assistant done, AA didn't resume its music — resuming it (media key PLAY)")
                key(android.view.KeyEvent.KEYCODE_MEDIA_PLAY, true)
                key(android.view.KeyEvent.KEYCODE_MEDIA_PLAY, false)
            } else LogBus.log("aa: Assistant done — music ${if (mediaStatus == 2) "resumed by Android Auto" else "left paused"}")
        }, "aa-resume").start()
    }

    // The car can send its voice-button press twice within a second (car test 145704: 0.75 s apart); a
    // second KEYCODE_SEARCH then cancels the Assistant that just opened. Ignore repeats for 2.5 s.
    @Volatile private var lastVoiceButtonMs = 0L

    fun voiceButton() {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastVoiceButtonMs < 2500) { LogBus.log("aa: car voice button again within 2.5 s — ignored (repeat)"); return }
        lastVoiceButtonMs = now
        assistantStarting()
        LogBus.log("aa: car voice button -> Android Auto Assistant (KEYCODE_SEARCH) + the car's mic")
        CarMic.start()   // start the car's mic stream now; AA opens its mic ~0.4 s later
        key(android.view.KeyEvent.KEYCODE_SEARCH, true)
        key(android.view.KeyEvent.KEYCODE_SEARCH, false)
        // If AA never opens its mic (Assistant didn't start, AA link gone), nothing would ever stop the car
        // mic: music stays gated off for good. Give up after 5 s.
        val opensBefore = micOpens
        Thread({
            Thread.sleep(5_000)
            if (micOpens == opensBefore && CarMic.running) {
                LogBus.log("aa: Android Auto didn't open its mic within 5 s — stopping the car mic, back to music")
                CarMic.stop(); inEpisode = false
            }
        }, "aa-voice-watchdog").start()
    }

    // Head-unit mic: AA asks for mic audio while Assistant listens; CarMic feeds it the CAR's mic
    // (decoded from the CarPlay speechRecognition stream). Deliberately no phone-mic fallback.
    @Volatile private var micOpen = false
    @Volatile private var micOpens = 0   // mic_init count (watchdog / follow-up checks)
    @JvmStatic fun onMic(open: Int, rate: Int, ch: Int, bits: Int) {
        try { mic(open, rate, ch, bits) } catch (e: Throwable) { LogBus.log("aa: mic ${if (open != 0) "open" else "close"} failed: $e") }
    }
    private fun mic(open: Int, rate: Int, ch: Int, bits: Int) {
        if (open == 0) { micOpen = false; LogBus.log("aa: mic closed by Android Auto"); CarMic.stop(); assistantFinished(); return }
        micOpen = true
        val myOpen = ++micOpens
        assistantStarting()
        LogBus.log("aa: mic opened by Android Auto ($rate Hz x$ch $bits-bit) -> feeding the car's mic")
        if (rate > 0) CarMic.outRate = rate
        if (!CarMic.running && (voiceStreamActive || toCar.msUntilVoicePlayedOut() > 0)) {
            // A follow-up question while the reply still plays: starting the car mic now would tear the music
            // stream (carrying the reply) down mid-sentence (review finding 4). Wait for the reply (max 4 s) —
            // and for the car to play it: AA closes its stream once it has handed the reply over, ~1.1 s before
            // the car has played the end (car test 2026-10-16: "...what's yours?" cut off by the car mic).
            Thread({
                val until = android.os.SystemClock.elapsedRealtime() + 4_000
                while (voiceStreamActive && android.os.SystemClock.elapsedRealtime() < until) Thread.sleep(50)
                val wait = toCar.msUntilVoicePlayedOut()
                if (wait > 0) { LogBus.log("aa: follow-up — car mic in $wait ms, once the car has played the reply"); Thread.sleep(wait) }
                if (micOpen && micOpens == myOpen) CarMic.start()   // AA may have closed the mic meanwhile
            }, "car-mic-followup").start()
        } else CarMic.start()
    }
    fun micPush(pcm: ByteArray, len: Int) { own?.micPush(pcm, len) }
}

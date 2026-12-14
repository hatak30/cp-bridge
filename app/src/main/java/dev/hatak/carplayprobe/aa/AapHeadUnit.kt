package dev.hatak.carplayprobe.aa

import dev.hatak.carplayprobe.LogBus
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Our own Android Auto head unit (replaces the box's libSdAuto): the car side of AAP, in-process, 64-bit.
 * Connects to Android Auto's developer head unit server on this phone (127.0.0.1:5277), does the version
 * exchange and TLS (as the client, with the user's head-unit certificate), announces our services, then
 * receives video/audio and sends input and mic audio. Wire facts: docs/AAP_PROTOCOL.md.
 *
 * It reports through [Events] exactly what libSdAuto's callbacks reported, so AndroidAutoHU (and the CarPlay
 * side behind it) is unchanged. Like a car, it reconnects when Android Auto drops the session.
 *
 * Threads per connection: the reader (frames in, video, control), one writer (every frame out, so TLS records
 * go on the wire in the order they are sealed and callers never touch the socket), one worker per audio
 * channel (AndroidAutoHU paces audio in real time by blocking; that must not hold up video on the reader),
 * one for mic open/close (CarMic start/stop can block), and a pinger that also notices a hung phone.
 */
class AapHeadUnit(
    private val identity: HeadUnitIdentity,
    private val width: Int, private val height: Int, private val fps: Int, private val dpi: Int,
    private val ev: Events,
) {
    /** libSdAuto's callback set. Audio types: 0 media, 1 guidance/speech, 2 system (as AndroidAutoHU uses them). */
    interface Events {
        fun status(code: Int)                                  // 3 starting, 4 connected, 5 failed, 8 removed, 17 video ready
        fun videoInit(w: Int, h: Int, marginX: Int, marginY: Int)
        fun video(annexB: ByteArray)
        fun audioInit(type: Int, rate: Int, ch: Int, bits: Int)
        fun audioUninit(type: Int)
        fun audio(type: Int, pcm: ByteArray)
        fun mic(open: Boolean, rate: Int, ch: Int, bits: Int)
        fun mediaStatus(state: Int)                            // 1 stopped, 2 playing, 3 paused
    }

    // Our channel ids (we choose them in service discovery).
    private companion object {
        const val CH_CONTROL = 0; const val CH_INPUT = 1; const val CH_SENSOR = 2; const val CH_VIDEO = 3
        const val CH_MEDIA = 4; const val CH_SPEECH = 5; const val CH_SYSTEM = 6; const val CH_MIC = 7; const val CH_PLAYBACK = 8

        // Control messages
        const val VERSION_REQUEST = 1; const val VERSION_RESPONSE = 2; const val SSL_HANDSHAKE = 3; const val AUTH_COMPLETE = 4
        const val SERVICE_DISCOVERY_REQUEST = 5; const val SERVICE_DISCOVERY_RESPONSE = 6
        const val CHANNEL_OPEN_REQUEST = 7; const val CHANNEL_OPEN_RESPONSE = 8
        const val PING_REQUEST = 0x0B; const val PING_RESPONSE = 0x0C
        const val NAV_FOCUS_REQUEST = 0x0D; const val NAV_FOCUS_RESPONSE = 0x0E
        const val SHUTDOWN_REQUEST = 0x0F; const val SHUTDOWN_RESPONSE = 0x10
        const val VOICE_SESSION = 0x11; const val AUDIO_FOCUS_REQUEST = 0x12; const val AUDIO_FOCUS_RESPONSE = 0x13
        // AV channels
        const val MEDIA_DATA = 0x0000; const val MEDIA_CODEC_CONFIG = 0x0001
        const val AV_SETUP_REQUEST = 0x8000; const val AV_START = 0x8001; const val AV_STOP = 0x8002; const val AV_SETUP_RESPONSE = 0x8003
        const val AV_ACK = 0x8004; const val MIC_REQUEST = 0x8005; const val MIC_RESPONSE = 0x8006
        const val VIDEO_FOCUS_REQUEST = 0x8007; const val VIDEO_FOCUS_INDICATION = 0x8008
        // Input / sensor / playback status
        const val INPUT_REPORT = 0x8001; const val KEY_BINDING_REQUEST = 0x8002; const val KEY_BINDING_RESPONSE = 0x8003
        const val SENSOR_REQUEST = 0x8001; const val SENSOR_RESPONSE = 0x8002; const val SENSOR_BATCH = 0x8003
        const val PLAYBACK_STATUS = 0x8001
        const val SENSOR_NIGHT = 10; const val SENSOR_DRIVING_STATUS = 13

        const val MIC_RATE = 16000
        val AUDIO_CONFIG = mapOf(CH_MEDIA to Triple(48000, 2, 16), CH_SPEECH to Triple(16000, 1, 16), CH_SYSTEM to Triple(16000, 1, 16))
        val AUDIO_TYPE = mapOf(CH_MEDIA to 0, CH_SPEECH to 1, CH_SYSTEM to 2)      // -> Events audio type
        val AUDIO_STREAM_TYPE = mapOf(CH_MEDIA to 3, CH_SPEECH to 1, CH_SYSTEM to 2)   // AAP AudioStreamType
        // Keys we may send (Android KeyEvent codes, which AAP uses) + the rotary controller.
        val KEYCODES = intArrayOf(3, 4, 5, 6, 19, 20, 21, 22, 23, 66, 84, 85, 86, 87, 88, 126, 127, 219, 231,
            65536, 65537, 65538, 65540)

        const val PING_MS = 5_000L
        const val SILENT_MS = 15_000L       // nothing at all from the phone this long (it answers pings): hung, drop it
        const val MIC_QUEUE_MAX = 50        // ~1.5 s of mic chunks waiting for the writer: beyond that, drop mic audio
        const val RECONNECT_MS = 2_000L
    }

    @Volatile private var stopped = false
    @Volatile private var conn: Conn? = null
    @Volatile private var night = false
    @Volatile var videoFrames = 0; private set

    // The UI area: Android Auto renders one of its fixed resolutions; the car's screen is the middle of it.
    private val res: Triple<Int, Int, Int> = when {   // (enum, w, h): 800x480, 1280x720, 1920x1080
        width <= 800 && height <= 480 -> Triple(1, 800, 480)
        width <= 1280 && height <= 720 -> Triple(2, 1280, 720)
        else -> Triple(3, 1920, 1080)
    }
    private val marginX = (res.second - width).coerceAtLeast(0)
    private val marginY = (res.third - height).coerceAtLeast(0)

    /** Runs sessions until [stop]: connect, serve, and after Android Auto drops, reconnect like a car does. */
    fun start() = thread(name = "aap-hu", isDaemon = true) {
        var attempt = 0
        while (!stopped) {
            if (attempt == 0) ev.status(3)
            val s = connect(++attempt) ?: continue
            attempt = 0
            if (stopped) { runCatching { s.close() }; break }   // stop() came while connecting
            val c = Conn(s)
            conn = c
            if (stopped) { c.close() }
            try { c.run() } catch (e: Exception) {
                if (!stopped) LogBus.log("aap: session ended: $e" + (e.cause?.let { " / cause $it" } ?: ""))
            }
            c.teardown()
            conn = null
            ev.status(8)
            LogBus.log("aap: Android Auto session over ($videoFrames video frames so far)")
            if (!stopped) Thread.sleep(RECONNECT_MS)
        }
    }

    fun stop() { stopped = true; conn?.close() }
    /** Desk test: cut the current connection as if Android Auto dropped it (we reconnect). */
    fun dropConnection() { conn?.close() }

    private fun connect(attempt: Int): Socket? = try {
        Socket().apply { tcpNoDelay = true; connect(InetSocketAddress("127.0.0.1", 5277), 1500) }
    } catch (_: Exception) {
        if (attempt == 1 || attempt % 10 == 0) LogBus.log("aap: Android Auto head unit server not reachable on 127.0.0.1:5277 " +
            "(Android Auto > developer settings > Start head unit server) — retrying")
        Thread.sleep(RECONNECT_MS)
        null
    }

    // ---- API (any thread) ------------------------------------------------------------------------

    /** x, y in the car screen's size ([width] x [height]); action 0 down, 1 up, 2 move (as MotionEvent). */
    fun touch(x: Int, y: Int, action: Int) {
        val cx = x.coerceIn(0, width - 1); val cy = y.coerceIn(0, height - 1)
        conn?.input { msg(3) { msg(1) { int(1, cx); int(2, cy); int(3, 0) }; int(2, 0); int(3, action) } }
    }
    fun key(code: Int, down: Boolean) { conn?.input { msg(4) { msg(1) { int(1, code); bool(2, down); int(3, 0); bool(4, false) } } } }
    fun knob(code: Int, delta: Int) { conn?.input { msg(6) { msg(1) { int(1, code); int(2, delta) } } } }
    /** Car mic PCM (16 kHz mono s16) to Android Auto while it listens. */
    fun micPush(pcm: ByteArray, len: Int) { conn?.micPush(pcm, len) }
    fun setNightMode(on: Boolean) { night = on; conn?.sendNight() }

    // ---- one connection --------------------------------------------------------------------------

    private class Out(val ch: Int, val id: Int, val body: ByteArray, val control: Boolean, val plain: Boolean)

    private inner class Conn(private val s: Socket) {
        @Volatile private var alive = true
        @Volatile private var closing = false          // phone said goodbye: send what's queued, then close
        private val out: OutputStream = s.getOutputStream()
        private val inp = BufferedInputStream(s.getInputStream(), 64 * 1024)
        @Volatile private var tls: AapTls? = null
        @Volatile private var encrypted = false
        @Volatile private var micOpen = false
        @Volatile private var micDelivered = false     // the last mic state AndroidAutoHU actually got (open?)
        private var frames = 0                         // this connection's video frames (status 17 on the first)
        @Volatile private var lastRx = System.currentTimeMillis()
        private val sessions = ConcurrentHashMap<Int, Int>()          // channel -> AV session id (acks: any thread)
        private val reassembly = HashMap<Int, ByteArrayOutputStream>() // reader thread only
        private val startedAudio = ConcurrentHashMap.newKeySet<Int>()  // audio types with audioInit, no audioUninit yet
        private val outQ = LinkedBlockingQueue<Out>()
        private var writer: Thread? = null
        private val audio = HashMap<Int, Worker>()
        private val micEvents = Worker("aap-mic", 16)
        private var bad = 0
        private var inputsLogged = 0

        fun run() {
            s.soTimeout = SILENT_MS.toInt()   // until TLS is up (then the pinger watches for silence)
            writer = thread(name = "aap-writer", isDaemon = true) { writeLoop() }
            for (ch in AUDIO_CONFIG.keys) audio[ch] = Worker("aap-audio$ch", 64)
            LogBus.log("aap: connected to Android Auto; head unit ${width}x$height@$fps dpi $dpi -> AA ${res.second}x${res.third} margins $marginX,$marginY")
            sendPlain(CH_CONTROL, VERSION_REQUEST, byteArrayOf(0, 1, 0, 1))
            while (alive && !closing) {
                val f = AapFrame.read(inp)
                lastRx = System.currentTimeMillis()
                val payload = if (f.encrypted) (tls ?: error("encrypted frame before TLS")).unwrap(f.payload) else f.payload
                val m: ByteArray = if (f.type == AapFrame.BULK) payload else {
                    val buf = reassembly.getOrPut(f.channel) { ByteArrayOutputStream() }
                    if (f.type == AapFrame.FIRST) buf.reset()
                    buf.write(payload)
                    if (f.type != AapFrame.LAST) continue
                    buf.toByteArray().also { buf.reset() }
                }
                if (m.size < 2) continue
                val id = AapFrame.u16(m, 0)
                // One bad message must not end the session (unknown fields from a newer Android Auto...) — but
                // a failed version exchange or TLS handshake does: there is no session to keep.
                try { onMessage(f.channel, id, m) } catch (e: Exception) {
                    if (!encrypted) throw e
                    if (bad++ < 10) LogBus.log("aap: ch${f.channel} msg 0x%04x (%d B) failed: %s".format(id, m.size, e))
                }
            }
        }

        /** Stop everything this connection started; tell AndroidAutoHU the mic and audio streams are gone. */
        fun teardown() {
            if (closing) writer?.join(500)   // let the shutdown response go out
            close()
            writer?.join(500)
            for (w in audio.values) w.stop()
            micEvents.stop()
            outQ.clear()
            // By what was delivered, not micOpen: a close still queued in the mic worker was dropped by stop().
            micOpen = false
            if (micDelivered) { micDelivered = false; ev.mic(false, MIC_RATE, 1, 16) }
            for (t in startedAudio) ev.audioUninit(t)
            startedAudio.clear()
        }

        fun close() { alive = false; runCatching { s.close() } }

        private fun onMessage(ch: Int, id: Int, m: ByteArray) {
            if (id == CHANNEL_OPEN_REQUEST) {   // any channel: open it
                LogBus.log("aap: channel $ch open (priority ${proto(m).long(1)})")
                send(ch, CHANNEL_OPEN_RESPONSE, ProtoWriter().int(1, 0), control = true)
                return
            }
            when (ch) {
                CH_CONTROL -> onControl(id, m)
                CH_VIDEO -> onVideo(id, m)
                CH_MEDIA, CH_SPEECH, CH_SYSTEM -> onAudio(ch, id, m)
                CH_MIC -> onMicChannel(id, m)
                CH_INPUT -> if (id == KEY_BINDING_REQUEST) send(CH_INPUT, KEY_BINDING_RESPONSE, ProtoWriter().int(1, 0))
                CH_SENSOR -> if (id == SENSOR_REQUEST) onSensorRequest(proto(m))
                CH_PLAYBACK -> if (id == PLAYBACK_STATUS) proto(m).let { if (it.has(1)) ev.mediaStatus(it.int(1)) }
                else -> LogBus.log("aap: ch$ch msg 0x%04x (%d B) ignored".format(id, m.size))
            }
        }
        private fun proto(m: ByteArray) = Proto.parse(m, 2, m.size - 2)
        private fun body(m: ByteArray) = m.copyOfRange(2, m.size)
        /** A media message's payload: after the 2-byte id and the 8-byte timestamp. */
        private fun media(m: ByteArray) = if (m.size > 10) m.copyOfRange(10, m.size) else null

        private fun onControl(id: Int, m: ByteArray) {
            when (id) {
                VERSION_RESPONSE -> {
                    val st = if (m.size >= 8) AapFrame.u16(m, 6) else 0xFFFF
                    LogBus.log("aap: phone speaks AAP ${if (m.size >= 6) "${AapFrame.u16(m, 2)}.${AapFrame.u16(m, 4)}" else "?"}, status $st")
                    if (st != 0) throw IllegalStateException("version mismatch")
                    LogBus.log("aap: TLS as ${identity.describe()}")
                    val t = AapTls(identity); tls = t
                    sendPlain(CH_CONTROL, SSL_HANDSHAKE, t.handshakeStep(ByteArray(0)))
                }
                SSL_HANDSHAKE -> {
                    val t = tls ?: return
                    val reply = t.handshakeStep(body(m))
                    if (reply.isNotEmpty()) sendPlain(CH_CONTROL, SSL_HANDSHAKE, reply)
                    if (t.handshakeDone && !encrypted) {
                        LogBus.log("aap: TLS up (${t.protocol} ${t.cipherSuite}) — the phone accepted our head-unit certificate")
                        // Queued before anything encrypted can be: encrypted gates every other sender.
                        sendPlain(CH_CONTROL, AUTH_COMPLETE, ProtoWriter().int(1, 0).toByteArray())
                        encrypted = true
                        runCatching { s.soTimeout = 0 }   // the pinger takes over silence detection
                        ev.status(4)
                        thread(name = "aap-ping", isDaemon = true) { pingLoop() }
                    }
                }
                SERVICE_DISCOVERY_REQUEST -> {
                    val p = proto(m)
                    LogBus.log("aap: service discovery from '${p.string(4)}' / '${p.string(5)}'")
                    send(CH_CONTROL, SERVICE_DISCOVERY_RESPONSE, serviceDiscovery())
                }
                PING_REQUEST -> sendPlain(CH_CONTROL, PING_RESPONSE, ProtoWriter().int(1, proto(m).long(1)).toByteArray())
                PING_RESPONSE -> {}
                AUDIO_FOCUS_REQUEST -> {
                    val type = proto(m).int(1)
                    val state = if (type == 4) 3 else 1   // RELEASE -> LOSS, anything else -> GAIN
                    LogBus.log("aap: audio focus request $type -> $state")
                    send(CH_CONTROL, AUDIO_FOCUS_RESPONSE, ProtoWriter().int(1, state))
                }
                NAV_FOCUS_REQUEST -> send(CH_CONTROL, NAV_FOCUS_RESPONSE, ProtoWriter().int(1, 2))
                VOICE_SESSION -> LogBus.log("aap: voice session ${if (proto(m).int(1) == 1) "start" else "end"}")
                SHUTDOWN_REQUEST -> {
                    LogBus.log("aap: phone ends the session (reason ${proto(m).int(1)})")
                    send(CH_CONTROL, SHUTDOWN_RESPONSE, ProtoWriter())
                    closing = true   // the writer sends the response, then teardown closes
                }
                else -> LogBus.log("aap: control msg 0x%04x (%d B) ignored".format(id, m.size))
            }
        }

        private fun serviceDiscovery(): ProtoWriter {
            val sd = ProtoWriter()
            sd.msg(1) { int(1, CH_SENSOR); msg(2) { msg(1) { int(1, SENSOR_DRIVING_STATUS) }; msg(1) { int(1, SENSOR_NIGHT) } } }
            sd.msg(1) {
                int(1, CH_VIDEO)
                msg(3) {
                    int(1, 3)   // H.264
                    msg(4) { int(1, res.first); int(2, if (fps >= 60) 1 else 2); int(3, marginX); int(4, marginY); int(5, dpi) }
                    bool(5, true)
                }
            }
            for ((ch, cfg) in AUDIO_CONFIG) sd.msg(1) {
                int(1, ch)
                msg(3) { int(1, 1); int(2, AUDIO_STREAM_TYPE.getValue(ch)); msg(3) { int(1, cfg.first); int(2, cfg.third); int(3, cfg.second) }; bool(5, true) }
            }
            sd.msg(1) { int(1, CH_MIC); msg(5) { int(1, 1); msg(2) { int(1, MIC_RATE); int(2, 16); int(3, 1) }; bool(3, true) } }
            sd.msg(1) {
                int(1, CH_INPUT)
                msg(4) { for (k in KEYCODES) int(1, k); msg(2) { int(1, width); int(2, height) } }
            }
            sd.msg(1) { int(1, CH_PLAYBACK); bytes(9, ByteArray(0)) }
            sd.string(2, "CarPlay Bridge").string(3, "BMW").string(4, "2026").string(5, "0001")
                .bool(6, false).string(7, "hatak").string(8, "CarPlay Bridge HU").string(9, "1").string(10, "1.0")
                .bool(11, true).bool(12, false)
            return sd
        }

        // ---- AV --------------------------------------------------------------------------------

        private fun setupResponse(ch: Int) = send(ch, AV_SETUP_RESPONSE, ProtoWriter().int(1, 2).int(2, 1).int(3, 0))
        private fun ack(ch: Int, session: Int) = send(ch, AV_ACK, ProtoWriter().int(1, session).int(2, 1))
        private fun videoFocus() = send(CH_VIDEO, VIDEO_FOCUS_INDICATION, ProtoWriter().int(1, 1).bool(2, false))

        private fun onVideo(id: Int, m: ByteArray) {
            when (id) {
                AV_SETUP_REQUEST -> {
                    LogBus.log("aap: video setup (codec ${proto(m).int(1)})")
                    setupResponse(CH_VIDEO); videoFocus()
                    ev.videoInit(res.second, res.third, marginX, marginY)
                }
                AV_START -> { sessions[CH_VIDEO] = proto(m).int(1); LogBus.log("aap: video start, session ${sessions[CH_VIDEO]}") }
                AV_STOP -> LogBus.log("aap: video stop")
                VIDEO_FOCUS_REQUEST -> videoFocus()
                MEDIA_CODEC_CONFIG -> { ev.video(body(m)); ack(CH_VIDEO, sessions[CH_VIDEO] ?: 0) }
                MEDIA_DATA -> {
                    media(m)?.let { ev.video(it) }
                    videoFrames++
                    if (++frames == 1) { ev.status(17); LogBus.log("aap: first video frame (${m.size - 10} B)") }
                    ack(CH_VIDEO, sessions[CH_VIDEO] ?: 0)
                }
                else -> LogBus.log("aap: video msg 0x%04x ignored".format(id))
            }
        }

        // Audio is handed to the channel's worker in arrival order: AndroidAutoHU blocks there to pace it in real
        // time, and the ack goes out after that, so Android Auto still sends at the car's speed — without the
        // reader (video, control) waiting behind it.
        private fun onAudio(ch: Int, id: Int, m: ByteArray) {
            val type = AUDIO_TYPE.getValue(ch)
            val w = audio.getValue(ch)
            when (id) {
                AV_SETUP_REQUEST -> setupResponse(ch)
                AV_START -> {
                    sessions[ch] = proto(m).int(1)
                    val c = AUDIO_CONFIG.getValue(ch)
                    w.post { startedAudio.add(type); ev.audioInit(type, c.first, c.second, c.third) }
                }
                AV_STOP -> w.post { if (startedAudio.remove(type)) ev.audioUninit(type) }
                MEDIA_DATA -> {
                    val pcm = media(m); val session = sessions[ch] ?: 0
                    if (!w.post { pcm?.let { ev.audio(type, it) }; ack(ch, session) }) ack(ch, session)   // worker jammed: keep AA going
                }
                MEDIA_CODEC_CONFIG -> ack(ch, sessions[ch] ?: 0)
                else -> LogBus.log("aap: audio ch$ch msg 0x%04x ignored".format(id))
            }
        }

        private fun onMicChannel(id: Int, m: ByteArray) {
            when (id) {
                AV_SETUP_REQUEST -> setupResponse(CH_MIC)
                MIC_REQUEST -> {
                    val open = proto(m).bool(1)
                    micOpen = open
                    send(CH_MIC, MIC_RESPONSE, ProtoWriter().int(1, 0).int(2, if (open) 1 else 0))
                    micEvents.post { micDelivered = open; ev.mic(open, MIC_RATE, 1, 16) }   // CarMic start/stop can block
                }
                AV_ACK -> {}
                else -> LogBus.log("aap: mic msg 0x%04x ignored".format(id))
            }
        }

        private var micDropped = 0
        fun micPush(pcm: ByteArray, len: Int) {
            if (!micOpen || !encrypted || !alive || len <= 0) return
            if (outQ.size > MIC_QUEUE_MAX) { if (micDropped++ % 50 == 0) LogBus.log("aap: send queue full — dropping mic audio ($micDropped)"); return }
            val ts = System.nanoTime() / 1000
            val b = ByteArray(8 + len)
            for (i in 0 until 8) b[i] = (ts ushr (56 - 8 * i)).toByte()
            System.arraycopy(pcm, 0, b, 8, len)
            sendRaw(CH_MIC, MEDIA_DATA, b)
        }

        // ---- sensors / input ---------------------------------------------------------------------

        private fun onSensorRequest(p: ProtoMsg) {
            val type = p.int(1)
            send(CH_SENSOR, SENSOR_RESPONSE, ProtoWriter().int(1, 0))
            when (type) {
                SENSOR_DRIVING_STATUS -> send(CH_SENSOR, SENSOR_BATCH, ProtoWriter().msg(13) { int(1, 0) })   // unrestricted
                SENSOR_NIGHT -> sendNight()
                else -> LogBus.log("aap: sensor $type requested (not provided)")
            }
        }
        fun sendNight() { if (encrypted) send(CH_SENSOR, SENSOR_BATCH, ProtoWriter().msg(10) { bool(1, night) }) }

        fun input(build: ProtoWriter.() -> Unit) {
            if (!encrypted || !alive) return
            val m = ProtoWriter().int(1, System.currentTimeMillis() * 1000).apply(build)
            if (LogBus.enabled && inputsLogged++ < 20) LogBus.log("aap: input report ${m.toByteArray().joinToString(" ") { "%02x".format(it) }}")
            send(CH_INPUT, INPUT_REPORT, m)
        }

        // ---- send ----------------------------------------------------------------------------------

        /** Pings every 5 s; a phone silent for 15 s (it answers pings) is hung: close, and reconnect. */
        private fun pingLoop() {
            while (alive) {
                Thread.sleep(PING_MS)
                if (!alive) return
                if (System.currentTimeMillis() - lastRx > SILENT_MS) {
                    LogBus.log("aap: nothing from Android Auto for ${SILENT_MS / 1000} s — dropping the session")
                    close(); return
                }
                sendPlain(CH_CONTROL, PING_REQUEST, ProtoWriter().int(1, System.nanoTime() / 1000).toByteArray())
            }
        }

        private fun writeLoop() {
            try {
                while (alive) {
                    if (closing && outQ.isEmpty()) return   // goodbye sent
                    val m = outQ.poll(if (closing) 20L else 500L, TimeUnit.MILLISECONDS) ?: continue
                    if (m.plain) writePlain(m) else writeEncrypted(m)
                }
            } catch (e: Exception) {
                if (alive) LogBus.log("aap: send failed: $e — closing the session")
                close()
            }
        }

        private fun sendPlain(ch: Int, id: Int, body: ByteArray) { if (alive) outQ.add(Out(ch, id, body, false, true)) }
        private fun send(ch: Int, id: Int, body: ProtoWriter, control: Boolean = false) = sendRaw(ch, id, body.toByteArray(), control)
        private fun sendRaw(ch: Int, id: Int, body: ByteArray, control: Boolean = false) { if (alive) outQ.add(Out(ch, id, body, control, false)) }

        private fun writePlain(m: Out) = AapFrame.write(out, AapFrame.Frame(m.ch, AapFrame.BULK, AapFrame.msg(m.id, m.body)))

        /** Encrypted message, split into frames of at most 16 KiB plaintext, each chunk sealed on its own. */
        private fun writeEncrypted(m: Out) {
            val t = tls ?: return
            val plain = AapFrame.msg(m.id, m.body)
            val base = AapFrame.ENCRYPTED or (if (m.control) AapFrame.CONTROL else 0)
            if (plain.size <= AapFrame.MAX_PAYLOAD) {
                AapFrame.write(out, AapFrame.Frame(m.ch, base or AapFrame.BULK, t.wrap(plain)))
                return
            }
            var off = 0
            while (off < plain.size) {
                val n = minOf(AapFrame.MAX_PAYLOAD, plain.size - off)
                val type = when { off == 0 -> AapFrame.FIRST; off + n == plain.size -> AapFrame.LAST; else -> AapFrame.MIDDLE }
                AapFrame.write(out, AapFrame.Frame(m.ch, base or type, t.wrap(plain, off, n), plain.size))
                off += n
            }
        }
    }

    /** A thread running posted tasks in order (bounded: [post] returns false instead of blocking the reader). */
    private class Worker(name: String, capacity: Int) {
        private val q = ArrayBlockingQueue<() -> Unit>(capacity)
        @Volatile private var on = true
        private val t = thread(name = name, isDaemon = true) {
            while (on) {
                val task = try { q.poll(500, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) { null } ?: continue
                try { task() } catch (e: Exception) { LogBus.log("aap: $name task failed: $e") }
            }
        }
        fun post(task: () -> Unit): Boolean = on && q.offer(task)
        fun stop() { on = false; q.clear(); t.interrupt(); t.join(500) }
    }
}

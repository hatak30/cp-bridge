package dev.hatak.carplayprobe

import java.util.ArrayDeque
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Drives the iAP2 link and (optionally) the device-side control-session sequence.
 *
 * The car is the accessory: it sends the detect, then the link SYN. We play the
 * Apple device: answer SYN with SYN+ACK, acknowledge the car's packets, and — in
 * [Mode.DRIVE] — walk identification, authentication and a Wi-Fi-info request,
 * decoding and logging everything the car sends along the way.
 *
 * Sending is stop-and-wait: one unacknowledged data packet at a time, retransmitted
 * on a timer until the car acks it, so a single lost packet does not stall the run.
 */
class Iap2LinkEngine(
    private val mode: Mode,
    private val send: (ByteArray, String) -> Unit,
    private val log: (String) -> Unit,
    private val logLines: (List<String>) -> Unit,
    // Fired once the car hands over its Wi-Fi AP creds (0x5703): (ssid, passphrase, security, channel).
    private val onWifiConfig: ((String, String, Int, Int) -> Unit)? = null,
    // Cold-car handshake: answer the car's SYN with a single 0xC0 SYN+ACK (spec device
    // behavior) instead of our own 0x80 SYN + a separate bare ACK. A cold head unit
    // renegotiates with its own 0xC0 and loops when it only gets the split; this gives it
    // the SYN+ACK it waits for. Warm cars accept either. Defaults ON: the only
    // end-to-end success (run 201253) used it; every synAck=false run looped forever
    // (car replies to our stray 0x80 SYN with its own 0xC0 and never advances to IDPS).
    private val synAckHandshake: Boolean = true,
    // After auth, declare wireless CarPlay + ask for the car's Wi-Fi creds. Only wanted on the
    // Bluetooth bootstrap; the iAP2-over-Wi-Fi link (CpEngineSession.onCarIap) already runs on those creds.
    private val requestWifiAfterAuth: Boolean = true,
    // Fired once (right after AuthenticationSucceeded) when the link is up and authenticated. The Wi-Fi
    // engine uses this to tell the native CarPlay engine it may now open the screen/audio streams.
    private val onReady: (() -> Unit)? = null,
    // The car started (request = the attributes it wants) or stopped (null) now-playing updates.
    private val onNowPlaying: ((Iap2Control.NowPlayingRequest?) -> Unit)? = null,
    // Any other control message from the car once the link is authenticated (power, calls, location, …).
    private val onCarMessage: ((Iap2Control.Message) -> Unit)? = null,
    // The phone's name and language, sent after auth on the Bluetooth bootstrap (before the Wi-Fi request).
    private val deviceNameAndLanguage: Pair<String, String>? = null,
) {
    enum class Mode { PASSIVE, DRIVE }

    private companion object {
        const val CONTROL_SESSION = 1
        const val OUR_ISN = 0
        const val RETRANSMIT_MS = 1000L
        const val MAX_RETRANSMIT = 15
        // A 20-byte placeholder challenge; the accessory signs it with its MFi chip
        // and we accept whatever comes back without verifying it.
        val CHALLENGE = ByteArray(20) { (it + 1).toByte() }
    }

    private val parser = Iap2Stream()
    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor()

    // Link state. Guarded by `lock` because the retransmit timer and the read loop
    // both touch it.
    private val lock = Any()
    private var ourSynSent = false
    private var established = false
    private var sendSeq = 0          // seq for the next packet we originate
    private var lastSentSeq = OUR_ISN // seq carried on our SYN/data; reused by pure ACKs
    private var ackNum = 0           // latest car seq we will acknowledge
    private var carParams: ByteArray = ByteArray(0)

    private var outstanding: ByteArray? = null
    private var outstandingSeq = 0
    private var outstandingLabel = ""
    private var retransmits = 0
    private var retransmitTask: ScheduledFuture<*>? = null

    // Control messages waiting for their turn (stop-and-wait: one in flight).
    private class Pending(val session: Int, val payload: ByteArray, val label: String)
    private val sendQueue = ArrayDeque<Pending>()

    // Handshake style in use (starts from synAckHandshake). The car sometimes rejects one style and
    // just re-sends its SYN every second (seen over BT on a cold car AND over Wi-Fi, 143938); we
    // switch styles every 2 re-SYNs and restart IDPS so whichever the car wants gets through.
    private var useSynAck = synAckHandshake
    private var reSyns = 0

    // Driver progress, so each step fires once.
    private var startedIdps = false
    private var acceptedId = false
    private var requestedCert = false
    private var sentChallenge = false
    private var authDone = false
    private var requestedWifi = false

    /** Message ids the car declared it accepts from the phone (its IdentificationInformation, param 7). */
    @Volatile var carAccepts: Set<Int> = emptySet()
        private set

    fun onReceived(data: ByteArray, length: Int) {
        val items = parser.parse(data, length)
        if (items.isEmpty()) return
        val notes = items.mapNotNull { it.note }
        if (notes.isNotEmpty()) logLines(notes)
        for (item in items) item.packet?.let { handlePacket(it) }
    }

    fun stop() {
        synchronized(lock) {
            retransmitTask?.cancel(false)
            retransmitTask = null
        }
        scheduler.shutdownNow()
    }

    private fun handlePacket(p: Iap2Stream.Packet) {
        if (p.isRst) {
            log("iAP2 link: car sent RST — link reset by car")
            synchronized(lock) { clearOutstanding() }
            return
        }

        // Did this packet acknowledge our outstanding data packet?
        synchronized(lock) {
            if (p.isAck && outstanding != null && p.ack == outstandingSeq) {
                log("iAP2 link: car ACKed our seq=$outstandingSeq ($outstandingLabel)")
                clearOutstanding()
                pumpQueueLocked()
            }
        }

        if (p.isSyn) {
            onSyn(p)
        } else if (p.hasPayload) {
            onData(p)
        }

        // The link is up once the car acknowledges our SYN. iAP2 is symmetric: the
        // car (accessory) sends its SYN, we send ours plus a separate bare ACK, and
        // each side transitions when it receives an ACK. We must NOT combine SYN and
        // ACK into one 0xC0 packet — the car routes that through its SYN handler and
        // never registers an ACK of its SYN, so it re-SYNs forever.
        if (!established && ourSynSent && p.isAck) {
            synchronized(lock) {
                established = true
                sendSeq = (OUR_ISN + 1) and 0xff
            }
            log("iAP2 link: established")
            if (mode == Mode.DRIVE) startIdps()
        }
    }

    private fun onSyn(p: Iap2Stream.Packet) {
        var drive = false
        synchronized(lock) {
            ackNum = p.seq
            if (ourSynSent) {
                reSyns++
                if (reSyns % 2 == 0) {
                    // Still re-SYNing: the car isn't taking this handshake style. Switch, reset the
                    // link/driver state and drive IDPS again from scratch.
                    useSynAck = !useSynAck
                    clearOutstanding(); sendQueue.clear()
                    startedIdps = false; acceptedId = false; requestedCert = false
                    sentChallenge = false; authDone = false; requestedWifi = false
                    if (useSynAck) sendSynAckLocked() else { sendOurSynLocked(); sendBareAckLocked() }
                    established = true
                    sendSeq = (OUR_ISN + 1) and 0xff
                    log("iAP2 link: car re-sent its SYN $reSyns times — switching to " +
                        (if (useSynAck) "0xC0 SYN+ACK" else "split SYN + bare ACK") + " and restarting IDPS")
                    if (mode == Mode.DRIVE) startIdps()   // lock is reentrant
                } else if (useSynAck) {
                    // Re-send our SYN+ACK so the car gets the response it waits for — keeping our
                    // current seq for later pure ACKs: resetting it to 0 here (StartIDPS seq 1 was
                    // already out) made the next pure ACK carry seq 0, after which the car ignored
                    // our seq 2 (IdentificationAccepted) for good and dropped the session (164111).
                    val keep = lastSentSeq
                    sendSynAckLocked()
                    lastSentSeq = keep
                } else {
                    // Re-acknowledge with our CURRENT sequence, not the ISN: once we've
                    // sent StartIDPS (seq 1), an ACK with the old seq=0 looks like a stale
                    // SYN-era duplicate and the cold car discards it.
                    sendCurrentAckLocked()
                }
                return
            }
            carParams = p.payload.copyOf()
            if (synAckHandshake) {
                // Spec device behavior: one 0xC0 SYN+ACK (SYN params + ACK of car SYN).
                sendSynAckLocked()
            } else {
                // Our own device SYN (0x80) carrying parameters, then a separate bare ACK.
                sendOurSynLocked()
                sendBareAckLocked()
            }
            ourSynSent = true
            // The car goes NORMAL on our bare ACK and then waits silently for us to
            // drive — this firmware does not send its own ACK until we send data. So
            // we consider the link established as soon as we have answered its SYN,
            // and start IDPS proactively. Retransmit covers a lost StartIDPS.
            established = true
            sendSeq = (OUR_ISN + 1) and 0xff
            drive = mode == Mode.DRIVE
        }
        log("iAP2 link: established (answered car SYN)")
        if (drive) startIdps()
    }

    private fun sendOurSynLocked() {
        // Echo the car's negotiable parameters as our own proposal (same session set).
        lastSentSeq = OUR_ISN
        val packet = Iap2Stream.buildPacket(Iap2Stream.CTRL_SYN, OUR_ISN, ackNum, 0, carParams)
        send(packet, "our SYN seq=$OUR_ISN ack=$ackNum")
    }

    private fun sendBareAckLocked() {
        val packet = Iap2Stream.buildPacket(Iap2Stream.CTRL_ACK, OUR_ISN, ackNum, 0, ByteArray(0))
        send(packet, "bare ACK of car SYN seq=$OUR_ISN ack=$ackNum")
    }

    /** ACK carrying our current sequence (for re-SYN/0xC0 after data has started). */
    private fun sendCurrentAckLocked() {
        val packet = Iap2Stream.buildPacket(Iap2Stream.CTRL_ACK, lastSentSeq, ackNum, 0, ByteArray(0))
        send(packet, "ACK seq=$lastSentSeq ack=$ackNum (current-seq, answers car re-SYN/SYN+ACK)")
    }

    /** Single 0xC0 SYN+ACK (SYN with echoed params + ACK of the car's SYN). */
    private fun sendSynAckLocked() {
        lastSentSeq = OUR_ISN
        val packet = Iap2Stream.buildPacket(
            Iap2Stream.CTRL_SYN or Iap2Stream.CTRL_ACK, OUR_ISN, ackNum, 0, carParams)
        send(packet, "SYN+ACK (0xC0) seq=$OUR_ISN ack=$ackNum")
    }

    private fun onData(p: Iap2Stream.Packet) {
        synchronized(lock) { ackNum = p.seq }
        // Acknowledge the data packet promptly with a pure ACK.
        sendPureAck()

        if (p.session == CONTROL_SESSION) {
            val msg = Iap2Control.parse(p.payload)
            if (msg != null) {
                logLines(Iap2Control.describe(msg))
                if (mode == Mode.DRIVE) onControlMessage(msg)
            } else {
                log("  session=${p.session} payload (${p.payload.size} B), not a control message")
            }
        } else {
            val hex = p.payload.joinToString(" ") { "%02x".format(it.toInt() and 0xff) }
            log("  session=${p.session} payload (${p.payload.size} B): $hex")
        }
    }

    private fun onControlMessage(msg: Iap2Control.Message) {
        when (msg.id) {
            Iap2Control.IDENTIFICATION_INFORMATION -> {
                msg.params.firstOrNull { it.id == 7 }?.data?.let { d ->
                    carAccepts = (0 until d.size / 2).map { ((d[2 * it].toInt() and 0xff) shl 8) or (d[2 * it + 1].toInt() and 0xff) }.toSet()
                }
                if (!acceptedId) {
                    acceptedId = true
                    log("iAP2 driver: identification received, accepting")
                    sendControl(Iap2Control.IDENTIFICATION_ACCEPTED, label = "IdentificationAccepted")
                    requestCert()
                }
            }
            Iap2Control.IDENTIFICATION_REJECTED ->
                log("iAP2 driver: car REJECTED our identification")
            Iap2Control.AUTH_CERTIFICATE -> {
                if (!sentChallenge) {
                    sentChallenge = true
                    log("iAP2 driver: got accessory certificate, sending challenge")
                    sendControl(
                        Iap2Control.REQUEST_AUTH_CHALLENGE_RESPONSE,
                        listOf(Iap2Control.Param(0, CHALLENGE)),
                        "RequestAuthenticationChallengeResponse"
                    )
                }
            }
            Iap2Control.AUTH_CHALLENGE_RESPONSE -> {
                if (!authDone) {
                    authDone = true
                    log("iAP2 driver: challenge answered, declaring auth success")
                    sendControl(Iap2Control.AUTH_SUCCEEDED, label = "AuthenticationSucceeded")
                    if (requestWifiAfterAuth) requestWifi()
                    else runCatching { onReady?.invoke() }.onFailure { log("iAP2 onReady hook failed: ${it.message}") }
                }
            }
            Iap2Control.AUTH_FAILED ->
                log("iAP2 driver: car reports AuthenticationFailed")
            Iap2Control.ACCESSORY_WIFI_CONFIG, Iap2Control.WIFI_INFORMATION ->
                extractWifi(msg)
            Iap2Control.START_NOW_PLAYING_UPDATES -> {
                val req = Iap2Control.parseNowPlayingRequest(msg)
                log("iAP2 driver: car wants now playing (item ${req.item.sorted()}, playback ${req.playback.sorted()})")
                runCatching { onNowPlaying?.invoke(req) }.onFailure { log("iAP2 now-playing hook failed: ${it.message}") }
            }
            Iap2Control.STOP_NOW_PLAYING_UPDATES -> {
                log("iAP2 driver: car stopped now playing")
                runCatching { onNowPlaying?.invoke(null) }.onFailure { log("iAP2 now-playing hook failed: ${it.message}") }
            }
            else -> if (authDone) runCatching { onCarMessage?.invoke(msg) }.onFailure { log("iAP2 car-message hook failed: ${it.message}") }
        }
    }

    /**
     * Send a NowPlayingUpdate (built by [Iap2Control.nowPlayingUpdate]). One still waiting for its turn is
     * replaced, so a burst of track changes never queues stale updates behind the car's acks.
     */
    fun sendNowPlaying(body: ByteArray) = sendUpdate(body)

    /**
     * Send a control message we built (an update for the car). A still-queued one of the same message id
     * is replaced: only the newest state matters, and the link carries one unacked packet at a time.
     */
    fun sendUpdate(body: ByteArray) {
        val id = Iap2Control.parse(body)?.id ?: return
        val label = "%s (0x%04x)".format(Iap2Control.name(id), id)
        synchronized(lock) {
            sendQueue.removeAll { it.label == label }
            sendQueue.addLast(Pending(CONTROL_SESSION, body, label))
            pumpQueueLocked()
        }
    }

    private fun extractWifi(msg: Iap2Control.Message) {
        val out = ArrayList<String>()
        out.add("================ CarPlay Wi-Fi configuration (0x%04x) ================".format(msg.id))
        var ssid = ""; var pass = ""; var sec = 0; var chan = 0
        for (p in msg.params) {
            val hex = p.data.joinToString(" ") { "%02x".format(it.toInt() and 0xff) }
            when (p.id) {
                Iap2Control.WIFI_PARAM_SSID -> { ssid = asText(p.data); out.add("  SSID = \"$ssid\"  (hex: $hex)") }
                Iap2Control.WIFI_PARAM_PASSPHRASE -> { pass = asText(p.data); out.add("  PASSPHRASE = \"$pass\"  (hex: $hex)") }
                Iap2Control.WIFI_PARAM_SECURITY -> { sec = if (p.data.isNotEmpty()) p.data[0].toInt() and 0xff else 0; out.add("  security-type = $sec  (hex: $hex)") }
                Iap2Control.WIFI_PARAM_CHANNEL -> { chan = if (p.data.isNotEmpty()) p.data[0].toInt() and 0xff else 0; out.add("  channel = $chan  (hex: $hex)") }
                else ->
                    out.add("  param 0x%04x = \"%s\"  (hex: %s)".format(p.id, asText(p.data), hex))
            }
        }
        out.add("=====================================================================")
        logLines(out)
        // Hand the creds to the Phase 4 wireless bring-up (join the car's AP + start the receiver).
        if (ssid.isNotEmpty()) {
            try { onWifiConfig?.invoke(ssid, pass, sec, chan) }
            catch (e: Exception) { log("onWifiConfig hook failed: ${e.message}") }
        }
    }

    /** NUL-terminated UTF-8 string from a parameter value, printable chars only. */
    private fun asText(data: ByteArray): String =
        String(data, Charsets.UTF_8).trimEnd('\u0000').filter { it.code in 0x20..0x7e }

    private fun startIdps() {
        if (startedIdps) return
        startedIdps = true
        log("iAP2 driver: starting IDPS")
        sendControl(Iap2Control.START_IDPS, label = "StartIDPS")
    }

    private fun requestCert() {
        if (requestedCert) return
        requestedCert = true
        log("iAP2 driver: requesting accessory certificate")
        sendControl(Iap2Control.REQUEST_AUTH_CERTIFICATE, label = "RequestAuthenticationCertificate")
    }

    private fun requestWifi() {
        if (requestedWifi) return
        requestedWifi = true
        // Introduce the phone first, as an iPhone does, but only with messages the car lists as accepted
        // (identification param 7). A 2023 MINI (Entry Evo) acked 0x5702 and never answered it without
        // DeviceInformation/Language, while a Raspberry Pi phone sending them got 0x5703 (user report 2026-11-26).
        deviceNameAndLanguage?.let { (name, lang) ->
            if (Iap2Car.DEVICE_INFORMATION_UPDATE in carAccepts)
                sendData(CONTROL_SESSION, Iap2Car.deviceName(name), "DeviceInformationUpdate '$name' (0x4e09)")
            if (Iap2Car.DEVICE_LANGUAGE_UPDATE in carAccepts)
                sendData(CONTROL_SESSION, Iap2Car.deviceLanguage(lang), "DeviceLanguageUpdate '$lang' (0x4e0a)")
        }
        // Declare wireless CarPlay available — the BMW i8 needs this before it hands over Wi-Fi. The MINI
        // doesn't list it, so it's skipped there (an empty list = identification without param 7: send it).
        if (carAccepts.isEmpty() || Iap2Control.WIRELESS_CARPLAY_UPDATE in carAccepts) {
            log("iAP2 driver: declaring wireless CarPlay available (0x4E0D)")
            sendControl(
                Iap2Control.WIRELESS_CARPLAY_UPDATE,
                listOf(Iap2Control.Param(0, byteArrayOf(Iap2Control.WIRELESS_CARPLAY_STATUS_AVAILABLE.toByte()))),
                "WirelessCarPlayUpdate(AVAILABLE)"
            )
        } else log("iAP2 driver: car doesn't accept WirelessCarPlayUpdate (0x4E0D) — not sending it")
        log("iAP2 driver: requesting accessory Wi-Fi configuration (0x5702)")
        sendControl(Iap2Control.REQUEST_ACCESSORY_WIFI_CONFIG, label = "RequestAccessoryWiFiConfigurationInformation")
    }

    /** Queue a control message as a data packet on the control session. */
    private fun sendControl(msgId: Int, params: List<Iap2Control.Param> = emptyList(), label: String) {
        val body = Iap2Control.build(msgId, params)
        sendData(CONTROL_SESSION, body, "$label (0x%04x)".format(msgId))
    }

    /** Enqueue a data packet; stop-and-wait keeps one unacked at a time. */
    private fun sendData(session: Int, payload: ByteArray, label: String) {
        synchronized(lock) {
            sendQueue.addLast(Pending(session, payload, label))
            pumpQueueLocked()
        }
    }

    /** Send the next queued packet if nothing is currently outstanding. */
    private fun pumpQueueLocked() {
        if (outstanding != null) return
        val next = sendQueue.pollFirst() ?: return
        val seq = sendSeq
        val packet = Iap2Stream.buildPacket(Iap2Stream.CTRL_ACK, seq, ackNum, next.session, next.payload)
        outstanding = packet
        outstandingSeq = seq
        outstandingLabel = next.label
        lastSentSeq = seq
        retransmits = 0
        sendSeq = (sendSeq + 1) and 0xff
        send(packet, "data seq=$seq ack=$ackNum session=${next.session}: ${next.label}")
        scheduleRetransmitLocked()
    }

    private fun sendPureAck() {
        val packet: ByteArray
        val seq: Int
        synchronized(lock) {
            // Pure ACKs reuse the last sequence number we actually sent, so they
            // never collide with the seq of the next data packet.
            seq = lastSentSeq
            packet = Iap2Stream.buildPacket(Iap2Stream.CTRL_ACK, seq, ackNum, 0, ByteArray(0))
        }
        send(packet, "pure ACK seq=$seq ack=$ackNum")
    }

    private fun scheduleRetransmitLocked() {
        retransmitTask?.cancel(false)
        retransmitTask = scheduler.schedule({ retransmit() }, RETRANSMIT_MS, TimeUnit.MILLISECONDS)
    }

    private fun retransmit() {
        synchronized(lock) {
            val pkt = outstanding ?: return
            if (retransmits >= MAX_RETRANSMIT) {
                log("iAP2 link: '$outstandingLabel' unacked after $retransmits retransmits, giving up")
                clearOutstanding()
                pumpQueueLocked()
                return
            }
            retransmits++
            send(pkt, "retransmit #$retransmits seq=$outstandingSeq: $outstandingLabel")
            scheduleRetransmitLocked()
        }
    }

    private fun clearOutstanding() {
        outstanding = null
        outstandingLabel = ""
        retransmits = 0
        retransmitTask?.cancel(false)
        retransmitTask = null
    }
}

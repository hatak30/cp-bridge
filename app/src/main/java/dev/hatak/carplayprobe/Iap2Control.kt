package dev.hatak.carplayprobe

/**
 * iAP2 control-session message codec. Control messages are carried in the
 * payload of a link packet on the control session and use the framing:
 *
 *   40 40                      start-of-message marker
 *   LL LL                      total message length (big-endian, incl. marker)
 *   II II                      message id (big-endian)
 *   [ PP PP GG GG <value...> ]* parameters: 16-bit length (incl. these 4 bytes),
 *                              16-bit parameter id, then value
 */
object Iap2Control {

    // Message ids. Link/IDPS/auth values are well established; the CarPlay/Wi-Fi
    // ones are best-effort and get confirmed from the car's IdentificationInformation.
    const val START_IDPS = 0x1D00
    const val IDENTIFICATION_INFORMATION = 0x1D01
    const val IDENTIFICATION_ACCEPTED = 0x1D02
    const val IDENTIFICATION_REJECTED = 0x1D03
    const val CANCEL_IDENTIFICATION = 0x1D05
    const val IDENTIFICATION_INFORMATION_UPDATE = 0x1D04

    const val REQUEST_AUTH_CERTIFICATE = 0xAA00
    const val AUTH_CERTIFICATE = 0xAA01
    const val REQUEST_AUTH_CHALLENGE_RESPONSE = 0xAA02
    const val AUTH_CHALLENGE_RESPONSE = 0xAA03
    const val AUTH_FAILED = 0xAA04
    const val AUTH_SUCCEEDED = 0xAA05

    const val START_EA_SESSION = 0xEA00
    const val STOP_EA_SESSION = 0xEA01

    const val REQUEST_WIFI_INFORMATION = 0x5700
    const val WIFI_INFORMATION = 0x5701
    const val REQUEST_ACCESSORY_WIFI_CONFIG = 0x5702
    const val ACCESSORY_WIFI_CONFIG = 0x5703

    // CarPlay capability messages the device (us) sends so the car treats us as a
    // wireless-CarPlay-capable phone and proceeds to Wi-Fi provisioning.
    const val WIRELESS_CARPLAY_UPDATE = 0x4E0D
    const val DEVICE_TRANSPORT_IDENTIFIER_NOTIFICATION = 0x4E0E

    // Now playing (the car sends Start/Stop and lists the attributes it wants; we answer with updates).
    const val START_NOW_PLAYING_UPDATES = 0x5000
    const val NOW_PLAYING_UPDATE = 0x5001
    const val STOP_NOW_PLAYING_UPDATES = 0x5002
    const val WIRELESS_CARPLAY_STATUS_AVAILABLE = 1

    // Parameter ids inside AccessoryWiFiConfigurationInformation (0x5703).
    const val WIFI_PARAM_SSID = 1
    const val WIFI_PARAM_PASSPHRASE = 2
    const val WIFI_PARAM_SECURITY = 3
    const val WIFI_PARAM_CHANNEL = 4

    private val NAMES = mapOf(
        START_IDPS to "StartIDPS",
        IDENTIFICATION_INFORMATION to "IdentificationInformation",
        IDENTIFICATION_ACCEPTED to "IdentificationAccepted",
        IDENTIFICATION_REJECTED to "IdentificationRejected",
        IDENTIFICATION_INFORMATION_UPDATE to "IdentificationInformationUpdate",
        CANCEL_IDENTIFICATION to "CancelIdentification",
        REQUEST_AUTH_CERTIFICATE to "RequestAuthenticationCertificate",
        AUTH_CERTIFICATE to "AuthenticationCertificate",
        REQUEST_AUTH_CHALLENGE_RESPONSE to "RequestAuthenticationChallengeResponse",
        AUTH_CHALLENGE_RESPONSE to "AuthenticationChallengeResponse",
        AUTH_FAILED to "AuthenticationFailed",
        AUTH_SUCCEEDED to "AuthenticationSucceeded",
        START_EA_SESSION to "StartExternalAccessoryProtocolSession",
        STOP_EA_SESSION to "StopExternalAccessoryProtocolSession",
        REQUEST_WIFI_INFORMATION to "RequestWiFiInformation",
        WIFI_INFORMATION to "WiFiInformation",
        REQUEST_ACCESSORY_WIFI_CONFIG to "RequestAccessoryWiFiConfigurationInformation",
        ACCESSORY_WIFI_CONFIG to "AccessoryWiFiConfigurationInformation",
        WIRELESS_CARPLAY_UPDATE to "WirelessCarPlayUpdate",
        DEVICE_TRANSPORT_IDENTIFIER_NOTIFICATION to "DeviceTransportIdentifierNotification",
        START_NOW_PLAYING_UPDATES to "StartNowPlayingUpdates",
        NOW_PLAYING_UPDATE to "NowPlayingUpdate",
        STOP_NOW_PLAYING_UPDATES to "StopNowPlayingUpdates",
    )

    fun name(id: Int): String = NAMES[id] ?: Iap2Car.NAMES[id] ?: "Unknown"

    class Param(val id: Int, val data: ByteArray)

    class Message(val id: Int, val params: List<Param>)

    /** Encode a control message from its id and parameters. */
    fun build(msgId: Int, params: List<Param> = emptyList()): ByteArray {
        val body = encodeParams(params)
        val total = 6 + body.size
        return byteArrayOf(0x40, 0x40, ((total shr 8) and 0xff).toByte(), (total and 0xff).toByte(),
            ((msgId shr 8) and 0xff).toByte(), (msgId and 0xff).toByte()) + body
    }

    /** Parameters as they sit in a message body (also the value of a group parameter). */
    fun encodeParams(params: List<Param>): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        for (p in params) {
            val plen = 4 + p.data.size
            out.write((plen shr 8) and 0xff); out.write(plen and 0xff)
            out.write((p.id shr 8) and 0xff); out.write(p.id and 0xff)
            out.write(p.data)
        }
        return out.toByteArray()
    }

    /** Parse a control message out of a link-packet payload, or null if not one. */
    fun parse(payload: ByteArray): Message? {
        if (payload.size < 6) return null
        if ((payload[0].toInt() and 0xff) != 0x40 || (payload[1].toInt() and 0xff) != 0x40) return null
        val total = ((payload[2].toInt() and 0xff) shl 8) or (payload[3].toInt() and 0xff)
        val id = ((payload[4].toInt() and 0xff) shl 8) or (payload[5].toInt() and 0xff)
        return Message(id, params(payload, 6, minOf(total, payload.size)))
    }

    /** The parameters in [buf] between [from] and [end] (a message body, or a group parameter's value). */
    fun params(buf: ByteArray, from: Int = 0, end: Int = buf.size): List<Param> {
        val params = ArrayList<Param>()
        var i = from
        while (i + 4 <= end) {
            val plen = ((buf[i].toInt() and 0xff) shl 8) or (buf[i + 1].toInt() and 0xff)
            val pid = ((buf[i + 2].toInt() and 0xff) shl 8) or (buf[i + 3].toInt() and 0xff)
            if (plen < 4 || i + plen > end) break
            params.add(Param(pid, buf.copyOfRange(i + 4, i + plen)))
            i += plen
        }
        return params
    }

    /** Multi-line human-readable dump of a parsed message. */
    fun describe(msg: Message): List<String> {
        // The car's manufacturer (param 0x0002, e.g. "BMWi") — the box wireless CarPlay lib needs it for its
        // BMW media SETUP (sys.shark.oem.car.manufacturer -> audioLatencyMs 1000). See CarInfo.
        if (msg.id == IDENTIFICATION_INFORMATION) msg.params.firstOrNull { it.id == 0x0002 }?.let {
            CarInfo.setManufacturer(String(it.data).trimEnd('\u0000'))
        }
        val lines = ArrayList<String>()
        lines.add("  control msg 0x%04x %s, %d param(s)".format(msg.id, name(msg.id), msg.params.size))
        for (p in msg.params) {
            val hex = p.data.joinToString(" ") { "%02x".format(it.toInt() and 0xff) }
            val ascii = p.data.map { val b = it.toInt() and 0xff; if (b in 0x20..0x7e) b.toChar() else '.' }.joinToString("")
            lines.add("    param 0x%04x len=%d  %s  |%s|".format(p.id, p.data.size, hex, ascii))
        }
        return lines
    }

    // ---- Now playing ---------------------------------------------------------------------------------
    // StartNowPlayingUpdates: param 0 lists the media-item attributes the car wants, param 1 the playback
    // attributes, each as an empty parameter whose id is the attribute. NowPlayingUpdate answers with param 0
    // and param 1 as groups of those attributes. Ids and encodings as the box's device side sends them
    // (libiap2CPP sharkRequestNowPlayingUpdate); the BMW asks for these (car log 2026-10-29).
    const val NP_ITEM_ID = 0          // uint64 persistent id
    const val NP_ITEM_TITLE = 1       // UTF-8, NUL-terminated
    const val NP_ITEM_DURATION = 4    // uint32 ms
    const val NP_ITEM_ALBUM = 6
    const val NP_ITEM_ARTIST = 12
    const val NP_PLAY_STATUS = 0      // uint8: 0 stopped, 1 playing, 2 paused
    const val NP_PLAY_ELAPSED = 1     // uint32 ms
    const val NP_PLAY_APP_NAME = 7
    const val NP_PLAY_APP_BUNDLE_ID = 16

    const val NP_STOPPED = 0
    const val NP_PLAYING = 1
    const val NP_PAUSED = 2

    /** The attributes the car asked for in StartNowPlayingUpdates. */
    class NowPlayingRequest(val item: Set<Int>, val playback: Set<Int>)

    fun parseNowPlayingRequest(msg: Message): NowPlayingRequest {
        fun ids(group: Int) = msg.params.firstOrNull { it.id == group }?.let { g -> params(g.data).map { it.id }.toSet() } ?: emptySet()
        return NowPlayingRequest(ids(0), ids(1))
    }

    /** What the phone is playing, as the car is told about it. Null fields are left out. */
    data class Track(
        val title: String?, val artist: String?, val album: String?, val durationMs: Long?,
        val status: Int, val elapsedMs: Long, val appName: String?, val appPackage: String?,
    )

    /** A NowPlayingUpdate carrying only what [req] asked for. [t] null = nothing playing. */
    fun nowPlayingUpdate(req: NowPlayingRequest, t: Track?): ByteArray {
        val item = ArrayList<Param>()
        val play = ArrayList<Param>()
        fun str(v: String) = v.toByteArray(Charsets.UTF_8) + byteArrayOf(0)
        fun u32(v: Long): ByteArray { val x = v.coerceIn(0, 0xFFFFFFFFL); return ByteArray(4) { ((x shr (24 - 8 * it)) and 0xff).toByte() } }
        fun addItem(id: Int, v: ByteArray?) { if (v != null && id in req.item) item.add(Param(id, v)) }
        fun addPlay(id: Int, v: ByteArray?) { if (v != null && id in req.playback) play.add(Param(id, v)) }
        if (t != null) {
            // A stable id per track, so the car can tell a new track from an update of the same one.
            val key = "${t.title}\u0000${t.artist}\u0000${t.album}".hashCode().toLong() and 0xFFFFFFFFL
            addItem(NP_ITEM_ID, ByteArray(8) { if (it < 4) 0 else ((key shr (24 - 8 * (it - 4))) and 0xff).toByte() })
            addItem(NP_ITEM_TITLE, str(t.title ?: ""))
            t.durationMs?.takeIf { it > 0 }?.let { addItem(NP_ITEM_DURATION, u32(it)) }
            t.album?.let { addItem(NP_ITEM_ALBUM, str(it)) }
            t.artist?.let { addItem(NP_ITEM_ARTIST, str(it)) }
        } else {
            addItem(NP_ITEM_TITLE, str(""))
        }
        addPlay(NP_PLAY_STATUS, byteArrayOf((t?.status ?: NP_STOPPED).toByte()))
        addPlay(NP_PLAY_ELAPSED, u32(t?.elapsedMs ?: 0))
        t?.appName?.let { addPlay(NP_PLAY_APP_NAME, str(it)) }
        t?.appPackage?.let { addPlay(NP_PLAY_APP_BUNDLE_ID, str(it)) }
        return build(NOW_PLAYING_UPDATE, listOf(Param(0, encodeParams(item)), Param(1, encodeParams(play))))
    }
}

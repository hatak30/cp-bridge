package dev.hatak.carplayprobe

/**
 * Byte-level iAP2 link framing: resync to `ff 5a`, validate the two checksums,
 * and surface decoded link packets. It also keeps the detect-sequence scanner.
 * It holds no protocol state beyond the receive buffer; the handshake, acking
 * and the control-session driver live in [Iap2LinkEngine].
 */
class Iap2Stream {

    companion object {
        val DETECT = byteArrayOf(0xff.toByte(), 0x55, 0x02, 0x00, 0xee.toByte(), 0x10)
        const val LINK_HEADER = 9
        private const val MAX_BUFFER = 64 * 1024

        const val CTRL_SYN = 0x80
        const val CTRL_ACK = 0x40
        const val CTRL_EAK = 0x20
        const val CTRL_RST = 0x10
        const val CTRL_SLP = 0x08

        /**
         * Build an iAP2 link packet. [params] is the payload without its trailing
         * checksum byte; when non-empty a payload checksum byte is appended. The
         * 9-byte header is finished with a checksum so each sum is zero mod 256.
         */
        fun buildPacket(control: Int, seq: Int, ack: Int, session: Int, params: ByteArray): ByteArray {
            val payload = if (params.isEmpty()) {
                ByteArray(0)
            } else {
                var s = 0
                for (b in params) s += b.toInt() and 0xff
                params + byteArrayOf(((0x100 - (s and 0xff)) and 0xff).toByte())
            }
            val length = LINK_HEADER + payload.size
            val header = byteArrayOf(
                0xff.toByte(), 0x5a,
                ((length shr 8) and 0xff).toByte(), (length and 0xff).toByte(),
                (control and 0xff).toByte(), (seq and 0xff).toByte(),
                (ack and 0xff).toByte(), (session and 0xff).toByte()
            )
            var hs = 0
            for (b in header) hs += b.toInt() and 0xff
            return header + byteArrayOf(((0x100 - (hs and 0xff)) and 0xff).toByte()) + payload
        }

        fun flags(control: Int): String {
            val names = ArrayList<String>()
            if (control and CTRL_SYN != 0) names.add("SYN")
            if (control and CTRL_ACK != 0) names.add("ACK")
            if (control and CTRL_EAK != 0) names.add("EAK")
            if (control and CTRL_RST != 0) names.add("RST")
            if (control and CTRL_SLP != 0) names.add("SLP")
            return names.joinToString(" ")
        }
    }

    /** One decoded link packet. [payload] excludes the trailing payload checksum. */
    class Packet(
        val control: Int,
        val seq: Int,
        val ack: Int,
        val session: Int,
        val payload: ByteArray,
    ) {
        val isSyn get() = control and CTRL_SYN != 0
        val isAck get() = control and CTRL_ACK != 0
        val isRst get() = control and CTRL_RST != 0
        val hasPayload get() = payload.isNotEmpty()
        val describe: String
            get() = "len=${payload.size + LINK_HEADER + if (payload.isEmpty()) 0 else 1} " +
                "control=0x%02x [%s] seq=$seq ack=$ack session=$session".format(control, flags(control))
    }

    /** A parser output item: a valid [Packet], or a [note] about malformed bytes. */
    class Item(val packet: Packet?, val note: String?)

    private var detectState = 0
    private val buffer = ByteArray(MAX_BUFFER)
    private var size = 0

    fun countDetects(data: ByteArray, length: Int): Int {
        var found = 0
        for (i in 0 until length) {
            val b = data[i]
            detectState = when {
                b == DETECT[detectState] -> detectState + 1
                b == DETECT[0] -> 1
                else -> 0
            }
            if (detectState == DETECT.size) {
                found++
                detectState = 0
            }
        }
        return found
    }

    fun parse(data: ByteArray, length: Int): List<Item> {
        val out = ArrayList<Item>()
        if (size + length > MAX_BUFFER) {
            out.add(Item(null, "iAP2 link buffer overflow (${size + length} bytes), resetting"))
            size = 0
            if (length > MAX_BUFFER) return out
        }
        System.arraycopy(data, 0, buffer, size, length)
        size += length
        var pos = 0
        while (true) {
            val start = findStart(pos)
            if (start < 0) {
                pos = if (size > 0 && u(size - 1) == 0xff) size - 1 else size
                break
            }
            pos = start
            if (size - pos < LINK_HEADER) break
            val len = (u(pos + 2) shl 8) or u(pos + 3)
            val control = u(pos + 4)
            val seq = u(pos + 5)
            val ack = u(pos + 6)
            val session = u(pos + 7)
            val checksum = u(pos + 8)
            var sum = 0
            for (i in 0 until LINK_HEADER) sum += u(pos + i)
            val headerValid = (sum and 0xff) == 0
            val describe = "len=$len control=0x%02x [%s] seq=$seq ack=$ack session=$session hdrChecksum=0x%02x (%s)"
                .format(control, flags(control), checksum, if (headerValid) "valid" else "invalid")
            if (!headerValid || len < LINK_HEADER) {
                out.add(Item(null, "iAP2 link packet: $describe, resyncing"))
                pos += 2
                continue
            }
            if (len > MAX_BUFFER) {
                out.add(Item(null, "iAP2 link packet: $describe, too large, skipping header"))
                pos += 2
                continue
            }
            if (size - pos < len) break
            // Payload is everything after the header except the trailing checksum byte.
            val payloadLen = (len - LINK_HEADER - if (len > LINK_HEADER) 1 else 0).coerceAtLeast(0)
            val payload = ByteArray(payloadLen)
            for (i in 0 until payloadLen) payload[i] = buffer[pos + LINK_HEADER + i]
            out.add(Item(Packet(control, seq, ack, session, payload), "iAP2 link packet: $describe"))
            pos += len
        }
        if (pos > 0) {
            System.arraycopy(buffer, pos, buffer, 0, size - pos)
            size -= pos
        }
        return out
    }

    private fun findStart(from: Int): Int {
        var i = from
        while (i + 1 < size) {
            if (u(i) == 0xff && u(i + 1) == 0x5a) return i
            i++
        }
        return -1
    }

    private fun u(i: Int): Int = buffer[i].toInt() and 0xff
}

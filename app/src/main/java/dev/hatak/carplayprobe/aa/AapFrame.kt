package dev.hatak.carplayprobe.aa

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream

/**
 * AAP framing (docs/AAP_PROTOCOL.md §1). Every frame: channel id (1 byte), flags (1 byte), size, payload.
 *   flags bits 0-1 frame type: 0 middle, 1 first, 2 last, 3 bulk (= first + last, a whole message)
 *   flags bit 2   message type: 1 control (channel-level: open requests...), 0 specific (the channel's own)
 *   flags bit 3   encrypted (payload = TLS records)
 * size: 2 bytes BE frame payload length; a FIRST frame of a multi-frame message adds 4 bytes BE total length.
 * A message's payload starts with its 2-byte BE message id.
 */
object AapFrame {
    const val FIRST = 1; const val LAST = 2; const val BULK = 3; const val MIDDLE = 0
    const val CONTROL = 4
    const val ENCRYPTED = 8
    const val MAX_PAYLOAD = 0x4000   // per frame

    class Frame(val channel: Int, val flags: Int, val payload: ByteArray, val total: Int = payload.size) {
        val type get() = flags and 3
        val encrypted get() = flags and ENCRYPTED != 0
        val control get() = flags and CONTROL != 0
        override fun toString() = "ch$channel ${listOf("mid", "first", "last", "bulk")[type]}" +
            (if (control) " ctl" else "") + (if (encrypted) " enc" else "") + " ${payload.size}B"
    }

    fun write(out: OutputStream, f: Frame) {
        val b = ByteArrayOutputStream(f.payload.size + 8)
        b.write(f.channel); b.write(f.flags)
        b.write(f.payload.size ushr 8); b.write(f.payload.size and 0xFF)
        if (f.type == FIRST) for (s in intArrayOf(24, 16, 8, 0)) b.write((f.total ushr s) and 0xFF)
        b.write(f.payload)
        out.write(b.toByteArray()); out.flush()
    }

    fun read(inp: InputStream): Frame {
        val h = readN(inp, 4)
        val ch = h[0].toInt() and 0xFF; val flags = h[1].toInt() and 0xFF
        val size = ((h[2].toInt() and 0xFF) shl 8) or (h[3].toInt() and 0xFF)
        var total = size
        if (flags and 3 == FIRST) {
            val t = readN(inp, 4)
            total = ((t[0].toInt() and 0xFF) shl 24) or ((t[1].toInt() and 0xFF) shl 16) or
                ((t[2].toInt() and 0xFF) shl 8) or (t[3].toInt() and 0xFF)
        }
        return Frame(ch, flags, readN(inp, size), total)
    }

    fun readN(inp: InputStream, n: Int): ByteArray {
        val b = ByteArray(n); var o = 0
        while (o < n) { val r = inp.read(b, o, n - o); if (r < 0) throw EOFException("peer closed"); o += r }
        return b
    }

    fun u16(b: ByteArray, off: Int) = ((b[off].toInt() and 0xFF) shl 8) or (b[off + 1].toInt() and 0xFF)
    fun msg(id: Int, body: ByteArray = ByteArray(0)): ByteArray =
        byteArrayOf((id ushr 8).toByte(), id.toByte()) + body
}

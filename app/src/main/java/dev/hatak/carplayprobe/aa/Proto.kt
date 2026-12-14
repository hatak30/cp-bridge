package dev.hatak.carplayprobe.aa

import java.io.ByteArrayOutputStream

/**
 * Minimal protobuf (proto2 wire format) for the Android Auto protocol: just varints, length-delimited
 * fields and fixed64, which is all AAP's messages use. Messages are built and read by field number
 * (see docs/AAP_PROTOCOL.md) — no generated code, no protobuf runtime.
 */
class ProtoWriter {
    private val out = ByteArrayOutputStream()

    private fun varint(v: Long) {
        var x = v
        while (x and 0x7FL.inv() != 0L) { out.write(((x and 0x7F) or 0x80).toInt()); x = x ushr 7 }
        out.write(x.toInt())
    }
    private fun tag(field: Int, wire: Int) = varint(((field shl 3) or wire).toLong())

    fun int(field: Int, v: Long): ProtoWriter { tag(field, 0); varint(v); return this }
    fun int(field: Int, v: Int): ProtoWriter = int(field, v.toLong())   // negative int32 -> 10-byte varint, as protobuf does
    fun bool(field: Int, v: Boolean): ProtoWriter = int(field, if (v) 1L else 0L)
    fun fixed64(field: Int, v: Long): ProtoWriter {
        tag(field, 1); for (i in 0 until 8) out.write(((v ushr (8 * i)) and 0xFF).toInt()); return this
    }
    fun bytes(field: Int, v: ByteArray): ProtoWriter { tag(field, 2); varint(v.size.toLong()); out.write(v); return this }
    fun string(field: Int, v: String): ProtoWriter = bytes(field, v.toByteArray(Charsets.UTF_8))
    fun msg(field: Int, m: ProtoWriter): ProtoWriter = bytes(field, m.toByteArray())
    inline fun msg(field: Int, build: ProtoWriter.() -> Unit): ProtoWriter = msg(field, ProtoWriter().apply(build))

    fun toByteArray(): ByteArray = out.toByteArray()
}

/** A parsed protobuf message: every field's values by number, in order (repeated fields keep all). */
class ProtoMsg(private val fields: Map<Int, List<Any>>) {
    fun has(field: Int) = fields.containsKey(field)
    fun long(field: Int, def: Long = 0): Long = (fields[field]?.firstOrNull() as? Long) ?: def
    fun int(field: Int, def: Int = 0): Int = long(field, def.toLong()).toInt()
    fun bool(field: Int, def: Boolean = false): Boolean = if (has(field)) long(field) != 0L else def
    fun bytes(field: Int): ByteArray? = fields[field]?.firstOrNull() as? ByteArray
    fun string(field: Int, def: String = ""): String = bytes(field)?.toString(Charsets.UTF_8) ?: def
    fun msg(field: Int): ProtoMsg? = bytes(field)?.let { Proto.parse(it) }
    fun msgs(field: Int): List<ProtoMsg> = fields[field].orEmpty().filterIsInstance<ByteArray>().map { Proto.parse(it) }
    fun longs(field: Int): List<Long> = fields[field].orEmpty().filterIsInstance<Long>()
    override fun toString(): String = fields.entries.joinToString(", ", "{", "}") { (k, v) ->
        "$k=" + v.joinToString("|") { if (it is ByteArray) "<${it.size}b>" else it.toString() }
    }
}

object Proto {
    /** Parse a message. An unknown wire type (groups, garbage) ends parsing with the fields read so far; a
     *  truncated field throws IllegalArgumentException. */
    fun parse(b: ByteArray, off: Int = 0, len: Int = b.size - off): ProtoMsg {
        require(off >= 0 && len >= 0 && off + len <= b.size) { "bad range" }
        val f = LinkedHashMap<Int, MutableList<Any>>()
        var i = off
        val end = off + len
        fun varint(): Long {
            var shift = 0; var r = 0L
            while (i < end) {
                val x = b[i++].toInt() and 0xFF
                r = r or ((x and 0x7F).toLong() shl shift)
                if (x and 0x80 == 0) return r
                shift += 7
            }
            throw IllegalArgumentException("truncated varint")
        }
        while (i < end) {
            val key = varint()
            val field = (key ushr 3).toInt(); val wire = (key and 7).toInt()
            fun fixed(n: Int): Long {
                require(i + n <= end) { "truncated fixed$n" }
                var r = 0L; for (k in 0 until n) r = r or ((b[i + k].toLong() and 0xFF) shl (8 * k)); i += n; return r
            }
            val v: Any = when (wire) {
                0 -> varint()
                1 -> fixed(8)
                2 -> { val n = varint(); require(n in 0..(end - i).toLong()) { "bad length $n" }; b.copyOfRange(i, i + n.toInt()).also { i += n.toInt() } }
                5 -> fixed(4)
                else -> break   // groups (3/4) or garbage: keep what we have
            }
            f.getOrPut(field) { mutableListOf() }.add(v)
        }
        return ProtoMsg(f)
    }
}

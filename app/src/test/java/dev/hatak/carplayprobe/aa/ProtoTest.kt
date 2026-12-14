package dev.hatak.carplayprobe.aa

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class ProtoTest {
    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    @Test fun varintsMatchTheProtobufSpec() {
        // From the protobuf encoding guide: field 1 = 150 -> 08 96 01.
        assertEquals("089601", hex(ProtoWriter().int(1, 150).toByteArray()))
        // int32 -1 is a 10-byte varint.
        assertEquals("08ffffffffffffffffff01", hex(ProtoWriter().int(1, -1).toByteArray()))
        assertEquals("0801", hex(ProtoWriter().bool(1, true).toByteArray()))
    }

    @Test fun stringsAndNestedMessages() {
        // Field 2 = "testing" -> 12 07 74 65 73 74 69 6e 67.
        assertEquals("120774657374696e67", hex(ProtoWriter().string(2, "testing").toByteArray()))
        val b = ProtoWriter().msg(3) { int(1, 150) }.toByteArray()
        assertEquals("1a03089601", hex(b))
    }

    @Test fun roundTripWithRepeatedFields() {
        val b = ProtoWriter()
            .int(1, 7).string(2, "hu").int(3, 1).int(3, 2).int(3, 65536)
            .msg(4) { int(1, 1280); int(2, 720) }.msg(4) { int(1, 800); int(2, 480) }
            .fixed64(5, 0x0102030405060708L)
            .toByteArray()
        val m = Proto.parse(b)
        assertEquals(7, m.int(1))
        assertEquals("hu", m.string(2))
        assertEquals(listOf(1L, 2L, 65536L), m.longs(3))
        assertEquals(listOf(1280, 800), m.msgs(4).map { it.int(1) })
        assertEquals(0x0102030405060708L, m.long(5))
        assertEquals(false, m.has(9))
        assertArrayEquals(byteArrayOf(0x08, 0x01), ProtoWriter().int(1, 1).toByteArray())
    }

    @Test fun malformedInputIsContained() {
        // A group (wire type 3) after a good field: keep the field, stop there.
        val m = Proto.parse(byteArrayOf(0x08, 0x05, 0x0B, 0x01, 0x02))
        assertEquals(5, m.int(1))
        // Truncated fixed64 / length past the end: a clear IllegalArgumentException, not an index error.
        for (bad in listOf(byteArrayOf(0x09, 1, 2, 3), byteArrayOf(0x12, 0x10, 1, 2))) {
            try { Proto.parse(bad); org.junit.Assert.fail("parsed ${bad.size} bad bytes") } catch (_: IllegalArgumentException) {}
        }
        // A sub-range parse doesn't read past its end.
        val two = ProtoWriter().int(1, 7).toByteArray() + ProtoWriter().fixed64(2, 1L).toByteArray()
        assertEquals(false, Proto.parse(two, 0, 2).has(2))
    }
}

package dev.hatak.carplayprobe

object HexDump {
    fun lines(data: ByteArray, length: Int, baseOffset: Long = 0): List<String> {
        if (!LogBus.enabled) return emptyList()   // release: nothing is logged, skip the formatting
        val result = ArrayList<String>()
        var pos = 0
        while (pos < length) {
            val count = minOf(16, length - pos)
            val hex = StringBuilder()
            val ascii = StringBuilder()
            for (i in 0 until 16) {
                if (i == 8) hex.append(' ')
                if (i < count) {
                    val b = data[pos + i].toInt() and 0xff
                    hex.append(String.format("%02x ", b))
                    ascii.append(if (b in 0x20..0x7e) b.toChar() else '.')
                } else {
                    hex.append("   ")
                }
            }
            result.add(String.format("%08x  %s |%s|", baseOffset + pos, hex.toString(), ascii.toString()))
            pos += count
        }
        return result
    }
}

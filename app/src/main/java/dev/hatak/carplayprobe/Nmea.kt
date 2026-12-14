package dev.hatak.carplayprobe

import java.util.Calendar
import java.util.TimeZone

/**
 * The car's GPS arrives as NMEA 0183 sentences (iAP2 LocationInformation). A fix is assembled from RMC
 * (position, speed, course, UTC date/time, validity) plus GGA (altitude, satellites, HDOP) when present.
 * Plain Kotlin, so desk tests can run it.
 */
class Nmea {
    data class Fix(
        val lat: Double, val lon: Double, val timeMs: Long,
        val speedMps: Float?, val bearingDeg: Float?, val altitudeM: Double?, val accuracyM: Float,
    )

    private var altitude: Double? = null
    private var hdop: Float? = null

    /** Feed one or more sentences; returns a fix when an RMC with a valid position arrives. */
    fun feed(text: String): Fix? {
        var fix: Fix? = null
        for (raw in text.split('\r', '\n')) {
            val s = raw.trim().trimEnd('\u0000')
            if (!s.startsWith("$") || !checksumOk(s)) continue
            val f = s.substringBefore('*').split(',')
            when (f[0].drop(3)) {       // talker (GP, GN, GL, …) dropped
                "GGA" -> {
                    altitude = f.getOrNull(9)?.toDoubleOrNull()
                    hdop = f.getOrNull(8)?.toFloatOrNull()
                }
                "RMC" -> rmc(f)?.let { fix = it }
            }
        }
        return fix
    }

    private fun rmc(f: List<String>): Fix? {
        if (f.getOrNull(2) != "A") return null          // V = no valid fix
        val lat = coord(f.getOrNull(3), f.getOrNull(4), 2) ?: return null
        val lon = coord(f.getOrNull(5), f.getOrNull(6), 3) ?: return null
        val knots = f.getOrNull(7)?.toFloatOrNull()
        val course = f.getOrNull(8)?.toFloatOrNull()
        return Fix(
            lat, lon, time(f.getOrNull(1), f.getOrNull(9)) ?: System.currentTimeMillis(),
            speedMps = knots?.let { it * 0.514444f }, bearingDeg = course,
            altitudeM = altitude, accuracyM = (hdop ?: 1f) * 5f,
        )
    }

    companion object {
        /** ddmm.mmmm (or dddmm.mmmm) + hemisphere -> signed degrees. */
        fun coord(v: String?, hemi: String?, degDigits: Int): Double? {
            if (v.isNullOrEmpty() || v.length < degDigits + 2) return null
            val deg = v.substring(0, degDigits).toIntOrNull() ?: return null
            val min = v.substring(degDigits).toDoubleOrNull() ?: return null
            val d = deg + min / 60.0
            return if (hemi == "S" || hemi == "W") -d else d
        }

        /** hhmmss(.ss) + ddmmyy in UTC -> epoch ms. */
        fun time(hms: String?, dmy: String?): Long? {
            if (hms == null || hms.length < 6 || dmy == null || dmy.length != 6) return null
            val c = Calendar.getInstance(TimeZone.getTimeZone("UTC"))
            c.clear()
            val yy = dmy.substring(4, 6).toIntOrNull() ?: return null
            c.set(if (yy < 80) 2000 + yy else 1900 + yy, (dmy.substring(2, 4).toIntOrNull() ?: return null) - 1,
                dmy.substring(0, 2).toIntOrNull() ?: return null,
                hms.substring(0, 2).toIntOrNull() ?: return null, hms.substring(2, 4).toIntOrNull() ?: return null,
                hms.substring(4, 6).toIntOrNull() ?: return null)
            val frac = hms.substringAfter('.', "").let { if (it.isEmpty()) 0 else ("0.$it".toDouble() * 1000).toInt() }
            return c.timeInMillis + frac
        }

        /** "*hh" checksum (XOR of the bytes between $ and *); a sentence without one is accepted. */
        fun checksumOk(s: String): Boolean {
            val star = s.indexOf('*')
            if (star < 0) return true
            val want = s.substring(star + 1).take(2).toIntOrNull(16) ?: return false
            var x = 0
            for (ch in s.substring(1, star)) x = x xor ch.code
            return x == want
        }
    }
}

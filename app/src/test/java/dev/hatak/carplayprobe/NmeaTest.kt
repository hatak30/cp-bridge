package dev.hatak.carplayprobe

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NmeaTest {
    @Test fun rmcWithGga() {
        val n = Nmea()
        // GGA first (altitude 545.4 m, HDOP 0.9), then the RMC that completes the fix.
        assertNull(n.feed("\$GPGGA,123519,4807.038,N,01131.000,E,1,08,0.9,545.4,M,46.9,M,,*47"))
        val f = n.feed("\$GPRMC,123519,A,4807.038,N,01131.000,E,022.4,084.4,230394,003.1,W*6A")
        assertNotNull(f)
        assertEquals(48.1173, f!!.lat, 1e-4)
        assertEquals(11.516667, f.lon, 1e-5)
        assertEquals(22.4f * 0.514444f, f.speedMps!!, 1e-3f)
        assertEquals(84.4f, f.bearingDeg!!, 1e-3f)
        assertEquals(545.4, f.altitudeM!!, 1e-6)
        assertEquals(4.5f, f.accuracyM, 1e-3f)
        assertEquals(764426119000L, f.timeMs)   // 1994-03-23 12:35:19 UTC
    }

    @Test fun southWestAndSeveralSentencesInOneMessage() {
        val f = Nmea().feed("\$GPGSA,A,3,,,,,,,,,,,,,1.0,1.0,1.0*30\r\n\$GNRMC,000000.50,A,3351.000,S,15112.000,W,0.0,,010125,,,A*00\r\n")
        // Wrong checksum on purpose (*00): rejected.
        assertNull(f)
        val g = Nmea().feed("\$GNRMC,000000.50,A,3351.000,S,15112.000,W,0.0,,010125,,,A")   // no checksum: accepted
        assertNotNull(g)
        assertTrue(g!!.lat < 0 && g.lon < 0)
        assertEquals(-(33 + 51.0 / 60), g.lat, 1e-9)
        assertEquals(-(151 + 12.0 / 60), g.lon, 1e-9)
        assertEquals(1735689600500L, g.timeMs)   // 2025-01-01 00:00:00.5 UTC
    }

    @Test fun noFixIsIgnored() {
        assertNull(Nmea().feed("\$GPRMC,123519,V,,,,,,,230394,,*"))
        assertNull(Nmea().feed("garbage"))
    }
}

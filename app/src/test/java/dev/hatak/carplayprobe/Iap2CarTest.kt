package dev.hatak.carplayprobe

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The car-extras messages against the layouts the box's device side sends (libiap2CPP shark*). */
class Iap2CarTest {
    private fun hex(s: String) = s.split(' ').filter { it.isNotEmpty() }.map { it.toInt(16).toByte() }.toByteArray()
    private fun fields(body: ByteArray) = Iap2Control.parse(body)!!.params.associate { it.id to it.data }

    @Test fun powerAnswersWhatTheCarAsked() {
        // The BMW's StartPowerUpdates asks for param 6 only (car log 2026-10-29 12:21:54).
        val req = Iap2Car.requested(Iap2Control.parse(Iap2Control.build(Iap2Car.START_POWER_UPDATES,
            listOf(Iap2Control.Param(6, ByteArray(0)))))!!)
        val body = Iap2Car.powerUpdate(req, PhoneStatus.Battery(percent = 57, charging = true, full = false, pluggedIn = true))
        assertEquals(Iap2Car.POWER_UPDATE, Iap2Control.parse(body)!!.id)
        // Same bytes as the box's BatteryChargeLevel: 00 06 00 06 <uint16>.
        assertArrayEquals(hex("40 40 00 0c ae 01 00 06 00 06 00 39"), body)
    }

    @Test fun powerAllFields() {
        val f = fields(Iap2Car.powerUpdate(setOf(0, 1, 4, 5, 6), PhoneStatus.Battery(100, charging = false, full = true, pluggedIn = true)))
        assertArrayEquals(hex("00 00"), f[0]); assertArrayEquals(hex("00"), f[1]); assertArrayEquals(hex("01"), f[4])
        assertArrayEquals(hex("02"), f[5]); assertArrayEquals(hex("00 64"), f[6])
    }

    @Test fun ringingCall() {
        val req = setOf(0, 1, 2, 3, 4, 6, 7, 8, 9, 10, 11)   // what the box's own builder requests
        val f = fields(Iap2Car.callStateUpdate(req, PhoneStatus.Call(PhoneStatus.STATE_RINGING, "+48600100200", "Anna", true), "UUID-1"))
        assertArrayEquals("+48600100200\u0000".toByteArray(), f[Iap2Car.CS_REMOTE_ID])
        assertArrayEquals("Anna\u0000".toByteArray(), f[Iap2Car.CS_DISPLAY_NAME])
        assertArrayEquals(hex("02"), f[Iap2Car.CS_STATUS])
        assertArrayEquals(hex("01"), f[Iap2Car.CS_DIRECTION])
        assertArrayEquals("UUID-1\u0000".toByteArray(), f[Iap2Car.CS_CALL_UUID])
        assertArrayEquals(hex("01"), f[Iap2Car.CS_SERVICE])
    }

    @Test fun callEndedIsDisconnected() {
        // The box's minimal reply when there is no call: just Status = 0 (00 05 00 02 00).
        val body = Iap2Car.callStateUpdate(setOf(2), PhoneStatus.Call(PhoneStatus.STATE_IDLE, null, null, false), "U")
        assertArrayEquals(hex("40 40 00 0b 41 55 00 05 00 02 00"), body)
    }

    @Test fun communications() {
        val req = (0..17).toSet() - setOf(3, 14)
        val f = fields(Iap2Car.communicationsUpdate(req, PhoneStatus.Comms(bars = 3, carrier = "Plus", inService = true,
            airplane = false, activeCalls = 1), canAnswer = true))
        assertArrayEquals(hex("03"), f[Iap2Car.CM_SIGNAL])
        assertArrayEquals(hex("04"), f[Iap2Car.CM_REGISTRATION])
        assertArrayEquals("Plus\u0000".toByteArray(), f[Iap2Car.CM_CARRIER])
        assertArrayEquals(hex("01"), f[Iap2Car.CM_CALL_COUNT])
        assertArrayEquals(hex("01"), f[Iap2Car.CM_END_ACCEPT_AVAILABLE])
        assertArrayEquals(hex("00"), f[Iap2Car.CM_HOLD_AVAILABLE])
        assertEquals(req, f.keys)
    }

    @Test fun locationRequestAndSentence() {
        assertArrayEquals(hex("40 40 00 0e ff fa 00 04 00 01 00 04 00 02"), Iap2Car.startLocation())
        val s = "\$GPRMC,123519,A,4807.038,N,01131.000,E,022.4,084.4,230394,003.1,W*6A"
        val msg = Iap2Control.parse(Iap2Control.build(Iap2Car.LOCATION_INFORMATION,
            listOf(Iap2Control.Param(0, (s + "\u0000").toByteArray()))))!!
        assertEquals(s, Iap2Car.nmea(msg))
    }

    @Test fun deviceTime() {
        val f = fields(Iap2Car.deviceTime(1761750000L, 60, 60))
        assertArrayEquals(hex("00 00 00 00 69 02 2b f0"), f[0])
        assertArrayEquals(hex("00 3c"), f[1])
        assertArrayEquals(hex("3c"), f[2])
    }

    /** The engine records what the car accepts, hands car messages over after auth, and coalesces updates. */
    @Test fun engineDispatch() {
        val sent = ArrayList<ByteArray>()
        val got = ArrayList<Int>()
        var ready = 0
        val engine = Iap2LinkEngine(
            mode = Iap2LinkEngine.Mode.DRIVE, send = { d, _ -> synchronized(sent) { sent.add(d) } },
            log = {}, logLines = {}, requestWifiAfterAuth = false,
            onReady = { ready++ }, onCarMessage = { got.add(it.id) },
        )
        try {
            var seq = 10
            fun car(session: Int, body: ByteArray, ack: Int = 0) =
                Iap2Stream.buildPacket(Iap2Stream.CTRL_ACK, seq++, ack, session, body).let { engine.onReceived(it, it.size) }
            Iap2Stream.buildPacket(Iap2Stream.CTRL_SYN, seq++, 0, 0, hex("01 05 10 00 03 e8 01 f4 0a 03")).let { engine.onReceived(it, it.size) }
            // Before auth, car messages are not handed over.
            car(1, Iap2Control.build(Iap2Car.START_POWER_UPDATES, listOf(Iap2Control.Param(6, ByteArray(0)))), ack = 1)
            assertTrue(got.isEmpty())
            car(1, Iap2Control.build(Iap2Control.IDENTIFICATION_INFORMATION, listOf(Iap2Control.Param(7, hex("ae 01 4e 0b ff fa")))), ack = 1)
            assertEquals(setOf(0xAE01, 0x4E0B, 0xFFFA), engine.carAccepts)
            car(1, Iap2Control.build(Iap2Control.AUTH_CERTIFICATE, listOf(Iap2Control.Param(0, hex("01")))), ack = 2)
            car(1, Iap2Control.build(Iap2Control.AUTH_CHALLENGE_RESPONSE, listOf(Iap2Control.Param(0, hex("01")))), ack = 4)
            assertEquals(1, ready)
            car(1, Iap2Control.build(Iap2Car.START_POWER_UPDATES, listOf(Iap2Control.Param(6, ByteArray(0)))), ack = 5)
            car(1, Iap2Control.build(Iap2Car.ACCEPT_CALL), ack = 5)
            assertEquals(listOf(Iap2Car.START_POWER_UPDATES, Iap2Car.ACCEPT_CALL), got)

            // Three battery updates while earlier packets are still unacked: a queued one is replaced by the next.
            val before = synchronized(sent) { sent.size }
            engine.sendUpdate(Iap2Car.powerUpdate(setOf(6), PhoneStatus.Battery(50, false, false, false)))
            engine.sendUpdate(Iap2Car.powerUpdate(setOf(6), PhoneStatus.Battery(51, false, false, false)))
            engine.sendUpdate(Iap2Car.powerUpdate(setOf(6), PhoneStatus.Battery(52, false, false, false)))
            for (a in 1..12) car(0, ByteArray(0), ack = a)   // the car acks everything in turn
            val levels = synchronized(sent) { sent.drop(before) }
                .flatMap { Iap2Stream().parse(it, it.size).mapNotNull { i -> i.packet } }
                .mapNotNull { p -> if (p.session == 1) Iap2Control.parse(p.payload) else null }
                .filter { it.id == Iap2Car.POWER_UPDATE }
                .map { m -> m.params.first { it.id == 6 }.data.let { (it[0].toInt() shl 8) or (it[1].toInt() and 0xff) } }
                .distinct()
            assertTrue("stale update dropped: $levels", 51 !in levels)
            assertEquals(52, levels.last())
        } finally {
            engine.stop()
        }
    }
}

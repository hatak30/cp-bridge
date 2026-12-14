package dev.hatak.carplayprobe

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Now playing over iAP2 against the BMW's own request: the StartNowPlayingUpdates the car sent on the Wi-Fi
 * iAP2 link (Honor session log 2026-10-29 15:51:28.917), answered with a NowPlayingUpdate.
 */
class NowPlayingIap2Test {
    private fun hex(s: String) = s.split(' ').filter { it.isNotEmpty() }.map { it.toInt(16).toByte() }.toByteArray()

    // The car's two attribute lists, byte for byte.
    private val carItemList = hex("00 04 00 00 00 04 00 01 00 04 00 04 00 04 00 06 00 04 00 07 00 04 00 08 00 04 00 09 " +
        "00 04 00 0a 00 04 00 0c 00 04 00 10 00 04 00 12 00 04 00 1a 00 04 00 15 00 04 00 16 00 04 00 17 00 04 00 18 00 04 00 1b")
    private val carPlaybackList = hex("00 04 00 00 00 04 00 01 00 04 00 02 00 04 00 03 00 04 00 04 00 04 00 05 00 04 00 06 " +
        "00 04 00 07 00 04 00 08 00 04 00 09 00 04 00 0a 00 04 00 0b 00 04 00 0c 00 04 00 0d 00 04 00 0e 00 04 00 0f 00 04 00 10")
    private val carStart = Iap2Control.build(Iap2Control.START_NOW_PLAYING_UPDATES,
        listOf(Iap2Control.Param(0, carItemList), Iap2Control.Param(1, carPlaybackList)))

    private val track = Iap2Control.Track(title = "Zażółć", artist = "Artist", album = "Album", durationMs = 215_000,
        status = Iap2Control.NP_PLAYING, elapsedMs = 61_500, appName = "Spotify", appPackage = "com.spotify.music")

    private fun group(update: Iap2Control.Message, id: Int) =
        Iap2Control.params(update.params.first { it.id == id }.data).associate { it.id to it.data }

    @Test fun parsesTheCarsRequest() {
        val req = Iap2Control.parseNowPlayingRequest(Iap2Control.parse(carStart)!!)
        assertEquals(setOf(0, 1, 4, 6, 7, 8, 9, 10, 12, 16, 18, 26, 21, 22, 23, 24, 27), req.item)
        assertEquals((0..16).toSet(), req.playback)
    }

    @Test fun updateCarriesTheTrack() {
        val req = Iap2Control.parseNowPlayingRequest(Iap2Control.parse(carStart)!!)
        val msg = Iap2Control.parse(Iap2Control.nowPlayingUpdate(req, track))!!
        assertEquals(Iap2Control.NOW_PLAYING_UPDATE, msg.id)
        val item = group(msg, 0)
        assertArrayEquals("Zażółć".toByteArray(Charsets.UTF_8) + 0, item[Iap2Control.NP_ITEM_TITLE])
        assertArrayEquals("Artist\u0000".toByteArray(), item[Iap2Control.NP_ITEM_ARTIST])
        assertArrayEquals("Album\u0000".toByteArray(), item[Iap2Control.NP_ITEM_ALBUM])
        assertArrayEquals(hex("00 03 47 d8"), item[Iap2Control.NP_ITEM_DURATION])   // 215000 ms
        assertEquals(8, item[Iap2Control.NP_ITEM_ID]!!.size)
        val play = group(msg, 1)
        assertArrayEquals(byteArrayOf(1), play[Iap2Control.NP_PLAY_STATUS])
        assertArrayEquals(hex("00 00 f0 3c"), play[Iap2Control.NP_PLAY_ELAPSED])     // 61500 ms
        assertArrayEquals("Spotify\u0000".toByteArray(), play[Iap2Control.NP_PLAY_APP_NAME])
        assertArrayEquals("com.spotify.music\u0000".toByteArray(), play[Iap2Control.NP_PLAY_APP_BUNDLE_ID])
    }

    @Test fun onlyWhatTheCarAskedFor() {
        val req = Iap2Control.NowPlayingRequest(item = setOf(Iap2Control.NP_ITEM_TITLE), playback = setOf(Iap2Control.NP_PLAY_STATUS))
        val msg = Iap2Control.parse(Iap2Control.nowPlayingUpdate(req, track))!!
        assertEquals(setOf(Iap2Control.NP_ITEM_TITLE), group(msg, 0).keys)
        assertEquals(setOf(Iap2Control.NP_PLAY_STATUS), group(msg, 1).keys)
    }

    @Test fun nothingPlayingIsStopped() {
        val req = Iap2Control.parseNowPlayingRequest(Iap2Control.parse(carStart)!!)
        val msg = Iap2Control.parse(Iap2Control.nowPlayingUpdate(req, null))!!
        assertArrayEquals(byteArrayOf(0), group(msg, 1)[Iap2Control.NP_PLAY_STATUS])
        assertArrayEquals(byteArrayOf(0), group(msg, 0)[Iap2Control.NP_ITEM_TITLE])
    }

    /** The link engine hands the car's request to the app, and sends our update on the control session. */
    @Test fun linkEngineRoundTrip() {
        val sent = ArrayList<ByteArray>()
        var got: Iap2Control.NowPlayingRequest? = null
        var calls = 0
        val engine = Iap2LinkEngine(
            mode = Iap2LinkEngine.Mode.DRIVE, send = { d, _ -> synchronized(sent) { sent.add(d) } },
            log = {}, logLines = {}, requestWifiAfterAuth = false,
            onNowPlaying = { got = it; calls++ },
        )
        try {
            fun car(p: ByteArray) = engine.onReceived(p, p.size)
            car(Iap2Stream.buildPacket(Iap2Stream.CTRL_SYN, 10, 0, 0, hex("01 05 10 00 03 e8 01 f4 0a 03")))
            car(Iap2Stream.buildPacket(Iap2Stream.CTRL_ACK, 11, 1, 1, carStart))
            assertEquals(1, calls)
            assertNotNull(got)
            assertTrue(Iap2Control.NP_ITEM_TITLE in got!!.item)

            engine.sendNowPlaying(Iap2Control.nowPlayingUpdate(got!!, track))
            // Our StartIDPS (seq 1) is still unacked: the update waits. Ack it and the update goes out.
            car(Iap2Stream.buildPacket(Iap2Stream.CTRL_ACK, 11, 1, 0, ByteArray(0)))
            val packets = synchronized(sent) { sent.toList() }.flatMap { Iap2Stream().parse(it, it.size).mapNotNull { i -> i.packet } }
            val update = packets.mapNotNull { if (it.session == 1) Iap2Control.parse(it.payload) else null }
                .lastOrNull { it.id == Iap2Control.NOW_PLAYING_UPDATE }
            assertNotNull("NowPlayingUpdate sent after the car's ack", update)

            car(Iap2Stream.buildPacket(Iap2Stream.CTRL_ACK, 12, 2, 1, Iap2Control.build(Iap2Control.STOP_NOW_PLAYING_UPDATES)))
            assertEquals(2, calls)
            assertNull(got)
        } finally {
            engine.stop()
        }
    }
}

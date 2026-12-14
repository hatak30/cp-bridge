package dev.hatak.carplayprobe.aa

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.security.KeyFactory
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult.HandshakeStatus
import javax.net.ssl.TrustManagerFactory

/**
 * Our TLS-inside-AAP plumbing against a stand-in phone: a TLS server that REQUIRES a client certificate and
 * trusts only our test head-unit certificate (as Android Auto trusts only Google-signed ones). Throwaway
 * certificates in src/test/resources/aa.
 */
class AapTlsTest {
    private fun res(name: String) = javaClass.classLoader!!.getResourceAsStream("aa/$name")!!.readBytes()
    private fun cert(name: String) = CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(res(name))) as X509Certificate

    private fun phone(trustHu: Boolean): SSLEngine {
        val pc = cert("phone.crt")
        val pk = KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(res("phone.key.der")))
        val ks = KeyStore.getInstance("PKCS12").apply { load(null); setKeyEntry("p", pk, CharArray(0), arrayOf(pc)) }
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(ks, CharArray(0)) }
        val ts = KeyStore.getInstance("PKCS12").apply { load(null); if (trustHu) setCertificateEntry("hu", cert("hu.crt")) else setCertificateEntry("x", pc) }
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(ts) }
        val ctx = SSLContext.getInstance("TLSv1.2").apply { init(kmf.keyManagers, tmf.trustManagers, null) }
        return ctx.createSSLEngine().apply { useClientMode = false; needClientAuth = true; enabledProtocols = arrayOf("TLSv1.2") }
    }

    /** One step of the phone: consume [inp] TLS bytes, return what it sends back. */
    private fun phoneStep(p: SSLEngine, inp: ByteBuffer): ByteArray {
        val out = ByteArrayOutputStream()
        val net = ByteBuffer.allocate(64 * 1024); val app = ByteBuffer.allocate(64 * 1024)
        while (true) {
            when (p.handshakeStatus) {
                HandshakeStatus.NEED_UNWRAP -> { if (!inp.hasRemaining()) break; app.clear(); val r = p.unwrap(inp, app); if (r.status.name == "BUFFER_UNDERFLOW") break }
                HandshakeStatus.NEED_WRAP -> { net.clear(); p.wrap(ByteBuffer.allocate(0), net); net.flip(); out.write(net.array(), 0, net.limit()) }
                HandshakeStatus.NEED_TASK -> while (true) { (p.delegatedTask ?: break).run() }
                else -> break
            }
        }
        return out.toByteArray()
    }

    private fun handshake(trustHu: Boolean): Pair<AapTls, SSLEngine> {
        val hu = AapTls(HeadUnitIdentity.fromParts(arrayOf(cert("hu.crt")), res("hu.key.der")))
        val p = phone(trustHu).apply { beginHandshake() }
        val phoneIn = ByteBuffer.allocate(64 * 1024).apply { flip() }
        var toPhone = hu.handshakeStep(ByteArray(0))
        for (round in 0 until 10) {
            if (hu.handshakeDone && toPhone.isEmpty()) break
            phoneIn.compact(); phoneIn.put(toPhone); phoneIn.flip()
            val back = phoneStep(p, phoneIn)
            toPhone = hu.handshakeStep(back)
        }
        return hu to p
    }

    @Test fun handshakeWithClientCertificateThenMessagesBothWays() {
        val (hu, p) = handshake(trustHu = true)
        assertTrue("head unit handshake done", hu.handshakeDone)
        assertEquals(HandshakeStatus.NOT_HANDSHAKING, p.handshakeStatus)
        assertEquals("our certificate reached the phone", "O=AapTest head unit", (p.session.peerCertificates[0] as X509Certificate).subjectX500Principal.name)

        // Head unit -> phone: a message larger than one frame, split and sealed per 16 KiB chunk like AAP.
        val big = ByteArray(40_000) { (it * 7).toByte() }
        val got = ByteArrayOutputStream()
        var off = 0
        while (off < big.size) {
            val n = minOf(AapFrame.MAX_PAYLOAD, big.size - off)
            val frame = hu.wrap(big, off, n)
            val app = ByteBuffer.allocate(64 * 1024)
            val src = ByteBuffer.wrap(frame)
            while (src.hasRemaining()) p.unwrap(src, app)   // each frame = whole records, decrypts on its own
            app.flip(); got.write(app.array(), 0, app.limit())
            off += n
        }
        assertArrayEquals(big, got.toByteArray())

        // Phone -> head unit.
        val msg = AapFrame.msg(0x8001, ByteArray(300) { it.toByte() })
        val net = ByteBuffer.allocate(64 * 1024)
        p.wrap(ByteBuffer.wrap(msg), net); net.flip()
        assertArrayEquals(msg, hu.unwrap(net.array().copyOf(net.limit())))
    }

    @Test fun manyRecordsInOneFrameAndRecordsSplitAcrossFrames() {
        val (hu, p) = handshake(trustHu = true)
        // 6 records of 16 KiB in one ~98 KB "frame" (more than the initial 64 KiB buffer), then one record split in two.
        val net = ByteArrayOutputStream(); val chunk = ByteArray(16384) { (it % 251).toByte() }
        repeat(6) { val b = ByteBuffer.allocate(20_000); p.wrap(ByteBuffer.wrap(chunk), b); b.flip(); net.write(b.array(), 0, b.limit()) }
        assertEquals(6 * 16384, hu.unwrap(net.toByteArray()).size)
        val b = ByteBuffer.allocate(20_000); p.wrap(ByteBuffer.wrap(chunk), b); b.flip()
        val rec = b.array().copyOf(b.limit())
        assertEquals(0, hu.unwrap(rec.copyOfRange(0, 100)).size)
        assertArrayEquals(chunk, hu.unwrap(rec.copyOfRange(100, rec.size)))
    }

    @Test fun phoneRefusesAnUntrustedHeadUnit() {
        val ok = runCatching { handshake(trustHu = false).first.handshakeDone }.getOrDefault(false)
        assertEquals("a head unit the phone doesn't trust must not get through", false, ok)
    }

    @Test fun framesRoundTrip() {
        val o = ByteArrayOutputStream()
        AapFrame.write(o, AapFrame.Frame(3, AapFrame.ENCRYPTED or AapFrame.FIRST, ByteArray(10) { 1 }, 40_000))
        AapFrame.write(o, AapFrame.Frame(3, AapFrame.ENCRYPTED or AapFrame.CONTROL or AapFrame.BULK, ByteArray(5) { 2 }))
        val b = o.toByteArray()
        // FIRST: 8-byte header with the total; BULK: 4 bytes. Channel open response flags = 0x0F.
        assertEquals("0309000a00009c40", b.copyOfRange(0, 8).joinToString("") { "%02x".format(it) })
        val inp = ByteArrayInputStream(b)
        val f1 = AapFrame.read(inp); val f2 = AapFrame.read(inp)
        assertEquals(40_000, f1.total); assertEquals(10, f1.payload.size); assertTrue(f1.encrypted)
        assertEquals(0x0F, f2.flags); assertTrue(f2.control); assertEquals(AapFrame.BULK, f2.type)
    }
}

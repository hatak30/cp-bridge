package dev.hatak.carplayprobe.aa

import java.net.Socket
import java.nio.ByteBuffer
import java.security.KeyFactory
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509TrustManager

/**
 * The head unit's identity for Android Auto's TLS handshake: a Google-signed head-unit certificate (chain)
 * and its private key. The user imports it in the app (HeadUnitStore); it is not part of any build.
 */
class HeadUnitIdentity(val chain: Array<X509Certificate>, val key: PrivateKey) {
    companion object {
        fun fromParts(certs: Array<X509Certificate>, pkcs8: ByteArray): HeadUnitIdentity {
            require(certs.isNotEmpty()) { "no certificate" }
            // The head unit's own certificate is the one matching the key (RSA: same modulus); else the one no
            // other certificate in the file was issued by. A file may list the root first.
            val rsaKey = runCatching { KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(pkcs8)) as java.security.interfaces.RSAPrivateCrtKey }.getOrNull()
            val leaf = certs.firstOrNull { (it.publicKey as? java.security.interfaces.RSAPublicKey)?.modulus == rsaKey?.modulus && rsaKey != null }
                ?: certs.firstOrNull { c -> certs.none { it !== c && it.issuerX500Principal == c.subjectX500Principal } } ?: certs[0]
            // Then its issuers in order, leaf -> root.
            val chain = mutableListOf(leaf)
            while (true) {
                val last = chain.last()
                if (last.issuerX500Principal == last.subjectX500Principal) break
                chain += certs.firstOrNull { it !in chain && it.subjectX500Principal == last.issuerX500Principal } ?: break
            }
            val alg = leaf.publicKey.algorithm   // "RSA" or "EC": the key must match the certificate
            return HeadUnitIdentity(chain.toTypedArray(), rsaKey ?: KeyFactory.getInstance(alg).generatePrivate(PKCS8EncodedKeySpec(pkcs8)))
        }
    }

    fun describe(): String = chain[0].subjectX500Principal.name + " (issuer " + chain[0].issuerX500Principal.name +
        ", valid until " + chain[0].notAfter + ")"
}

/**
 * TLS for AAP. The head unit is the TLS CLIENT: it presents [HeadUnitIdentity] when the phone asks for a
 * client certificate. TLS bytes don't flow on a socket of their own — they ride inside AAP messages
 * (SSL handshake messages during the handshake, then encrypted frame payloads) — so this drives an
 * [SSLEngine] by hand: [handshakeStep] / [wrap] / [unwrap] turn bytes into bytes.
 *
 * We don't verify the phone's certificate (it is the phone's own Android Auto on 127.0.0.1); the check
 * that matters is the phone verifying ours.
 */
class AapTls(id: HeadUnitIdentity) {
    private val engine: SSLEngine
    init {
        val km = object : X509ExtendedKeyManager() {
            override fun chooseClientAlias(keyType: Array<String>?, issuers: Array<Principal>?, socket: Socket?) = "hu"
            override fun chooseEngineClientAlias(keyType: Array<String>?, issuers: Array<Principal>?, engine: SSLEngine?) = "hu"
            override fun getCertificateChain(alias: String?) = id.chain
            override fun getPrivateKey(alias: String?) = id.key
            override fun getClientAliases(keyType: String?, issuers: Array<Principal>?) = arrayOf("hu")
            override fun getServerAliases(keyType: String?, issuers: Array<Principal>?) = null
            override fun chooseServerAlias(keyType: String?, issuers: Array<Principal>?, socket: Socket?) = null
        }
        val tm = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<X509Certificate>?, authType: String?) {}
            override fun checkServerTrusted(chain: Array<X509Certificate>?, authType: String?) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val ctx = SSLContext.getInstance("TLSv1.2")
        ctx.init(arrayOf(km), arrayOf(tm), null)
        engine = ctx.createSSLEngine().apply {
            useClientMode = true
            enabledProtocols = arrayOf("TLSv1.2")
        }
    }

    private var netIn: ByteBuffer = ByteBuffer.allocate(64 * 1024)   // TLS bytes from the phone, not yet consumed (write mode)
    private val plainOut = java.io.ByteArrayOutputStream(32 * 1024)    // reused by unwrap
    private val cipherOut = java.io.ByteArrayOutputStream(32 * 1024)   // reused by wrap

    /** Append to [netIn], growing it if a partial record plus a large frame don't fit. */
    private fun feed(b: ByteArray) {
        if (netIn.remaining() < b.size) {
            val bigger = ByteBuffer.allocate(maxOf(netIn.capacity() * 2, netIn.position() + b.size))
            netIn.flip(); bigger.put(netIn); netIn = bigger
        }
        netIn.put(b)
    }
    private val appBuf = ByteBuffer.allocate(engine.session.applicationBufferSize.coerceAtLeast(64 * 1024))
    private val netBuf = ByteBuffer.allocate(engine.session.packetBufferSize.coerceAtLeast(64 * 1024))
    private var started = false

    val handshakeDone get() = started && engine.handshakeStatus.let {
        it == SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING || it == SSLEngineResult.HandshakeStatus.FINISHED
    }

    /**
     * Advance the handshake with [fromPhone] (TLS bytes from the phone's SSL handshake message; empty to
     * start). Returns the TLS bytes to send back (may be empty). Done when [handshakeDone].
     */
    @Synchronized fun handshakeStep(fromPhone: ByteArray): ByteArray {
        if (!started) { engine.beginHandshake(); started = true }
        feed(fromPhone)
        val out = java.io.ByteArrayOutputStream()
        loop@ while (true) {
            when (engine.handshakeStatus) {
                SSLEngineResult.HandshakeStatus.NEED_WRAP -> {
                    netBuf.clear()
                    val r = engine.wrap(EMPTY, netBuf)
                    netBuf.flip(); out.write(netBuf.array(), 0, netBuf.limit())
                    if (r.status == SSLEngineResult.Status.CLOSED) throw IllegalStateException("TLS closed during handshake")
                }
                SSLEngineResult.HandshakeStatus.NEED_UNWRAP -> {
                    netIn.flip()
                    appBuf.clear()
                    val r = engine.unwrap(netIn, appBuf)
                    netIn.compact()
                    if (r.status == SSLEngineResult.Status.BUFFER_UNDERFLOW) break@loop   // need more from the phone
                    if (r.status == SSLEngineResult.Status.CLOSED) throw IllegalStateException("TLS closed by the phone (certificate refused?)")
                }
                SSLEngineResult.HandshakeStatus.NEED_TASK -> { while (true) { (engine.delegatedTask ?: break).run() } }
                else -> break@loop   // finished / not handshaking
            }
        }
        return out.toByteArray()
    }

    /** Encrypt one plaintext chunk into TLS record bytes (one AAP encrypted frame payload). */
    @Synchronized fun wrap(plain: ByteArray, off: Int = 0, len: Int = plain.size): ByteArray {
        val src = ByteBuffer.wrap(plain, off, len)
        val out = cipherOut.also { it.reset() }
        while (src.hasRemaining()) {
            netBuf.clear()
            val r = engine.wrap(src, netBuf)
            check(r.status == SSLEngineResult.Status.OK) { "TLS wrap: ${r.status}" }
            netBuf.flip(); out.write(netBuf.array(), 0, netBuf.limit())
        }
        return out.toByteArray()
    }

    /** Decrypt the TLS record bytes of one encrypted frame payload into plaintext. */
    @Synchronized fun unwrap(cipher: ByteArray): ByteArray {
        feed(cipher)
        netIn.flip()
        val out = plainOut.also { it.reset() }
        while (netIn.hasRemaining()) {
            appBuf.clear()
            val r = engine.unwrap(netIn, appBuf)
            appBuf.flip(); out.write(appBuf.array(), 0, appBuf.limit())
            if (r.status == SSLEngineResult.Status.BUFFER_UNDERFLOW) break   // record continues in a later frame
            check(r.status == SSLEngineResult.Status.OK) { "TLS unwrap: ${r.status}" }
        }
        netIn.compact()
        return out.toByteArray()
    }

    val protocol: String get() = engine.session.protocol
    val cipherSuite: String get() = engine.session.cipherSuite

    private companion object { val EMPTY: ByteBuffer = ByteBuffer.allocate(0) }
}

package dev.hatak.carplayprobe.aa

import android.content.Context
import android.security.keystore.KeyInfo
import android.security.keystore.KeyProperties
import android.security.keystore.KeyProtection
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.KeyFactory
import java.security.KeyStore
import java.security.PrivateKey
import java.security.Signature
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import javax.crypto.Cipher

/**
 * Reads the user's head-unit certificate and private key from PEM text (the app imports one file; the blocks
 * may come in any order, and issuer certificates may be included). Pure JVM code (unit-tested). Accepts certificates, a PKCS#8 "PRIVATE KEY" or a PKCS#1 "RSA PRIVATE
 * KEY"; anything else is refused with a message saying how to convert it.
 */
object HeadUnitPem {
    class Parsed(val certs: List<X509Certificate>, val pkcs8: ByteArray)

    private val BLOCK = Regex("-----BEGIN ([A-Z0-9 ]+)-----([A-Za-z0-9+/=\\s]*?)-----END \\1-----")
    private const val CONVERT = "convert it with: openssl pkcs8 -topk8 -nocrypt -in key.pem -out key-pkcs8.pem"

    fun parse(texts: List<String>): Parsed {
        val certs = mutableListOf<X509Certificate>()
        val keys = mutableListOf<ByteArray>()
        val cf = CertificateFactory.getInstance("X.509")
        for (t in texts) for (m in BLOCK.findAll(t)) {
            val der = Base64.getMimeDecoder().decode(m.groupValues[2])
            when (val type = m.groupValues[1]) {
                "CERTIFICATE" -> certs += cf.generateCertificate(ByteArrayInputStream(der)) as X509Certificate
                "PRIVATE KEY" -> keys += der
                "RSA PRIVATE KEY" -> keys += rsaPkcs1ToPkcs8(der)
                "ENCRYPTED PRIVATE KEY" -> throw IllegalArgumentException("the private key is password-protected — $CONVERT")
                else -> if (type.endsWith("PRIVATE KEY")) throw IllegalArgumentException("unsupported key format '$type' — $CONVERT")
            }
        }
        require(certs.isNotEmpty()) { "no certificate found (expected a PEM \"BEGIN CERTIFICATE\" block)" }
        require(keys.isNotEmpty()) { "no private key found (expected a PEM \"BEGIN PRIVATE KEY\" block)" }
        require(keys.size == 1) { "more than one private key found" }
        return Parsed(certs, keys[0])
    }

    /** PKCS#1 RSAPrivateKey -> PKCS#8 PrivateKeyInfo { 0, { rsaEncryption, NULL }, OCTET STRING pkcs1 }. */
    fun rsaPkcs1ToPkcs8(pkcs1: ByteArray): ByteArray {
        val algId = byteArrayOf(0x30, 0x0D, 0x06, 0x09, 0x2A, 0x86.toByte(), 0x48, 0x86.toByte(), 0xF7.toByte(),
            0x0D, 0x01, 0x01, 0x01, 0x05, 0x00)
        val body = byteArrayOf(0x02, 0x01, 0x00) + algId + der(0x04, pkcs1)
        return der(0x30, body)
    }

    private fun der(tag: Int, content: ByteArray): ByteArray {
        val o = ByteArrayOutputStream()
        o.write(tag)
        val n = content.size
        when {
            n < 0x80 -> o.write(n)
            n < 0x100 -> { o.write(0x81); o.write(n) }
            n < 0x10000 -> { o.write(0x82); o.write(n ushr 8); o.write(n and 0xFF) }
            else -> { o.write(0x83); o.write(n ushr 16); o.write((n ushr 8) and 0xFF); o.write(n and 0xFF) }
        }
        o.write(content)
        return o.toByteArray()
    }

    /** The identity, after checking the key really belongs to the head unit's certificate (a test signature). */
    fun identity(p: Parsed): HeadUnitIdentity {
        val id = HeadUnitIdentity.fromParts(p.certs.toTypedArray(), p.pkcs8)
        val alg = if (id.key.algorithm == "EC") "SHA256withECDSA" else "SHA256withRSA"
        val data = "head-unit key check".toByteArray()
        val sig = Signature.getInstance(alg).apply { initSign(id.key); update(data) }.sign()
        val ok = Signature.getInstance(alg).apply { initVerify(id.chain[0].publicKey); update(data) }.verify(sig)
        require(ok) { "the private key doesn't belong to the certificate ${id.chain[0].subjectX500Principal.name}" }
        return id
    }
}

/**
 * The user's Android Auto head-unit identity, imported once in the app (it is not part of any build).
 * The certificate chain is kept as PEM in app-private storage; the private key is imported into the Android
 * Keystore (hardware-backed where available, StrongBox/TEE) for signing only, so it is non-exportable and
 * never written to disk or read back into app memory — Android Auto's TLS handshake is signed inside secure
 * storage (the [AapTls] key manager uses the Keystore key as an opaque [PrivateKey]). The plaintext key
 * passes through memory just once, at import, when it is already parsed from the PEM.
 */
object HeadUnitStore {
    private const val SIGN_ALIAS = "aa_headunit_sign"    // the head-unit key, imported into the Keystore (TEE)
    private const val OLD_AES_ALIAS = "aa_headunit_key"  // pre-hardware scheme: AES key that wrapped a key file
    private fun dir(ctx: Context) = File(ctx.filesDir, "aa").apply { mkdirs() }
    private fun certFile(ctx: Context) = File(dir(ctx), "headunit.crt")
    private fun oldKeyFile(ctx: Context) = File(dir(ctx), "headunit.key.enc")

    private fun keystore() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    fun installed(ctx: Context) = certFile(ctx).exists() &&
        runCatching { keystore().containsAlias(SIGN_ALIAS) }.getOrDefault(false)

    /** Import from PEM texts (see [HeadUnitPem]); replaces any previous identity. The private key is imported
     *  into the Android Keystore for signing and never stored on disk. Throws with a readable message. */
    fun install(ctx: Context, texts: List<String>): HeadUnitIdentity {
        val parsed = HeadUnitPem.parse(texts)
        val id = HeadUnitPem.identity(parsed)                // validate the key matches the certificate (software)
        importSigningKey(id.chain, parsed.pkcs8)             // into the Keystore; verifies it can sign from there
        val pem = id.chain.joinToString("") { c ->
            "-----BEGIN CERTIFICATE-----\n" + Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(c.encoded) +
                "\n-----END CERTIFICATE-----\n"
        }
        write(certFile(ctx), pem.toByteArray())
        oldKeyFile(ctx).delete()                             // the key no longer lives on disk
        return HeadUnitIdentity(id.chain, keystore().getKey(SIGN_ALIAS, null) as PrivateKey)
    }

    /** The imported identity, its key backed by the Keystore; null if none (or unusable — logged). */
    fun load(ctx: Context): HeadUnitIdentity? {
        if (!installed(ctx)) return null
        return try {
            val certs = certFile(ctx).inputStream().use { CertificateFactory.getInstance("X.509").generateCertificates(it) }
                .map { it as X509Certificate }.toTypedArray()
            val key = keystore().getKey(SIGN_ALIAS, null) as? PrivateKey ?: return null
            HeadUnitIdentity(certs, key)
        } catch (e: Exception) {
            dev.hatak.carplayprobe.LogBus.log("aa: the imported head-unit certificate/key is unusable ($e) — import it again"); null
        }
    }

    fun remove(ctx: Context) {
        certFile(ctx).delete(); oldKeyFile(ctx).delete()
        runCatching { keystore().apply { deleteEntry(SIGN_ALIAS); deleteEntry(OLD_AES_ALIAS) } }
    }

    // Import the head-unit private key into the Keystore for TLS signing only (PURPOSE_SIGN). Afterwards it is
    // non-exportable, every signature is computed inside secure storage, and we wipe the plaintext key bytes.
    // A test signature (SHA-256 / PKCS#1) confirms the key is usable from the Keystore; it does NOT exercise
    // every digest/padding TLS might negotiate (PSS, SHA-384/512), so one of those could still fail in the
    // car — the full in-car handshake is the definitive check.
    private fun importSigningKey(chain: Array<X509Certificate>, pkcs8: ByteArray) {
        val alg = chain[0].publicKey.algorithm               // "RSA" or "EC"
        val priv = KeyFactory.getInstance(alg).generatePrivate(PKCS8EncodedKeySpec(pkcs8))
        val ks = keystore()
        ks.deleteEntry(SIGN_ALIAS)
        ks.deleteEntry(OLD_AES_ALIAS)                        // drop the pre-hardware key-wrapping AES key if present
        // Conscrypt signs the TLS handshake with a non-Conscrypt RSA key by doing the PKCS#1 padding itself and
        // then invoking the key as a RAW RSA Cipher ("RSA/ECB/NoPadding") — a private-key decrypt op, NOT a
        // Signature. So the key must allow PURPOSE_DECRYPT + ENCRYPTION_PADDING_NONE, or the handshake dies with
        // "Incompatible padding mode" / "RSA internal error". PURPOSE_SIGN + PKCS#1 is kept for the self-test
        // (which uses a Signature). (A rooted attacker can then also use the key as a raw-RSA oracle — same
        // class as the signing-oracle residual; the key still never leaves the TEE.) EC keys sign via a
        // Signature, so they need no decrypt purpose.
        val purposes = KeyProperties.PURPOSE_SIGN or if (alg == "RSA") KeyProperties.PURPOSE_DECRYPT else 0
        val prot = KeyProtection.Builder(purposes).apply {
            setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256,
                KeyProperties.DIGEST_SHA384, KeyProperties.DIGEST_SHA512, KeyProperties.DIGEST_SHA1)
            if (alg == "RSA") {
                setSignaturePaddings(KeyProperties.SIGNATURE_PADDING_RSA_PKCS1)
                setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            }
        }.build()
        val certArr = Array<Certificate>(chain.size) { chain[it] }
        ks.setEntry(SIGN_ALIAS, KeyStore.PrivateKeyEntry(priv, certArr), prot)
        java.util.Arrays.fill(pkcs8, 0)                      // key is in secure storage now; wipe our plaintext copy

        val k = ks.getKey(SIGN_ALIAS, null) as PrivateKey
        val sigAlg = if (alg == "EC") "SHA256withECDSA" else "SHA256withRSA"
        val data = "head-unit keystore check".toByteArray()
        val s = Signature.getInstance(sigAlg).apply { initSign(k); update(data) }.sign()
        val ok = Signature.getInstance(sigAlg).apply { initVerify(chain[0].publicKey); update(data) }.verify(s)
        require(ok) { "the head-unit key could not be used from secure storage" }
        // Conscrypt signs TLS via a raw RSA Cipher, not a Signature — confirm that path works too, so a
        // missing decrypt/raw-padding authorization fails here at import, not mid-handshake in the car.
        if (alg == "RSA") Cipher.getInstance("RSA/ECB/NoPadding").init(Cipher.DECRYPT_MODE, k)
        dev.hatak.carplayprobe.LogBus.log("aa: head-unit key imported into the Keystore (${secureBacking(k)}); " +
            "the Android Auto TLS handshake is signed in secure storage")
    }

    /** Where the Keystore put the key: StrongBox, the TEE, or (emulators / no secure HW) software. */
    private fun secureBacking(key: PrivateKey): String = runCatching {
        val info = KeyFactory.getInstance(key.algorithm, "AndroidKeyStore").getKeySpec(key, KeyInfo::class.java) as KeyInfo
        when (info.securityLevel) {
            KeyProperties.SECURITY_LEVEL_STRONGBOX -> "StrongBox"
            KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT -> "TEE"
            KeyProperties.SECURITY_LEVEL_SOFTWARE -> "software — no secure hardware"
            else -> "security level ${info.securityLevel}"
        }
    }.getOrDefault("backing unknown")

    private fun write(f: File, b: ByteArray) {   // whole file or nothing
        val tmp = File(f.parentFile, f.name + ".tmp")
        tmp.writeBytes(b)
        if (!tmp.renameTo(f)) { f.delete(); check(tmp.renameTo(f)) { "can't write ${f.name}" } }
    }
}

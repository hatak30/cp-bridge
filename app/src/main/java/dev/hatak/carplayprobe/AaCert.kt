package dev.hatak.carplayprobe

import android.content.Context
import android.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Android Auto head-unit certificate, delivered as a shareable token.
 *
 * CarPlay and Android Auto are both free in this build — nothing is licensed and no per-car serial is
 * checked. The only thing this object does is install the Android Auto head-unit certificate, which the app
 * needs to speak to Android Auto's head-unit server. The certificate is not committed to the repository; it
 * is distributed out of band as a token the user pastes:
 *
 *     CPBAA1-<base64url(iv(16) ‖ AES-256-CTR(cert+key PEM))>
 *
 * The AES key [TOKEN_KEY] is a constant in this (open-source) source, so the token is NOT secret — anyone
 * who reads the code can decrypt it. Its only purpose is to keep the certificate out of plain text in the
 * repo and out of casual sight; it is obfuscation, not protection. Tokens are made by tools/license/aa-token.sh
 * from the head-unit PEM. On paste the app decrypts, checks it is a real cert+key PEM, and installs it via
 * [dev.hatak.carplayprobe.aa.HeadUnitStore] — the same store the manual import uses.
 */
object AaCert {
    private const val PREFIX = "CPBAA1-"

    // AES-256 key for the token. Public on purpose (see the class note): it only hides the certificate from
    // plain text, it does not protect it. Must match tools/license/aa-token.sh.
    private val TOKEN_KEY =
        "6ef8fe2400bdadf968c82bd53ba27ed6d99d9f4048fda1b91b514789e9d778a0"
            .chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    enum class AddOutcome { INSTALLED, BAD_TOKEN }

    @Volatile private var appContext: Context? = null

    fun init(ctx: Context) { if (appContext == null) appContext = ctx.applicationContext }

    /** Is an Android Auto head-unit certificate installed on this phone? */
    fun installed(): Boolean = appContext?.let { dev.hatak.carplayprobe.aa.HeadUnitStore.installed(it) } ?: false

    private fun b64u(s: String): ByteArray =
        Base64.decode(s, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)

    /** Decode a CPBAA1 token to its cert+key PEM, or null if it isn't a well-formed token. */
    private fun decode(token: String): String? = runCatching {
        val clean = token.filterNot { it.isWhitespace() }
        if (!clean.startsWith(PREFIX)) return null
        val raw = b64u(clean.removePrefix(PREFIX))
        if (raw.size < 16 + 1) return null
        val iv = raw.copyOfRange(0, 16)
        val ct = raw.copyOfRange(16, raw.size)
        val c = Cipher.getInstance("AES/CTR/NoPadding")
            .apply { init(Cipher.DECRYPT_MODE, SecretKeySpec(TOKEN_KEY, "AES"), IvParameterSpec(iv)) }
        val pem = String(c.doFinal(ct), Charsets.UTF_8)
        if (pem.contains("BEGIN CERTIFICATE") && pem.contains("PRIVATE KEY")) pem else null
    }.getOrNull()

    /** Paste handler: decode the token and install the Android Auto head-unit certificate it carries. */
    fun add(ctx: Context, pasted: String): AddOutcome {
        val pem = decode(pasted) ?: run {
            LogBus.log("aa-cert: not a valid Android Auto token")
            return AddOutcome.BAD_TOKEN
        }
        return runCatching {
            val id = dev.hatak.carplayprobe.aa.HeadUnitStore.install(ctx, listOf(pem))
            LogBus.log("aa-cert: Android Auto head-unit certificate installed: ${id.describe()}")
            AddOutcome.INSTALLED
        }.getOrElse {
            LogBus.log("aa-cert: certificate from the token is unusable: ${it.message}")
            AddOutcome.BAD_TOKEN
        }
    }
}

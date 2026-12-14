package dev.hatak.carplayprobe.aa

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** The certificate import's PEM parsing and checks (throwaway test certificates in src/test/resources/aa). */
class HeadUnitPemTest {
    private fun res(name: String) = javaClass.classLoader!!.getResourceAsStream("aa/$name")!!.readBytes().toString(Charsets.UTF_8)
    private fun subject(id: HeadUnitIdentity) = id.chain[0].subjectX500Principal.name

    @Test fun certificateAndKeyInSeparateFiles() {
        val id = HeadUnitPem.identity(HeadUnitPem.parse(listOf(res("hu.crt"), res("hu.key.pem"))))
        assertEquals("O=AapTest head unit", subject(id))
    }

    @Test fun oneCombinedFileWithAnUnrelatedCertificateFirst() {
        // Like the user's libSdAuto_certificates.pem (root first): our certificate is the one the key belongs to.
        val id = HeadUnitPem.identity(HeadUnitPem.parse(listOf(res("phone.crt") + res("hu.crt") + res("hu.key.pem"))))
        assertEquals("O=AapTest head unit", subject(id))
    }

    @Test fun classicRsaKeyIsAccepted() {
        val id = HeadUnitPem.identity(HeadUnitPem.parse(listOf(res("hu.crt"), res("hu.key.pkcs1.pem"))))
        assertEquals("O=AapTest head unit", subject(id))
    }

    private fun refused(texts: List<String>, contains: String) {
        try {
            HeadUnitPem.identity(HeadUnitPem.parse(texts)); fail("accepted")
        } catch (e: IllegalArgumentException) {
            assertTrue("message '${e.message}' should mention '$contains'", e.message!!.contains(contains))
        }
    }

    @Test fun refusals() {
        refused(listOf(res("phone.crt"), res("hu.key.pem")), "doesn't belong")            // key of another certificate
        refused(listOf(res("hu.crt"), res("hu.key.encrypted.pem")), "password-protected")
        refused(listOf(res("hu.crt")), "no private key")
        refused(listOf(res("hu.key.pem")), "no certificate")
        refused(listOf(res("hu.crt"), res("hu.key.pem"), res("hu.key.pkcs1.pem")), "more than one private key")
    }
}

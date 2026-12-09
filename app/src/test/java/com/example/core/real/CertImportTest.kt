package com.example.core.real

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * M12c: validation tests for the certificate importer. Fixtures are
 * generated with OpenSSL (never real credentials): a valid self-signed
 * PKCS#12, a valid PEM chain and an expired certificate.
 */
class CertImportTest {

    private fun resourceBytes(name: String): ByteArray =
        javaClass.getResourceAsStream("/certs/$name").use { stream ->
            assertNotNull("fixture missing: $name", stream)
            stream!!.readBytes()
        }

    @Test
    fun `parses a valid PKCS12 with private key`() {
        val parsed = CertImport.parsePkcs12(
            resourceBytes("test.p12"),
            "testpass".toCharArray()
        )
        assertTrue(parsed.isPkcs12)
        assertTrue(parsed.hasPrivateKey)
        assertEquals(64, parsed.fingerprintSha256.length)
        assertEquals("SideKick Test Signing", parsed.label)
        assertTrue(parsed.notAfterMs > System.currentTimeMillis())
        assertTrue(parsed.payload.isNotEmpty())
    }

    @Test
    fun `rejects PKCS12 with a wrong password`() {
        try {
            CertImport.parsePkcs12(resourceBytes("test.p12"), "wrong".toCharArray())
            org.junit.Assert.fail("expected BAD_FILE")
        } catch (e: CertImport.CertImportException) {
            assertEquals(CertImport.Reason.BAD_FILE, e.reason)
        }
    }

    @Test
    fun `parses a valid PEM chain without private key`() {
        val parsed = CertImport.parsePemChain(resourceBytes("cert.pem"))
        assertFalse(parsed.isPkcs12)
        assertFalse(parsed.hasPrivateKey)
        assertEquals("SideKick Test Signing", parsed.label)
    }

    @Test
    fun `rejects an expired certificate`() {
        try {
            CertImport.parsePemChain(resourceBytes("expired.pem"))
            org.junit.Assert.fail("expected EXPIRED")
        } catch (e: CertImport.CertImportException) {
            assertEquals(CertImport.Reason.EXPIRED, e.reason)
        }
    }

    @Test
    fun `rejects garbage input`() {
        // Non-PEM/non-DER bytes are rejected, but WHICH rejection depends
        // on the active X.509 provider (some throw -> BAD_FILE, some
        // return an empty list -> NO_CERT). Both map to honest user
        // errors, so the test only requires "import rejected".
        try {
            CertImport.parsePemChain("not a certificate".toByteArray())
            org.junit.Assert.fail("expected rejection")
        } catch (e: CertImport.CertImportException) {
            assertTrue(
                "unexpected reason: ${e.reason}",
                e.reason == CertImport.Reason.BAD_FILE ||
                    e.reason == CertImport.Reason.NO_CERT
            )
        }
    }
}
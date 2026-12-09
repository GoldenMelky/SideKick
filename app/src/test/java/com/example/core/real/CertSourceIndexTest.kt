package com.example.core.real

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * M14: unit tests for the lenient certificate-source parsers
 * (GitHub tree API + community JSON index).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class CertSourceIndexTest {

    @Test
    fun `github tree lists p12 blobs with encoded raw urls`() {
        val json = """
            {
              "tree": [
                { "path": "HSBC Bank plc", "type": "tree" },
                { "path": "HSBC Bank plc/HSBC Bank plc.p12", "type": "blob" },
                { "path": "HSBC Bank plc/password.txt", "type": "blob" },
                { "path": "HSBC Bank plc/HSBC.mobileprovision", "type": "blob" },
                { "path": ".github/workflows/check.yml", "type": "blob" }
              ]
            }
        """.trimIndent()
        val certs = CertSourceIndex.parseGithubTree(json, "NexSideloading", "certificates")
        assertEquals(1, certs.size)
        val cert = certs[0]
        assertEquals("HSBC Bank plc/HSBC Bank plc.p12", cert.id)
        assertEquals("HSBC Bank plc", cert.label)
        assertEquals(
            "https://raw.githubusercontent.com/NexSideloading/certificates/HEAD/" +
                "HSBC%20Bank%20plc/HSBC%20Bank%20plc.p12",
            cert.downloadUrl
        )
        assertEquals(
            "https://raw.githubusercontent.com/NexSideloading/certificates/HEAD/" +
                "HSBC%20Bank%20plc/password.txt",
            cert.passwordUrl
        )
    }

    @Test
    fun `github tree without tree array throws`() {
        try {
            CertSourceIndex.parseGithubTree("""{"truncated": false}""", "o", "r")
            fail("expected IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            // honest bad-format signal
        }
    }

    @Test
    fun `github tree without p12 yields empty list`() {
        val certs = CertSourceIndex.parseGithubTree("""{"tree": []}""", "o", "r")
        assertTrue(certs.isEmpty())
    }

    @Test
    fun `json index object with snake case keys`() {
        val json = """
            {
              "certificates": [
                {
                  "name": "China Telecom (product)",
                  "p12_url": "https://example.com/cert.p12",
                  "password_file": "https://example.com/password.txt",
                  "sha256": "abc123",
                  "not_after": 1893427200
                },
                { "name": "no url entry" }
              ]
            }
        """.trimIndent()
        val certs = CertSourceIndex.parse(json)
        assertEquals(1, certs.size)
        val cert = certs[0]
        assertEquals("China Telecom (product)", cert.label)
        assertEquals("https://example.com/cert.p12", cert.downloadUrl)
        assertEquals("https://example.com/password.txt", cert.passwordUrl)
        assertEquals("abc123", cert.sha256)
        assertEquals(1893427200_000L, cert.notAfterMs) // epoch seconds -> ms
    }

    @Test
    fun `json index top level array with label fallback`() {
        val json = """
            [
              { "url": "https://example.com/files/MyCert.p12" }
            ]
        """.trimIndent()
        val certs = CertSourceIndex.parse(json)
        assertEquals(1, certs.size)
        assertEquals("MyCert", certs[0].label)
        assertEquals("", certs[0].passwordUrl)
    }

    @Test
    fun `literal password key is not accepted`() {
        val json = """
            { "data": [ { "url": "https://example.com/a.p12", "password": "secret" } ] }
        """.trimIndent()
        val certs = CertSourceIndex.parse(json)
        assertEquals(1, certs.size)
        // Secrets never travel through the index: only password URLs.
        assertEquals("", certs[0].passwordUrl)
    }

    @Test
    fun `missing certificate array throws`() {
        try {
            CertSourceIndex.parse("""{"hello": "world"}""")
            fail("expected IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            // honest bad-format signal
        }
    }
}

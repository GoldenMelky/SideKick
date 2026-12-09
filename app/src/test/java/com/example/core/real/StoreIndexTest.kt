package com.example.core.real

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * M13: parser tests for the community repo index dialects. The fixtures
 * mirror the shapes seen in the wild (AltStore-style objects, bare arrays,
 * snake_case keys); malformed documents must fail loudly, single bad
 * entries must be skipped.
 *
 * Runs on Robolectric because the parser uses org.json, which in plain
 * JVM unit tests is the "not mocked" android.jar stub.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class StoreIndexTest {

    @Test
    fun `altstore style object with apps array`() {
        val json = """
            {
              "name": "Community Repo",
              "apps": [
                {
                  "name": "Delta",
                  "bundleIdentifier": "com.example.delta",
                  "version": "1.2.3",
                  "downloadURL": "https://example.com/delta.ipa",
                  "iconURL": "https://example.com/delta.png",
                  "sha256": "ABC123",
                  "size": 20480
                }
              ]
            }
        """.trimIndent()
        val apps = StoreIndex.parse(json)
        assertEquals(1, apps.size)
        val app = apps[0]
        assertEquals("Delta", app.name)
        assertEquals("com.example.delta", app.bundleId)
        assertEquals("1.2.3", app.version)
        assertEquals("https://example.com/delta.ipa", app.downloadUrl)
        assertEquals("https://example.com/delta.png", app.iconUrl)
        assertEquals("ABC123", app.sha256)
        assertEquals(20480L, app.sizeBytes)
    }

    @Test
    fun `top level array with snake case keys`() {
        val json = """
            [
              {
                "title": "Bravo",
                "bundle_id": "com.example.bravo",
                "short_version": "2.0",
                "download_url": "https://example.com/bravo.ipa",
                "checksum": "deadbeef",
                "file_size": 512
              }
            ]
        """.trimIndent()
        val apps = StoreIndex.parse(json)
        assertEquals(1, apps.size)
        assertEquals("Bravo", apps[0].name)
        assertEquals("com.example.bravo", apps[0].bundleId)
        assertEquals("2.0", apps[0].version)
        assertEquals("deadbeef", apps[0].sha256)
        assertEquals(512L, apps[0].sizeBytes)
        assertEquals("", apps[0].iconUrl)
    }

    @Test
    fun `data key is accepted as app array`() {
        val json = """{"data": [{"name": "X", "url": "https://example.com/x.ipa"}]}"""
        val apps = StoreIndex.parse(json)
        assertEquals(1, apps.size)
        assertEquals("https://example.com/x.ipa", apps[0].downloadUrl)
    }

    @Test
    fun `entries without usable download url are skipped`() {
        val json = """
            {
              "apps": [
                {"name": "NoUrl"},
                {"name": "Ftp", "downloadURL": "ftp://example.com/x.ipa"},
                {"name": "Good", "downloadURL": "https://example.com/good.ipa"}
              ]
            }
        """.trimIndent()
        val apps = StoreIndex.parse(json)
        assertEquals(1, apps.size)
        assertEquals("Good", apps[0].name)
    }

    @Test
    fun `missing name falls back to bundle id`() {
        val json = """{"apps": [{"bundleIdentifier": "com.example.nameless",
            "downloadURL": "https://example.com/n.ipa"}]}"""
        val apps = StoreIndex.parse(json)
        assertEquals("com.example.nameless", apps[0].name)
    }

    @Test
    fun `object without app array throws`() {
        assertThrows(IllegalArgumentException::class.java) {
            StoreIndex.parse("""{"hello": "world"}""")
        }
    }

    @Test
    fun `garbage input throws`() {
        assertThrows(IllegalArgumentException::class.java) {
            StoreIndex.parse("this is not json at all")
        }
        assertThrows(IllegalArgumentException::class.java) {
            StoreIndex.parse("")
        }
    }

    @Test
    fun `empty app array is valid and empty`() {
        val apps = StoreIndex.parse("""{"apps": []}""")
        assertTrue(apps.isEmpty())
    }
}

package com.example.core.real

import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.core.AppStatus
import com.example.core.IpaEdits
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipInputStream
import kotlin.math.roundToInt

/**
 * On-device verification of the M3 IPA library against the real Rust core:
 * import, edit, reset, delete, the free-account active limit and the
 * persistence of the library across restarts.
 *
 * The IPAs are synthetic ([IpaTestFixtures]), so the whole Kotlin -> FFI ->
 * Rust pipeline runs without an Apple account or a paired iPad.
 */
@RunWith(AndroidJUnit4::class)
class RealSideloadCoreIpaTest {

    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext

    /** App ids created by the running test, removed in the finally blocks. */
    private val created = mutableListOf<String>()

    @Test
    fun importEditResetAndDelete() = runBlocking {
        val core = RealSideloadCore(context)
        val source = IpaTestFixtures.syntheticIpa(context, "Demo", "com.example.demo")
        val originalDigest = digestOf(source)

        val imported = core.importIpa(Uri.fromFile(source)).getOrThrow()
        created += imported.id
        assertEquals("Demo App", imported.displayName)
        assertEquals("com.example.demo", imported.bundleId)
        assertEquals("com.example.demo", imported.originalBundleId)
        assertEquals("1.0", imported.version)
        assertEquals("1", imported.buildNumber)
        assertEquals("15.0", imported.minIosVersion)
        assertEquals(AppStatus.UNSIGNED, imported.status)
        assertFalse(imported.isActive)
        // The size is the copied file's, rounded to one decimal (a synthetic
        // IPA is smaller than 0.05 MB, so the value itself can be 0.0).
        assertEquals(expectedMb(source), imported.sizeMb, 0f)

        // The picked document is copied into app-private storage and the
        // largest icon is extracted as a PNG Android can decode.
        val dir = libraryDir(imported.id)
        assertTrue(File(dir, "original.ipa").isFile)
        assertArrayEquals(originalDigest, digestOf(File(dir, "original.ipa")))
        assertNotNull(imported.iconUri)
        val icon = imported.iconUri!!.let { uri ->
            context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
        }
        assertNotNull("the extracted icon must be readable", icon)
        assertNotNull(
            "the extracted icon must decode as a PNG",
            BitmapFactory.decodeByteArray(icon!!, 0, icon.size)
        )
        assertTrue(libraryJson().contains(imported.id))

        val edits = IpaEdits(
            displayName = "Renamed App",
            bundleId = "com.example.renamed",
            autoGenerateBundleId = false,
            version = "2.0",
            buildNumber = "7",
            iconUri = Uri.fromFile(customIcon()),
            minIosVersion = "16.4",
            removeExtensions = true,
            removeDeviceLimit = true,
            enableFileSharing = true,
            forceDebugMode = false,
            extraEntitlements = ""
        )
        val edited = core.editIpa(imported.id, edits).getOrThrow()
        assertEquals("Renamed App", edited.displayName)
        assertEquals("com.example.renamed", edited.bundleId)
        assertEquals("com.example.demo", edited.originalBundleId)
        assertEquals("2.0", edited.version)
        assertEquals("7", edited.buildNumber)
        assertEquals("16.4", edited.minIosVersion)
        assertTrue(edited.removeExtensions)
        assertTrue(edited.removeDeviceLimit)
        assertTrue(edited.enableFileSharing)

        // The original is never modified: the edit lands in edited.ipa.
        assertArrayEquals(originalDigest, digestOf(File(dir, "original.ipa")))
        val editedFile = File(dir, "edited.ipa")
        assertTrue(editedFile.isFile)
        val entries = zipEntryNames(editedFile)
        assertTrue(entries.contains("Payload/Demo.app/Info.plist"))
        assertTrue(entries.contains("Payload/Demo.app/Assets.car"))
        assertFalse(
            "PlugIns must be dropped when removeExtensions is on",
            entries.any { it.startsWith("Payload/Demo.app/PlugIns/") }
        )
        val plist = String(readEntry(editedFile, "Payload/Demo.app/Info.plist")!!)
        assertTrue(plist.contains("com.example.renamed"))
        assertTrue(plist.contains("Renamed App"))
        assertFalse(plist.contains("UISupportedDevices"))
        assertTrue(plist.contains("UIFileSharingEnabled"))
        assertTrue(plist.contains("LSSupportsOpeningDocumentsInPlace"))
        // The reported size follows the rebuilt archive, not the original.
        assertEquals(expectedMb(editedFile), edited.sizeMb, 0f)

        val restored = core.resetAppToOriginal(imported.id).getOrThrow()
        assertEquals("Demo App", restored.displayName)
        assertEquals("com.example.demo", restored.bundleId)
        assertEquals("1.0", restored.version)
        assertFalse(File(dir, "edited.ipa").exists())
        assertArrayEquals(originalDigest, digestOf(File(dir, "original.ipa")))

        core.deleteApp(imported.id).getOrThrow()
        created -= imported.id
        assertFalse(dir.exists())
        assertFalse(libraryJson().contains(imported.id))
    }

    @Test
    fun freeAccountRejectsTheFourthActiveApp() = runBlocking {
        val core = RealSideloadCore(context)
        try {
            val apps = (1..4).map { index ->
                val source = IpaTestFixtures.syntheticIpa(context, "App$index", "com.example.app$index")
                core.importIpa(Uri.fromFile(source)).getOrThrow().also { created += it.id }
            }

            apps.take(3).forEach { core.setAppActive(it.id, true).getOrThrow() }
            assertEquals(3, core.apps.value.count { it.isActive })

            val fourth = core.setAppActive(apps[3].id, true)
            assertTrue("the fourth app must be refused", fourth.isFailure)
            val message = fourth.exceptionOrNull()?.message.orEmpty()
            assertTrue(
                "the message must explain the free limit, was: $message",
                message.contains("3") && message.contains("gratuito")
            )
            assertEquals(3, core.apps.value.count { it.isActive })

            // Deactivating one frees a slot.
            core.setAppActive(apps[0].id, false).getOrThrow()
            core.setAppActive(apps[3].id, true).getOrThrow()
            assertEquals(3, core.apps.value.count { it.isActive })
        } finally {
            cleanup(core)
        }
    }

    @Test
    fun librarySurvivesARestart() = runBlocking {
        val first = RealSideloadCore(context)
        try {
            val source = IpaTestFixtures.syntheticIpa(context, "Persist", "com.example.persist")
            val imported = first.importIpa(Uri.fromFile(source)).getOrThrow()
            created += imported.id

            // A second instance reads library.json from disk at startup.
            val restarted = RealSideloadCore(context)
            val restored = withTimeout(15_000) {
                var app = restarted.apps.value.firstOrNull { it.id == imported.id }
                while (app == null) {
                    delay(50)
                    app = restarted.apps.value.firstOrNull { it.id == imported.id }
                }
                app
            }
            assertEquals(imported.displayName, restored.displayName)
            assertEquals(imported.bundleId, restored.bundleId)
            assertEquals(imported.version, restored.version)
            assertEquals(imported.iconUri, restored.iconUri)
        } finally {
            cleanup(first)
        }
    }

    @Test
    fun rejectsAFileThatIsNotAnIpa() = runBlocking {
        val core = RealSideloadCore(context)
        val junk = File(context.cacheDir, "junk.ipa").apply { writeText("not a zip") }

        val result = core.importIpa(Uri.fromFile(junk))
        assertTrue("a non-IPA must fail", result.isFailure)
        val message = result.exceptionOrNull()?.message.orEmpty()
        assertTrue("the user must get an Italian message, was: $message", message.contains("IPA"))
        assertFalse("nothing may be added to the library", libraryJson().contains("junk"))
    }

    private suspend fun cleanup(core: RealSideloadCore) {
        created.forEach { core.deleteApp(it) }
        created.clear()
    }

    private fun customIcon(): File =
        File(context.cacheDir, "custom-icon.png")
            .apply { writeBytes(IpaTestFixtures.png(128, 128, 210, 40, 40)) }

    private fun libraryJson(): String =
        File(context.filesDir, "ipas/library.json").takeIf { it.isFile }?.readText() ?: ""

    private fun libraryDir(appId: String): File = File(context.filesDir, "ipas/$appId")

    private fun digestOf(file: File): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(file.readBytes())

    /** Same rounding the core applies to `size_bytes`. */
    private fun expectedMb(file: File): Float =
        ((file.length() / (1024.0 * 1024.0)) * 10.0).roundToInt() / 10f

    private fun zipEntryNames(file: File): List<String> {
        val names = mutableListOf<String>()
        ZipInputStream(file.inputStream()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                names += entry.name
            }
        }
        return names
    }

    private fun readEntry(file: File, name: String): ByteArray? =
        ZipInputStream(file.inputStream()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: return@use null
                if (entry.name == name) return@use zip.readBytes()
            }
            @Suppress("UNREACHABLE_CODE") null
        }
}

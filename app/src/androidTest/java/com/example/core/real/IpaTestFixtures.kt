package com.example.core.real

import android.content.Context
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Builds the synthetic IPAs used by the instrumented tests. Everything here
 * is generated: no copyrighted app content in the repository.
 *
 * The plists are XML with Apple's DOCTYPE, like real exported Info.plists.
 */
internal object IpaTestFixtures {

    /** A `.app` bundle with an icon, a widget extension and an Assets.car. */
    fun syntheticIpa(context: Context, appName: String, bundleId: String): File {
        val file = File(context.cacheDir, "$appName-$bundleId.ipa")
        ZipOutputStream(file.outputStream()).use { zip ->
            zip.entry("Payload/$appName.app/Info.plist", infoPlist(appName, bundleId))
            zip.entry("Payload/$appName.app/AppIcon60x60@2x.png", png(64, 64, 200, 10, 10))
            zip.entry("Payload/$appName.app/PlugIns/Widget.appex/Info.plist", widgetPlist(bundleId))
            zip.entry("Payload/$appName.app/PlugIns/Widget.appex/Widget", "binary")
            zip.entry("Payload/$appName.app/Assets.car", "asset")
        }
        return file
    }

    /** Encodes an opaque RGB PNG without any third-party dependency. */
    fun png(width: Int, height: Int, r: Int, g: Int, b: Int): ByteArray {
        val out = ByteArrayOutputStream()
        fun chunk(kind: String, data: ByteArray) {
            val type = kind.toByteArray()
            val crc = CRC32().apply {
                update(type)
                update(data)
            }.value
            out.write(intBytes(data.size))
            out.write(type)
            out.write(data)
            out.write(intBytes(crc.toInt()))
        }
        out.write(byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10))
        val ihdr = ByteBuffer.allocate(13)
            .putInt(width)
            .putInt(height)
            .put(8.toByte())
            .put(6.toByte())
            .put(0.toByte())
            .put(0.toByte())
            .put(0.toByte())
        chunk("IHDR", ihdr.array())

        val row = ByteArray(1 + width * 4)
        for (x in 0 until width) {
            row[1 + x * 4] = r.toByte()
            row[2 + x * 4] = g.toByte()
            row[3 + x * 4] = b.toByte()
            row[4 + x * 4] = 255.toByte()
        }
        val raw = ByteArrayOutputStream()
        repeat(height) { raw.write(row) }
        val deflater = Deflater()
        deflater.setInput(raw.toByteArray())
        deflater.finish()
        val buffer = ByteArray(16 * 1024)
        val compressed = ByteArrayOutputStream()
        while (!deflater.finished()) {
            val read = deflater.deflate(buffer)
            compressed.write(buffer, 0, read)
        }
        deflater.end()
        chunk("IDAT", compressed.toByteArray())
        chunk("IEND", ByteArray(0))
        return out.toByteArray()
    }

    private fun intBytes(value: Int): ByteArray = ByteBuffer.allocate(4).putInt(value).array()

    private fun ZipOutputStream.entry(name: String, text: String) {
        putNextEntry(ZipEntry(name))
        write(text.toByteArray())
        closeEntry()
    }

    private fun ZipOutputStream.entry(name: String, bytes: ByteArray) {
        putNextEntry(ZipEntry(name))
        write(bytes)
        closeEntry()
    }

    private fun infoPlist(appName: String, bundleId: String): String = """
        <?xml version="1.0" encoding="UTF-8"?>
        <!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
        <plist version="1.0">
        <dict>
          <key>CFBundleDisplayName</key><string>$appName App</string>
          <key>CFBundleName</key><string>$appName</string>
          <key>CFBundleIdentifier</key><string>$bundleId</string>
          <key>CFBundleShortVersionString</key><string>1.0</string>
          <key>CFBundleVersion</key><string>1</string>
          <key>MinimumOSVersion</key><string>15.0</string>
          <key>UISupportedDevices</key>
          <array><string>iPhone14,2</string></array>
          <key>CFBundleIcons</key>
          <dict>
            <key>CFBundlePrimaryIcon</key>
            <dict>
              <key>CFBundleIconFiles</key>
              <array><string>AppIcon60x60</string></array>
            </dict>
          </dict>
        </dict>
        </plist>
    """.trimIndent()

    private fun widgetPlist(bundleId: String): String = """
        <?xml version="1.0" encoding="UTF-8"?>
        <!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
        <plist version="1.0">
        <dict>
          <key>CFBundleIdentifier</key><string>$bundleId.widget</string>
          <key>WKCompanionAppBundleIdentifier</key><string>$bundleId</string>
        </dict>
        </plist>
    """.trimIndent()
}

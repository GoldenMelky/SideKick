package com.example.core.real

import org.json.JSONArray
import org.json.JSONObject

/**
 * M13: lenient parser for the JSON app indexes published by community
 * repositories (AltStore / Scarlet / esign style). Real repos differ in
 * shape and key naming, so we accept:
 *
 *  - a top-level array of app objects;
 *  - an object whose "apps", "data", "results" or "items" key holds the
 *    array.
 *
 * Per app, each field matches the first non-empty key among a list of
 * camelCase/snake_case variants. Entries without a usable http(s) download
 * URL are skipped; if the document holds no app array at all, [parse]
 * throws [IllegalArgumentException] (an honest "bad format" signal).
 */
object StoreIndex {

    /** One app entry, normalized across index dialects. */
    data class ParsedApp(
        val name: String,
        val version: String,
        val bundleId: String,
        val iconUrl: String,
        val downloadUrl: String,
        val sha256: String,
        val sizeBytes: Long
    )

    private val APP_ARRAY_KEYS = listOf("apps", "data", "results", "items")
    private val NAME_KEYS = listOf("name", "title", "display_name", "displayName")
    private val VERSION_KEYS = listOf("version", "ver", "shortVersion", "short_version")
    private val BUNDLE_KEYS = listOf("bundleIdentifier", "bundleId", "bundle_id", "identifier")
    private val ICON_KEYS = listOf("iconURL", "iconUrl", "icon_url", "icon")
    private val DOWNLOAD_KEYS = listOf("downloadURL", "downloadUrl", "download_url", "url")
    private val SHA_KEYS = listOf("sha256", "sha256Sum", "sha256_sum", "checksum", "hash")
    private val SIZE_KEYS = listOf("size", "sizeBytes", "size_bytes", "fileSize", "file_size")

    /**
     * Parses the index. Throws [IllegalArgumentException] when the document
     * holds no app array (malformed JSON included); individual malformed
     * entries are skipped, never fatal.
     */
    fun parse(json: String): List<ParsedApp> {
        val trimmed = json.trim()
        if (trimmed.isEmpty()) throw IllegalArgumentException("indice vuoto")
        val array: JSONArray = try {
            if (trimmed.startsWith("[")) {
                JSONArray(trimmed)
            } else {
                val obj = JSONObject(trimmed)
                APP_ARRAY_KEYS.firstNotNullOfOrNull { obj.optJSONArray(it) }
                    ?: throw IllegalArgumentException("nessun array di app nell'oggetto")
            }
        } catch (e: IllegalArgumentException) {
            throw e
        } catch (t: Throwable) {
            throw IllegalArgumentException("JSON non valido", t)
        }
        val out = ArrayList<ParsedApp>(array.length())
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val downloadUrl = firstString(obj, DOWNLOAD_KEYS)
            if (!downloadUrl.startsWith("http://", ignoreCase = true) &&
                !downloadUrl.startsWith("https://", ignoreCase = true)
            ) {
                continue // entry without a usable download URL: skip honestly
            }
            val bundleId = firstString(obj, BUNDLE_KEYS)
            val name = firstString(obj, NAME_KEYS).ifEmpty {
                bundleId.ifEmpty { "App" }
            }
            out += ParsedApp(
                name = name,
                version = firstString(obj, VERSION_KEYS),
                bundleId = bundleId,
                iconUrl = firstString(obj, ICON_KEYS),
                downloadUrl = downloadUrl,
                sha256 = firstString(obj, SHA_KEYS),
                sizeBytes = firstLong(obj, SIZE_KEYS)
            )
        }
        return out
    }

    /** First non-blank string value among [keys], trimmed; "" when none. */
    private fun firstString(obj: JSONObject, keys: List<String>): String {
        for (key in keys) {
            val value = obj.optString(key)
            if (value.isNotBlank()) return value.trim()
        }
        return ""
    }

    /** First positive long among [keys]; 0 when absent or non-numeric. */
    private fun firstLong(obj: JSONObject, keys: List<String>): Long {
        for (key in keys) {
            if (!obj.has(key)) continue
            val value = obj.optLong(key, 0L)
            if (value > 0L) return value
        }
        return 0L
    }
}

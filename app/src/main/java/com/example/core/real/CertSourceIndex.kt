package com.example.core.real

import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

/**
 * M14: lenient parsers for the two remote enterprise-certificate source
 * dialects (no default sources: the user registers them, like M13).
 *
 *  1. GitHub repository — the tree API document
 *     (`git/trees/HEAD?recursive=1`). Every `*.p12` blob becomes an entry;
 *     the p12 password is expected in the sibling `password.txt` file
 *     (the NexSideloading/certificates convention).
 *
 *  2. JSON index — a top-level array of certificate objects, or an object
 *     whose "certificates", "certs", "data", "items" or "results" key holds
 *     the array. Each field matches the first non-empty key among
 *     camelCase/snake_case variants; entries without a usable http(s) p12
 *     URL are skipped. If the document holds no certificate array at all,
 *     [parse] throws [IllegalArgumentException] (an honest "bad format"
 *     signal, same spirit as [StoreIndex]).
 *
 * Literal passwords are never accepted in any dialect: a secret must not
 * travel through the index model, only a password URL.
 */
object CertSourceIndex {

    /** One remote certificate entry, normalized across source dialects. */
    data class ParsedCert(
        val id: String,
        val label: String,
        val downloadUrl: String,
        val passwordUrl: String,
        val sha256: String,
        val notAfterMs: Long
    )

    /**
     * Parses a GitHub tree API document. [owner]/[repo] build the raw
     * download URLs (raw.githubusercontent.com, branch HEAD). A document
     * without a "tree" array throws [IllegalArgumentException]; a tree
     * without any p12 simply yields an empty list.
     */
    fun parseGithubTree(json: String, owner: String, repo: String): List<ParsedCert> {
        val tree = try {
            JSONObject(json).optJSONArray("tree")
        } catch (t: Throwable) {
            throw IllegalArgumentException("GitHub tree: no JSON object", t)
        } ?: throw IllegalArgumentException("GitHub tree: missing 'tree' array")
        val base = "https://raw.githubusercontent.com/$owner/$repo/HEAD/"
        val out = ArrayList<ParsedCert>(tree.length())
        for (i in 0 until tree.length()) {
            val obj = tree.optJSONObject(i) ?: continue
            if (obj.optString("type") != "blob") continue
            val path = obj.optString("path")
            if (!path.endsWith(".p12", ignoreCase = true)) continue
            val dir = path.substringBeforeLast('/', "")
            val file = path.substringAfterLast('/')
            // Label = the owning directory (the org folder); root-level
            // files fall back to the file name without extension.
            val label = dir.ifEmpty { file.substringBeforeLast('.', file) }
            out += ParsedCert(
                id = path,
                label = label,
                downloadUrl = base + encodePath(path),
                passwordUrl = if (dir.isEmpty()) "" else base + encodePath(dir) + "/password.txt",
                sha256 = "",
                notAfterMs = 0L
            )
        }
        return out
    }

    /**
     * Parses a community JSON index. Accepts the documented shapes; unknown
     * fields are ignored, malformed entries are skipped. Expiry keys are
     * interpreted as epoch seconds (values below 10^11) or milliseconds;
     * ISO-8601 strings are not parsed (notAfterMs stays 0 = unknown).
     */
    fun parse(json: String): List<ParsedCert> {
        val arr: JSONArray = try {
            val root = JSONObject(json)
            root.optJSONArray("certificates")
                ?: root.optJSONArray("certs")
                ?: root.optJSONArray("data")
                ?: root.optJSONArray("items")
                ?: root.optJSONArray("results")
                ?: throw IllegalArgumentException("JSON index: no certificate array")
        } catch (e: IllegalArgumentException) {
            throw e
        } catch (t: Throwable) {
            // Not an object: maybe a top-level array.
            JSONArray(json)
        }
        val out = ArrayList<ParsedCert>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val download = firstString(
                obj,
                listOf("url", "download", "download_url", "p12", "p12_url", "downloadUrl", "file")
            )
            if (!download.startsWith("http://", ignoreCase = true) &&
                !download.startsWith("https://", ignoreCase = true)
            ) {
                continue // No usable p12 URL: skip the entry.
            }
            val label = firstString(
                obj,
                listOf("name", "label", "title", "common_name", "cn", "organization", "org")
            ).ifEmpty {
                download.substringAfterLast('/').substringBeforeLast('.', "")
            }
            val expiry = firstLong(
                obj,
                listOf("notAfter", "not_after", "expires", "expires_at", "expiry", "valid_to", "validTo")
            )
            out += ParsedCert(
                id = download,
                label = label,
                downloadUrl = download,
                passwordUrl = firstString(
                    obj,
                    listOf("password_url", "passwordUrl", "password_file", "passwordFile", "p12_password_url")
                ),
                sha256 = firstString(obj, listOf("sha256", "sha", "checksum", "hash")),
                // Epoch seconds look far below any millisecond timestamp.
                notAfterMs = if (expiry in 1 until 100_000_000_000L) expiry * 1000 else expiry
            )
        }
        return out
    }

    /** Percent-encodes each path segment (spaces become %20, not '+'). */
    private fun encodePath(path: String): String =
        path.split('/').joinToString("/") { seg ->
            URLEncoder.encode(seg, "UTF-8").replace("+", "%20")
        }

    private fun firstString(obj: JSONObject, keys: List<String>): String {
        for (k in keys) {
            val v = obj.optString(k, "").trim()
            if (v.isNotEmpty()) return v
        }
        return ""
    }

    private fun firstLong(obj: JSONObject, keys: List<String>): Long {
        for (k in keys) {
            when (val v = obj.opt(k)) {
                is Number -> return v.toLong()
                is String -> v.trim().toLongOrNull()?.let { return it }
                else -> {}
            }
        }
        return 0L
    }
}

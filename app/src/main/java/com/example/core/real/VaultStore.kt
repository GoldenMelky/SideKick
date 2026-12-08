package com.example.core.real

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import com.example.core.real.uniffi.VaultBridge
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Keystore-encrypted key/value store backing the UniFFI `VaultBridge`
 * callback (M4.3): isideload's `SideloadingStorage` ends up here, one
 * AES-256-GCM encrypted file per storage key under `secure/vault/`.
 *
 * The critical payload is the code-signing private key (PKCS#8 DER, stored
 * under `{sha256(email)}/key`): it must NEVER sit in plaintext on disk.
 * File format matches [SessionVault]: `[version:1][iv:12][ciphertext + GCM
 * tag]`, written atomically (temp file + rename).
 *
 * Keys arrive from Rust as isideload storage keys (`{hex}/key`,
 * `anisette_state`); they are mapped to relative paths after strict
 * per-segment sanitization (traversal is rejected, not mangled, so the
 * mapping stays injective). Values cross the FFI boundary base64-encoded
 * (isideload's `store_data` convention) and are stored decoded.
 *
 * The callback MUST NEVER throw (JNA): every failure is caught, logged
 * without the value, and reported as `null` / `false` to Rust.
 *
 * COMPILES-ONLY: the Keystore cannot be exercised in unit tests (same as
 * [SessionVault]); the storage contract is tested Rust-side (`vault.rs`).
 */
class VaultStore(appContext: Context) : VaultBridge {

    private val root = File(appContext.filesDir, "secure/vault")

    /** Returns the stored value (base64) or null when absent/unreadable. */
    override fun vaultRead(key: String): String? {
        val file = pathFor(key) ?: run {
            Log.w(TAG, "chiave vault non valida (lettura)")
            return null
        }
        if (!file.exists()) return null
        return try {
            val raw = file.readBytes()
            if (raw.isEmpty() || raw[0] != VERSION || raw.size < 1 + IV_LENGTH + TAG_LENGTH) {
                Log.w(TAG, "file vault malformato; scartato")
                return null
            }
            val iv = raw.copyOfRange(1, 1 + IV_LENGTH)
            val ciphertext = raw.copyOfRange(1 + IV_LENGTH, raw.size)
            val cipher = Cipher.getInstance(TRANSFORMATION).apply {
                init(
                    Cipher.DECRYPT_MODE,
                    getOrCreateKey(),
                    GCMParameterSpec(TAG_LENGTH * Byte.SIZE_BITS, iv)
                )
            }
            Base64.encodeToString(cipher.doFinal(ciphertext), Base64.NO_WRAP)
        } catch (t: Throwable) {
            // Wrong key (e.g. after a reinstall) or tampered file: the only
            // honest outcome is "absent". Never log contents.
            Log.w(TAG, "decrittura vault fallita; chiave trattata come assente (${t.javaClass.simpleName})")
            null
        }
    }

    /** Stores [value] (base64; empty = delete). False on any failure. */
    override fun vaultWrite(key: String, value: String): Boolean {
        val file = pathFor(key) ?: run {
            Log.w(TAG, "chiave vault non valida (scrittura)")
            return false
        }
        return try {
            if (value.isEmpty()) {
                // isideload's default delete(): remove the file entirely.
                !file.exists() || file.delete()
            } else {
                val plaintext = Base64.decode(value, Base64.NO_WRAP)
                val cipher = Cipher.getInstance(TRANSFORMATION).apply {
                    init(Cipher.ENCRYPT_MODE, getOrCreateKey())
                }
                val ciphertext = cipher.doFinal(plaintext)
                val iv = cipher.iv ?: error("GCM cipher without IV")
                val out = ByteArray(1 + iv.size + ciphertext.size)
                out[0] = VERSION
                System.arraycopy(iv, 0, out, 1, iv.size)
                System.arraycopy(ciphertext, 0, out, 1 + iv.size, ciphertext.size)
                file.parentFile?.mkdirs()
                val tmp = File(file.parentFile, "${file.name}.tmp")
                tmp.writeBytes(out)
                if (!tmp.renameTo(file)) {
                    tmp.delete()
                    error("cannot move the vault file into place")
                }
                true
            }
        } catch (t: Throwable) {
            Log.e(TAG, "scrittura vault fallita (${t.javaClass.simpleName})")
            false
        }
    }

    /** Maps a storage key to its file path, rejecting traversal-ish keys. */
    private fun pathFor(key: String): File? {
        if (key.isEmpty()) return null
        val parts = key.split('/')
        if (parts.any { !SAFE_SEGMENT_RE.matches(it) || it == "." || it == ".." }) {
            return null
        }
        return File(root, key)
    }

    private fun getOrCreateKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = keyStore.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry
        if (existing != null) return existing.secretKey
        val generator =
            KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                // No biometric gate: cold-start restore must work without a
                // prompt (same trade-off as SessionVault).
                .setUserAuthenticationRequired(false)
                .build()
        )
        return generator.generateKey()
    }

    private companion object {
        const val TAG = "SideKickCore"
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val ALIAS = "sidekick_vault_key"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val VERSION: Byte = 1
        const val IV_LENGTH = 12
        const val TAG_LENGTH = 16
        val SAFE_SEGMENT_RE = Regex("[A-Za-z0-9._-]+")
    }
}
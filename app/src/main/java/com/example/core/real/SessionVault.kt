package com.example.core.real

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Encrypts the opaque Apple session blob at rest with an Android Keystore
 * AES-256-GCM key (the blob contains the session record from Apple: never
 * shown to the UI, never logged).
 *
 * File layout: `[version:1][iv:12][ciphertext + GCM tag]`, written
 * atomically (temp file + rename). No user-authentication requirement:
 * the app must restore the session on cold start without a biometric
 * prompt (documented trade-off in `docs/PROGRESS.md`; the file stays
 * app-private 0600-equivalent through Android's per-app sandbox).
 *
 * COMPILES-ONLY: the Keystore cannot be exercised in unit tests; the blob
 * format round-trip is tested Rust-side (`session_blob` tests).
 */
class SessionVault(private val file: File) {

    /** Legacy single-account location: `secure/account.session`. */
    constructor(appContext: Context) :
        this(File(appContext.filesDir, "secure/account.session"))

    /** Encrypts and stores [plaintext]; throws on any Keystore/IO failure. */
    @Throws(Exception::class)
    fun save(plaintext: ByteArray) {
        file.parentFile?.mkdirs()
        val cipher = Cipher.getInstance(TRANSFORMATION).apply {
            init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        }
        val ciphertext = cipher.doFinal(plaintext)
        val iv = cipher.iv ?: error("GCM cipher without IV")
        val out = ByteArray(1 + iv.size + ciphertext.size)
        out[0] = VERSION
        System.arraycopy(iv, 0, out, 1, iv.size)
        System.arraycopy(ciphertext, 0, out, 1 + iv.size, ciphertext.size)
        // Atomic write: a crash mid-write must not leave a half session.
        val tmp = File(file.parentFile, "${file.name}.tmp")
        tmp.writeBytes(out)
        if (!tmp.renameTo(file)) {
            tmp.delete()
            error("cannot move the session file into place")
        }
    }

    /**
     * Returns the stored blob, or null when nothing is stored. A corrupt
     * or truncated file is discarded (the user signs in again); the file
     * contents are never logged.
     */
    @Throws(Exception::class)
    fun load(): ByteArray? {
        if (!file.exists()) return null
        val raw = runCatching { file.readBytes() }.getOrElse {
            Log.w(TAG, "session file unreadable; discarding")
            clear()
            return null
        }
        if (raw[0] != VERSION || raw.size < 1 + IV_LENGTH + TAG_LENGTH) {
            Log.w(TAG, "session file malformed; discarding")
            clear()
            return null
        }
        return try {
            val iv = raw.copyOfRange(1, 1 + IV_LENGTH)
            val ciphertext = raw.copyOfRange(1 + IV_LENGTH, raw.size)
            val cipher = Cipher.getInstance(TRANSFORMATION).apply {
                init(
                    Cipher.DECRYPT_MODE,
                    getOrCreateKey(),
                    GCMParameterSpec(TAG_LENGTH * Byte.SIZE_BITS, iv)
                )
            }
            cipher.doFinal(ciphertext)
        } catch (t: Throwable) {
            // Wrong key (e.g. after a reinstall) or tampered file: the only
            // honest outcome is "signed out"; the user signs in again.
            Log.w(TAG, "session decryption failed; discarding (${t.javaClass.simpleName})")
            clear()
            null
        }
    }

    /** Deletes the stored session (best-effort). */
    fun clear() {
        if (file.exists() && !file.delete()) {
            Log.w(TAG, "could not delete the session file")
        }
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
                // prompt (trade-off documented in docs/PROGRESS.md).
                .setUserAuthenticationRequired(false)
                .build()
        )
        return generator.generateKey()
    }

    private companion object {
        const val TAG = "SideKickCore"
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val ALIAS = "sidekick_session_key"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val VERSION: Byte = 1
        const val IV_LENGTH = 12
        const val TAG_LENGTH = 16
    }
}
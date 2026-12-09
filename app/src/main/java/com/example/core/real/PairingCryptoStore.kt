package com.example.core.real

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import com.example.core.real.uniffi.PairingCryptoBridge
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Keystore AES-256-GCM crypto backing the UniFFI `PairingCryptoBridge`
 * callback (M6.2): pairing records (which contain the host private key) are
 * encrypted before they touch the disk. Wire format inside the base64 FFI
 * value: `[iv:12][ciphertext + GCM tag]`, with the device UDID as additional
 * authenticated data — a record copied to another UDID fails to decrypt.
 *
 * Same rules as [VaultStore]: the callback MUST NEVER throw (JNA), every
 * failure is logged without contents and reported as `null`, and Keystore
 * access is synchronised because Rust may call us from any thread.
 *
 * COMPILES-ONLY: the Keystore cannot be exercised in unit tests; the file
 * format and the plaintext-upgrade path are tested Rust-side (`pairing.rs`).
 */
class PairingCryptoStore : PairingCryptoBridge {

    /** Encrypts base64 plaintext; returns `[iv][ct+tag]` base64, null on error. */
    @Synchronized
    override fun encrypt(plainB64: String, aad: String): String? = try {
        val plain = Base64.decode(plainB64, Base64.NO_WRAP)
        val cipher = Cipher.getInstance(TRANSFORMATION).apply {
            init(Cipher.ENCRYPT_MODE, getOrCreateKey())
            updateAAD(aad.toByteArray(Charsets.UTF_8))
        }
        val ciphertext = cipher.doFinal(plain)
        val iv = cipher.iv ?: error("GCM cipher without IV")
        val out = ByteArray(iv.size + ciphertext.size)
        System.arraycopy(iv, 0, out, 0, iv.size)
        System.arraycopy(ciphertext, 0, out, iv.size, ciphertext.size)
        Base64.encodeToString(out, Base64.NO_WRAP)
    } catch (t: Throwable) {
        Log.e(TAG, "cifratura pairing record fallita (${t.javaClass.simpleName})")
        null
    }

    /** Decrypts base64 ciphertext; returns the base64 plaintext, null on error. */
    @Synchronized
    override fun decrypt(cipherB64: String, aad: String): String? = try {
        val raw = Base64.decode(cipherB64, Base64.NO_WRAP)
        if (raw.size <= IV_LENGTH) {
            Log.w(TAG, "pairing record cifrato malformato")
            return null
        }
        val iv = raw.copyOfRange(0, IV_LENGTH)
        val ciphertext = raw.copyOfRange(IV_LENGTH, raw.size)
        val cipher = Cipher.getInstance(TRANSFORMATION).apply {
            init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(TAG_LENGTH * Byte.SIZE_BITS, iv))
            updateAAD(aad.toByteArray(Charsets.UTF_8))
        }
        Base64.encodeToString(cipher.doFinal(ciphertext), Base64.NO_WRAP)
    } catch (t: Throwable) {
        // Wrong key (e.g. after a reinstall) or tampered record: Rust treats
        // null as "record absent" and the device must re-pair. Never log.
        Log.w(TAG, "decrittura pairing record fallita (${t.javaClass.simpleName})")
        null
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
                // No biometric gate: cold-start Wi-Fi restore must work
                // without a prompt (same trade-off as SessionVault/VaultStore).
                .setUserAuthenticationRequired(false)
                .build()
        )
        return generator.generateKey()
    }

    private companion object {
        const val TAG = "SideKickCore"
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val ALIAS = "sidekick_pairing_key"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_LENGTH = 12
        const val TAG_LENGTH = 16
    }
}
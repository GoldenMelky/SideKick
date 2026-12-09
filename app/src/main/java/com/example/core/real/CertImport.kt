package com.example.core.real

import java.io.ByteArrayInputStream
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertificateExpiredException
import java.security.cert.CertificateFactory
import java.security.cert.CertificateNotYetValidException
import java.security.cert.X509Certificate
import java.util.UUID

/**
 * M12c: parsing and validation of user-imported signing material.
 *
 * Accepts PKCS#12 containers (.p12/.pfx: certificate + private key) and
 * PEM/DER X.509 chains (.pem/.cer/.crt: certificates only). Validation
 * rejects expired or not-yet-valid certificates; the key/cert pairing is
 * whatever the container itself proves (a PKCS#12 key entry only loads
 * when the private key matches the certificate chain).
 *
 * Pure `java.security`: unit-testable on the JVM without Android classes.
 * Payload bytes are returned untouched; encryption at rest is the
 * caller's job (the Keystore-backed vault).
 */
internal object CertImport {

    /** Why an import was rejected. */
    enum class Reason { NO_CERT, BAD_FILE, EXPIRED }

    /** Import rejection carrying a machine-readable reason. */
    class CertImportException(val reason: Reason) : Exception(reason.name)

    /** Parsed, validated import payload (bytes stay exactly as provided). */
    data class Parsed(
        val id: String,
        val label: String,
        val notAfterMs: Long,
        val hasPrivateKey: Boolean,
        val fingerprintSha256: String,
        val isPkcs12: Boolean,
        val payload: ByteArray
    )

    /** Parses a PKCS#12 file; BAD_FILE on a wrong password or bad container. */
    fun parsePkcs12(bytes: ByteArray, password: CharArray): Parsed {
        val store = try {
            KeyStore.getInstance("PKCS12").apply {
                load(ByteArrayInputStream(bytes), password)
            }
        } catch (t: Throwable) {
            // Wrong password, truncated or non-PKCS#12 input: one honest
            // reason for the user ("wrong password or unreadable file").
            throw CertImportException(Reason.BAD_FILE)
        }
        val alias = runCatching {
            store.aliases().asSequence()
                .firstOrNull { store.isCertificateEntry(it) || store.isKeyEntry(it) }
        }.getOrNull() ?: throw CertImportException(Reason.NO_CERT)
        val leaf = runCatching { store.getCertificate(alias) as X509Certificate }
            .getOrNull() ?: throw CertImportException(Reason.NO_CERT)
        validate(leaf)
        val hasKey = store.isKeyEntry(alias) &&
            runCatching { store.getKey(alias, password) != null }.getOrDefault(false)
        return build(leaf, hasPrivateKey = hasKey, isPkcs12 = true, payload = bytes)
    }

    /** Parses a PEM/DER X.509 chain (certificates only, no private key). */
    fun parsePemChain(bytes: ByteArray): Parsed {
        val certs = try {
            CertificateFactory.getInstance("X.509")
                .generateCertificates(ByteArrayInputStream(bytes))
                .map { it as? X509Certificate }
                .filterNotNull()
        } catch (t: Throwable) {
            throw CertImportException(Reason.BAD_FILE)
        }
        val leaf = certs.firstOrNull() ?: throw CertImportException(Reason.NO_CERT)
        validate(leaf)
        return build(leaf, hasPrivateKey = false, isPkcs12 = false, payload = bytes)
    }

    /** Rejects expired and not-yet-valid certificates (M12c validation). */
    fun validate(cert: X509Certificate) {
        try {
            cert.checkValidity()
        } catch (e: CertificateExpiredException) {
            throw CertImportException(Reason.EXPIRED)
        } catch (e: CertificateNotYetValidException) {
            throw CertImportException(Reason.EXPIRED)
        }
    }

    private fun build(
        leaf: X509Certificate,
        hasPrivateKey: Boolean,
        isPkcs12: Boolean,
        payload: ByteArray
    ): Parsed {
        val digest = MessageDigest.getInstance("SHA-256").digest(leaf.encoded)
        val fingerprint = digest.joinToString("") { "%02x".format(it) }
        return Parsed(
            id = UUID.randomUUID().toString(),
            label = subjectCn(leaf).ifEmpty { fingerprint.take(12) },
            notAfterMs = leaf.notAfter.time,
            hasPrivateKey = hasPrivateKey,
            fingerprintSha256 = fingerprint,
            isPkcs12 = isPkcs12,
            payload = payload
        )
    }

    /** Best-effort CN extraction for the display label (never throws). */
    private fun subjectCn(cert: X509Certificate): String = runCatching {
        cert.subjectX500Principal.name
            .split(',')
            .firstOrNull { it.trim().startsWith("CN=", ignoreCase = true) }
            ?.substringAfter('=')
            ?.trim()
            .orEmpty()
    }.getOrDefault("")
}

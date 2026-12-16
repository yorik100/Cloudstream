package com.afterdark.cloudstream

import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.spec.ECGenParameterSpec

/**
 * A new ordinary, non-attested EC identity every time CloudStream loads the
 * extension. It is intentionally RAM-only: no persistence, no shared identity,
 * no reuse on the next launch. This is NOT a registration with GoStrm.
 *
 * Server-bound AndroidKeyStore attestations are separate and only generated
 * if the server responds with a valid challenge. An arbitrary EC key must
 * never be passed off as a valid attested device certificate.
 */
internal object AfterDarkEphemeralIdentity {
    data class Session(val keyPair: KeyPair, val fingerprint: String)

    @Volatile private var current: Session? = null

    @Synchronized fun beginNewLaunch(): Session {
        // Force a new private key on every invocation, even if the server
        // returns HTTP 426 before an attestation challenge is available.
        val generator = KeyPairGenerator.getInstance("EC")
        generator.initialize(ECGenParameterSpec("secp256r1"), SecureRandom())
        val pair = generator.generateKeyPair()
        val hash = MessageDigest.getInstance("SHA-256").digest(pair.public.encoded)
        val identifier = hash.take(10).joinToString("") { "%02x".format(it.toInt() and 0xff) }
        return Session(pair, identifier).also { current = it }
    }

    fun fingerprint(): String? = current?.fingerprint
}

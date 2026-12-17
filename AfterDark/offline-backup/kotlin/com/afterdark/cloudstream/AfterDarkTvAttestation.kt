package com.afterdark.cloudstream

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.util.Locale

/**
 * Own-device registration, using the public Android Keystore attestation API.
 * No credential, certificate or private key is copied from the TV APK. The
 * private key is generated on THIS device and is never exported.
 * A new AndroidKeyStore key is generated for each extension load once the
 * server challenge arrives. The previous run's alias is removed at load.
 *
 * This API may require an approved Android client or a signed-in account on
 * the server. If rejected, the caller must report that denial, not impersonate
 * the official app or silently issue substitute credentials.
 */
internal object AfterDarkTvAttestation {
    private const val ALIAS = "afterdark-tv-guest-v156"
    private val random = SecureRandom()
    private val URL_FLAGS = Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP

    fun available(): Boolean = runCatching {
        val store = KeyStore.getInstance("AndroidKeyStore")
        store.load(null)
        true
    }.getOrDefault(false)

    /** Called at every extension load. A previous run's key is never reused. */
    fun resetForNewLaunch() {
        val store = KeyStore.getInstance("AndroidKeyStore")
        store.load(null)
        if (store.containsAlias(ALIAS)) store.deleteEntry(ALIAS)
    }

    fun hasKey(): Boolean = runCatching {
        val store = KeyStore.getInstance("AndroidKeyStore")
        store.load(null)
        store.getKey(ALIAS, null) != null
    }.getOrDefault(false)

    /** Returns the JSON body for POST /library/devices. */
    fun registrationBody(challenge: String): JSONObject {
        val challengeBytes = Base64.decode(challenge, URL_FLAGS)
        require(challengeBytes.isNotEmpty() && challengeBytes.size <= 1024) { "Invalid device challenge" }
        val store = KeyStore.getInstance("AndroidKeyStore")
        store.load(null)
        // Attestation certificates bind to this specific server challenge.
        if (store.containsAlias(ALIAS)) store.deleteEntry(ALIAS)
        val generator = KeyPairGenerator.getInstance("EC", "AndroidKeyStore")
        val spec = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN)
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            .setDigests(KeyProperties.DIGEST_SHA256)
            .setAttestationChallenge(challengeBytes)
            .build()
        generator.initialize(spec)
        generator.generateKeyPair()
        val chain = store.getCertificateChain(ALIAS)
            ?.takeIf { it.isNotEmpty() }
            ?: throw IllegalStateException("No attestation certificate chain")
        val certificates = JSONArray()
        chain.forEach { certificate ->
            certificates.put(Base64.encodeToString(certificate.encoded, Base64.NO_WRAP))
        }
        return JSONObject().put("challenge", challenge).put("chain", certificates)
    }

    /** Device-bound, replay-protected signature for the exact URL and request. */
    fun headers(deviceId: String, method: String, relativeUrl: String, body: ByteArray): Map<String, String> {
        val uri = URI(relativeUrl)
        require(!uri.isAbsolute && uri.path.startsWith("/") && uri.rawFragment == null)
        val pathAndQuery = uri.rawPath + (uri.rawQuery?.let { "?$it" } ?: "")
        val nonceBytes = ByteArray(16).also { random.nextBytes(it) }
        val nonce = Base64.encodeToString(nonceBytes, URL_FLAGS)
        val timestamp = System.currentTimeMillis().toString()
        val canonical = canonical(method, pathAndQuery, timestamp, nonce, body)
        val store = KeyStore.getInstance("AndroidKeyStore")
        store.load(null)
        val privateKey = store.getKey(ALIAS, null) as? java.security.PrivateKey
            ?: throw IllegalStateException("Device key unavailable")
        val signature = Signature.getInstance("SHA256withECDSA")
        signature.initSign(privateKey)
        signature.update(canonical.toByteArray(Charsets.UTF_8))
        return mapOf(
            "X-Device-Id" to deviceId,
            "X-Device-Time" to timestamp,
            "X-Device-Nonce" to nonce,
            "X-Device-Signature" to Base64.encodeToString(signature.sign(), URL_FLAGS),
        )
    }

    /** Pure and separately testable canonical representation. */
    fun canonical(method: String, pathAndQuery: String, timestamp: String, nonce: String, body: ByteArray): String {
        require(pathAndQuery.startsWith("/") && !pathAndQuery.contains('#'))
        require(method.isNotBlank() && timestamp.isNotBlank() && nonce.isNotBlank())
        val digest = MessageDigest.getInstance("SHA-256").digest(body)
            .joinToString("") { "%02x".format(Locale.ROOT, it.toInt() and 0xff) }
        return listOf("GOSTRM-DEVICE-V1", method.uppercase(Locale.ROOT), pathAndQuery,
            timestamp, nonce, digest).joinToString("\n")
    }
}

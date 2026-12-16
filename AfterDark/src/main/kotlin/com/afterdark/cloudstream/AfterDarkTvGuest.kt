package com.afterdark.cloudstream

import android.content.Context
import android.os.Build
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URI
import java.net.URL
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

/**
 * Optional anonymous TV API client. No OAuth, no browser, no Tor, no borrowed
 * official-app credentials. It can only read what the API actually grants to
 * this freshly registered device.
 */
internal object AfterDarkTvGuest {
    private const val TAG = "AfterDarkTvGuest"
    const val API_ORIGIN = "https://api.gstrm.mom"
    private const val PREFS = "afterdark_tv_guest_v156"
    // Found in the supplied official APK on its /api/stream and /api/v2/stream calls.
    // Do not confuse this header with the Android HTTP stack fingerprint.
    private const val TV_USER_AGENT = AfterDarkNativeHttps.USER_AGENT
    private val registrationMutex = Mutex()
    @Volatile private var context: Context? = null
    private var registrationAttempted = false
    // RAM-only. A new device enrollment is attempted on every extension load.
    private var sessionDeviceId: String? = null

    fun initialize(appContext: Context) {
        context = appContext.applicationContext
        sessionDeviceId = null
        registrationAttempted = false
        // Remove the persistent registration ID written by the previous version.
        appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().apply()
        // Attestation certificates must bind to a fresh server challenge.
        // Delete the previous key immediately; registrationBody() creates a new
        // one only when the challenge for this launch has been received.
        if (Build.VERSION.SDK_INT >= 24) {
            try {
                AfterDarkTvAttestation.resetForNewLaunch()
            } catch (error: Exception) {
                Log.w(TAG, "Cannot clear the previous AndroidKeyStore key: ${error.javaClass.simpleName}")
            } catch (error: LinkageError) {
                Log.w(TAG, "AndroidKeyStore is unavailable for this host")
            }
        }
        Log.i(TAG, "v157 TV session: registration ID reset; previous attestation key discarded")
    }

    internal data class Attempt(
        val statusCode: Int?,
        val sources: List<ParsedSource>,
        val diagnostic: String,
    )

    private data class HttpResult(val code: Int, val body: String, val ray: String?)

    private suspend fun request(
        method: String, pathAndQuery: String, body: ByteArray = ByteArray(0),
        accept: String = "application/json", signedDeviceId: String? = null,
        timeoutSeconds: Int = 12,
    ): HttpResult = runInterruptible(Dispatchers.IO) {
        val uri = URI(pathAndQuery)
        require(!uri.isAbsolute && uri.rawPath.startsWith("/") && uri.rawFragment == null)
        val url = URL(API_ORIGIN + uri.toString())
        val connection = url.openConnection() as HttpsURLConnection
        try {
            connection.requestMethod = method
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.connectTimeout = timeoutSeconds * 1000
            connection.readTimeout = timeoutSeconds * 1000
            connection.setRequestProperty("User-Agent", TV_USER_AGENT)
            connection.setRequestProperty("Accept", accept)
            // Public protocol metadata observed on the TV client. It is not a
            // credential and does not replace account authorization.
            connection.setRequestProperty("X-App-Build", "12")
            connection.setRequestProperty("X-App-Platform", "android-tv")
            if (signedDeviceId != null) {
                val headers = AfterDarkTvAttestation.headers(signedDeviceId, method, uri.toString(), body)
                headers.forEach { (key, value) -> connection.setRequestProperty(key, value) }
            }
            if (method == "POST") {
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                connection.outputStream.use { it.write(body) }
            }
            val code = connection.responseCode
            val stream = if (code >= 400) connection.errorStream else connection.inputStream
            val maxBytes = if (pathAndQuery.startsWith("/play?")) 4 * 1024 * 1024 else 512 * 1024
            val output = ByteArrayOutputStream()
            stream?.use { input ->
                val buffer = ByteArray(8192)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (output.size() + count > maxBytes) throw IOException("TV API response too large")
                    output.write(buffer, 0, count)
                }
            }
            HttpResult(code, output.toString(Charsets.UTF_8.name()), connection.getHeaderField("cf-ray"))
        } finally {
            connection.disconnect()
        }
    }

    /** Same public ad session endpoints used by GoStrm TV, without an account.
     * A 401/403 is reported and never retried using an impersonated credential.
     */
    internal data class AdHttpResult(val status: Int?, val body: String)

    suspend fun adsRequest(method: String, path: String): AdHttpResult {
        require((method == "GET" || method == "POST") &&
            (path == "/ads/session" && method == "POST" ||
             path.matches(Regex("""/ads/session/[A-Za-z0-9_-]{1,160}""")) && method == "GET"))
        return try {
            val deviceId = ownRegisteredDevice()
            val reply = request(method, path, signedDeviceId = deviceId, timeoutSeconds = 12)
            Log.i(TAG, "TV ads endpoint: $method ${path.substringBeforeLast('/', "")}/... HTTP ${reply.code} signed=${deviceId != null}")
            AdHttpResult(reply.code, reply.body)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(TAG, "TV ads endpoint unavailable: ${error.javaClass.simpleName}")
            AdHttpResult(null, "")
        }
    }

    private suspend fun ownRegisteredDevice(): String? = registrationMutex.withLock {
        val ctx = context ?: return@withLock null
        if (Build.VERSION.SDK_INT < 24 || !AfterDarkTvAttestation.available()) {
            Log.i(TAG, "AndroidKeyStore attestation unavailable: anonymous unsigned mode")
            return@withLock null
        }
        sessionDeviceId?.let { return@withLock it }
        if (registrationAttempted) return@withLock null
        registrationAttempted = true
        try {
            val challengeReply = request("POST", "/library/devices/challenge", "{}".toByteArray())
            Log.i(TAG, "Device challenge HTTP ${challengeReply.code}")
            if (challengeReply.code != 200) return@withLock null
            val challenge = JSONObject(challengeReply.body).optString("challenge").takeIf { it.isNotBlank() }
                ?: return@withLock null
            val registration = AfterDarkTvAttestation.registrationBody(challenge)
            val registrationReply = request("POST", "/library/devices", registration.toString().toByteArray(Charsets.UTF_8))
            Log.i(TAG, "Own-device registration HTTP ${registrationReply.code}")
            if (registrationReply.code !in 200..201) return@withLock null
            val id = JSONObject(registrationReply.body).optString("deviceId").takeIf { it.isNotBlank() }
                ?: return@withLock null
            sessionDeviceId = id
            return@withLock id
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(TAG, "Own-device enrollment unavailable: ${error.javaClass.simpleName}")
            return@withLock null
        } catch (error: LinkageError) {
            Log.w(TAG, "Android attestation not supported by this host")
            return@withLock null
        }
    }

    /**
     * The TV APK sends a Bearer token on /play. We deliberately do not invent
     * one or require a login. If the server requires one, report HTTP 401/403.
     * The route may independently allow an anonymous, device-attested request.
     */
    suspend fun play(request: PlaybackRequest): Attempt {
        val deviceId = ownRegisteredDevice()
        val query = linkedMapOf(
            "type" to request.type, "tmdb" to request.tmdbId.toString(),
            "title" to request.title, "delivery" to "direct",
        )
        request.releaseYear?.let { query["year"] = it.toString() }
        request.imdb?.let { query["imdb"] = it }
        if (request.type == "tv") {
            query["season"] = (request.season ?: 1).toString()
            query["episode"] = (request.episode ?: 1).toString()
        }
        val path = "/play?${GostrmProtocol.query(query)}"
        return try {
            val reply = request(
                "GET", path, accept = "application/x-ndjson", signedDeviceId = deviceId,
                timeoutSeconds = 55,
            )
            Log.i(TAG, "TV /play HTTP ${reply.code} signed=${deviceId != null} rayPresent=${reply.ray != null}")
            val sources = if (reply.code == 200) {
                GostrmProtocol.parseStreams(reply.body, API_ORIGIN)
            } else emptyList()
            val summary = when (reply.code) {
                200 -> if (sources.isNotEmpty()) "API TV : ${sources.size} source(s)" else "API TV HTTP 200 : format de flux non reconnu"
                401 -> "API TV HTTP 401 : jeton de compte nécessaire pour /play"
                403 -> "API TV HTTP 403 : accès non autorisé (attestation ou règles serveur)"
                else -> "API TV HTTP ${reply.code}"
            }
            Attempt(reply.code, sources, summary)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(TAG, "TV API request failed: ${error.javaClass.simpleName}")
            Attempt(null, emptyList(), "API TV : connexion impossible (${error.javaClass.simpleName})")
        }
    }
}

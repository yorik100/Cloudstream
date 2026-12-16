package com.afterdark.cloudstream

import android.content.Context
import android.os.Build
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URI
import java.net.URL
import java.util.UUID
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
    // Extracted from the supplied GoStrm TV APK (versionCode=13).
    // versionName is still 0.1.2; its protocol header uses versionCode.
    private const val TV_APP_BUILD = "13"
    // Found in the supplied official APK on its /api/stream and /api/v2/stream calls.
    // Do not confuse this header with the Android HTTP stack fingerprint.
    private const val TV_USER_AGENT = AfterDarkNativeHttps.USER_AGENT
    private val registrationMutex = Mutex()
    @Volatile private var context: Context? = null
    private var registrationAttempted = false
    @Volatile private var enrollmentDiagnostic = "Inscription appareil non tentée"
    private var launchId = UUID.randomUUID().toString()
    @Volatile private var anonymousPlayRefusal: Attempt? = null
    // RAM-only. A new device enrollment is attempted on every extension load.
    private var sessionDeviceId: String? = null

    fun initialize(appContext: Context) {
        context = appContext.applicationContext
        sessionDeviceId = null
        registrationAttempted = false
        launchId = UUID.randomUUID().toString()
        anonymousPlayRefusal = null
        val identity = AfterDarkEphemeralIdentity.beginNewLaunch()
        enrollmentDiagnostic = "Identité ECDSA locale ${identity.fingerprint}, non enregistrée auprès du serveur"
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
        Log.i(TAG, "v163 TV-build=$TV_APP_BUILD session=${launchId.take(8)} clefECDSA=${AfterDarkEphemeralIdentity.fingerprint()} générée dès le chargement ; appareil GoStrm non enregistré")
    }

    internal data class Enrollment(val registered: Boolean, val diagnostic: String)

    /** Evaluate enrollment at most once per extension session. Do not retry
     * rejected attestation on every movie/episode selection. */
    suspend fun enrollment(): Enrollment = Enrollment(
        ownRegisteredDevice() != null, enrollmentDiagnostic,
    )

    internal data class Attempt(
        val statusCode: Int?,
        val sources: List<ParsedSource>,
        val diagnostic: String,
    )

    private data class HttpResult(
        val code: Int, val body: String, val ray: String?, val diagnostic: String,
    )

    private suspend fun request(
        method: String, pathAndQuery: String, body: ByteArray? = null,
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
            connection.setRequestProperty("X-App-Build", TV_APP_BUILD)
            connection.setRequestProperty("X-App-Platform", "android-tv")
            if (signedDeviceId != null) {
                val headers = AfterDarkTvAttestation.headers(signedDeviceId, method, uri.toString(), body ?: ByteArray(0))
                headers.forEach { (key, value) -> connection.setRequestProperty(key, value) }
            }
            // The official TV client sends the POST /ads/session request
            // without a JSON payload. A body is used only for registration.
            if (method == "POST" && body != null) {
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json")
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
            val contents = output.toString(Charsets.UTF_8.name())
            val diagnostics = AfterDarkTvServerError.summarize(
                code, contents, connection.getHeaderField("Upgrade"),
                connection.getHeaderField("X-Min-App-Build"),
            )
            HttpResult(code, contents, connection.getHeaderField("cf-ray"), diagnostics)
        } finally {
            connection.disconnect()
        }
    }

    /**
     * The TV APK's advertising API obtains an OAuth Bearer access token. This
     * method is reserved for an actually authorized client; registration is
     * not a substitute for account access. The playback path does not call it.
     */
    internal data class AdHttpResult(val status: Int?, val body: String, val diagnostic: String = "")

    suspend fun adsRequest(method: String, path: String): AdHttpResult {
        require((method == "GET" || method == "POST") &&
            (path == "/ads/session" && method == "POST" ||
             path.matches(Regex("""/ads/session/[A-Za-z0-9_-]{1,160}""")) && method == "GET"))
        return try {
            val deviceId = ownRegisteredDevice()
            if (deviceId == null) {
                Log.w(TAG, "TV ad API not called without registered device: $enrollmentDiagnostic")
                return AdHttpResult(null, "", enrollmentDiagnostic)
            }
            val reply = request(method, path, signedDeviceId = deviceId, timeoutSeconds = 12)
            Log.i(TAG, "TV ads endpoint: $method ${path.substringBeforeLast('/', "")}/... ${reply.diagnostic} signed=true")
            AdHttpResult(reply.code, reply.body, reply.diagnostic)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(TAG, "TV ads endpoint unavailable: ${error.javaClass.simpleName}")
            AdHttpResult(null, "", "Erreur réseau : ${error.javaClass.simpleName}")
        }
    }

    /** Anonymous source lookup route observed in the TV APK's embed resolver.
     * This is a separate API surface from the OAuth-backed /play and ads APIs.
     * No JWT, device ID, attestation, or pretend ad confirmation is attached.
     */
    suspend fun publicEmbedCatalogue(path: String): AdHttpResult {
        require(path.startsWith("/api/films?id=") || path.startsWith("/api/series?id="))
        require(path.length < 400)
        return try {
            val response = request("GET", path, timeoutSeconds = 16)
            Log.i(TAG, "TV embed catalogue ${path.substringBefore('?')} ${response.diagnostic} " +
                "rayPresent=${response.ray != null}")
            AdHttpResult(response.code, if (response.code == 200) response.body else "", response.diagnostic)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(TAG, "Public embed catalogue: ${error.javaClass.simpleName}")
            AdHttpResult(null, "", "API TV embed : ${error.javaClass.simpleName}")
        }
    }

    private suspend fun ownRegisteredDevice(): String? = registrationMutex.withLock {
        if (context == null) {
            enrollmentDiagnostic = "Contexte Android indisponible"
            return@withLock null
        }
        if (Build.VERSION.SDK_INT < 24 || !AfterDarkTvAttestation.available()) {
            enrollmentDiagnostic = "Attestation AndroidKeyStore indisponible (Android ou CS3D)"
            Log.i(TAG, enrollmentDiagnostic)
            return@withLock null
        }
        sessionDeviceId?.let { return@withLock it }
        if (registrationAttempted) return@withLock null
        registrationAttempted = true
        try {
            val challengeReply = request("POST", "/library/devices/challenge", "{}".toByteArray())
            Log.i(TAG, "Device challenge ${challengeReply.diagnostic} rayPresent=${challengeReply.ray != null}")
            if (challengeReply.code != 200) {
                enrollmentDiagnostic = "Enregistrement GoStrm : ${challengeReply.diagnostic}"
                return@withLock null
            }
            val challenge = JSONObject(challengeReply.body).optString("challenge").takeIf { it.isNotBlank() }
                ?: return@withLock null
            val registration = AfterDarkTvAttestation.registrationBody(challenge)
            val registrationReply = request("POST", "/library/devices", registration.toString().toByteArray(Charsets.UTF_8))
            Log.i(TAG, "Own-device registration ${registrationReply.diagnostic}")
            if (registrationReply.code !in 200..201) {
                enrollmentDiagnostic = "Enregistrement GoStrm : ${registrationReply.diagnostic}"
                return@withLock null
            }
            val id = JSONObject(registrationReply.body).optString("deviceId").takeIf { it.isNotBlank() }
                ?: return@withLock null
            sessionDeviceId = id
            enrollmentDiagnostic = "Appareil enregistré pour cette session seulement"
            return@withLock id
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            enrollmentDiagnostic = "Enregistrement impossible (${error.javaClass.simpleName})"
            Log.w(TAG, enrollmentDiagnostic)
            return@withLock null
        } catch (error: LinkageError) {
            enrollmentDiagnostic = "Attestation Android indisponible pour cet environnement"
            Log.w(TAG, enrollmentDiagnostic)
            return@withLock null
        }
    }

    /**
     * Probe /play without pretending to have the Bearer token that the TV APK
     * normally obtains from its session store. Only HTTP 401 is cached for
     * this extension load; HTTP 403 can be specific to the requested media.
     * No registration/attestation is forced as a prerequisite to this probe.
     */
    suspend fun play(request: PlaybackRequest): Attempt {
        anonymousPlayRefusal?.let { return it }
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
                "GET", path, accept = "application/x-ndjson", signedDeviceId = null,
                timeoutSeconds = 55,
            )
            Log.i(TAG, "TV /play ${reply.diagnostic} auth=absent rayPresent=${reply.ray != null}")
            val sources = if (reply.code == 200) {
                GostrmProtocol.parseStreams(reply.body, API_ORIGIN)
            } else emptyList()
            val summary = when (reply.code) {
                200 -> if (sources.isNotEmpty()) "API TV : ${sources.size} source(s)" else "API TV HTTP 200 : format de flux non reconnu"
                401 -> "API TV HTTP 401 : jeton de compte nécessaire pour /play"
                403 -> "API TV HTTP 403 : accès non autorisé (attestation ou règles serveur)"
                else -> "API TV HTTP ${reply.code}"
            }
            val attempt = Attempt(reply.code, sources, summary)
            if (reply.code == 401) anonymousPlayRefusal = attempt
            attempt
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(TAG, "TV API request failed: ${error.javaClass.simpleName}")
            Attempt(null, emptyList(), "API TV : connexion impossible (${error.javaClass.simpleName})")
        }
    }
}

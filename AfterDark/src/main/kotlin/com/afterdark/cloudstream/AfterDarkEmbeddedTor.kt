package com.afterdark.cloudstream

import android.content.Context
import android.util.Log
import com.subgraph.orchid.TorClient
import com.subgraph.orchid.sockets.OrchidSocketFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.Proxy
import java.net.URI
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * On-demand Tor client in the extension itself. No Orbot, public proxy, VPN, native
 * executable, GitHub Action or external server. Orchid downloads the directory,
 * selects relays and builds encrypted circuits; only verified GoStrm candidates
 * are allowed into this transport.
 *
 * The class is intentionally *not* an Android Service. The browser and TMDB keep
 * their existing transports. An Orchid instance is created at most once in the
 * current CloudStream process, on first GoStrm 403, then reused for API calls.
 */
internal object AfterDarkEmbeddedTor {
    private const val TAG = "AfterDarkEmbeddedTor"
    private const val BOOTSTRAP_TIMEOUT_MS = 150_000L
    private const val MAX_REDIRECTS = 5
    private const val MAX_TOR_ATTEMPTS = 30
    private const val TOR_CONNECT_TIMEOUT_SECONDS = 2L

    @Volatile private var appContext: Context? = null
    @Volatile private var torClient: TorClient? = null
    @Volatile private var torStartFailure: Throwable? = null
    private val routing = AfterDarkTorRouteState()
    private val allowedHosts = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val startLock = Any()

    fun initialize(context: Context) {
        appContext = context.applicationContext
    }

    fun allowOrigin(origin: String) {
        val uri = runCatching { URI(origin) }.getOrNull() ?: return
        if (uri.scheme == "https" && uri.port in listOf(-1, 443) && uri.userInfo == null) {
            uri.host?.lowercase()?.let { allowedHosts.add(it) }
        }
    }

    fun permits(url: String): Boolean = acceptedHost(url) != null

    fun prefersTor(url: String): Boolean =
        acceptedHost(url)?.let { routing.snapshot(it).preferredGroup != null } == true

    /** Called on a user Retry or domain invalidation. Keep the warm Tor client. */
    fun resetRouting() {
        routing.reset()
    }

    private fun acceptedHost(url: String): String? {
        val uri = runCatching { URI(url) }.getOrNull() ?: return null
        if (uri.scheme != "https" || uri.port !in listOf(-1, 443) || uri.userInfo != null) return null
        val host = uri.host?.lowercase() ?: return null
        return host.takeIf { it in allowedHosts }
    }

    /**
     * Runs from a coroutine worker thread. Orchid's bootstrap can take a while
     * on its first use, but is shared by concurrent requests and never runs on
     * CloudStream's UI thread. A timeout is reported rather than silently
     * declaring the published domain verified.
     */
    private fun readyClient(): TorClient {
        val client = synchronized(startLock) {
            torStartFailure?.let { throw IOException("Tor initialization previously failed", it) }
            torClient ?: run {
                val context = appContext ?: throw IOException("AfterDark Tor context unavailable")
                val instance = TorClient()
                try {
                    // Orchid's default ~/.orchid is not a valid Android path. Guard
                    // selection state must persist privately, outside device backup.
                    val data = File(context.noBackupFilesDir, "afterdark-orchid")
                    instance.config.setDataDirectory(data)
                    instance.start()
                    torClient = instance
                    Log.i(TAG, "Client Tor Orchid démarré ; synchronisation des relais")
                    instance
                } catch (failure: Throwable) {
                    runCatching { instance.stop() }
                    torStartFailure = failure
                    throw IOException("Impossible de démarrer le client Tor embarqué", failure)
                }
            }
        }
        try {
            client.waitUntilReady(BOOTSTRAP_TIMEOUT_MS)
        } catch (timeout: TimeoutException) {
            Log.w(TAG, "Bootstrap Tor non terminé : ${client.bootstrapPercent}%")
            // Do not tear down the Tor bootstrap. A future user Retry may
            // succeed after the directory and guards have finished loading.
            throw IOException("Initialisation Tor trop longue (${client.bootstrapPercent}%)", timeout)
        }
        return client
    }

    suspend fun get(
        url: String,
        timeoutSeconds: Long,
        maxBodyBytes: Int,
    ): AfterDarkNativeHttps.Response = runInterruptible(Dispatchers.IO) {
        val originalHost = acceptedHost(url)
            ?: throw IOException("Tor refused: URL is not a published GoStrm HTTPS origin")
        val client = readyClient()
        val maxTime = timeoutSeconds.coerceIn(5L, 120L)

        // SOCKS-style stream isolation creates separate exit circuits in
        // Orchid. Retain the successful group for this host only; the group
        // allocator is independent of the per-request retry limit and never
        // wraps back to an old group on Retry. A group is not an exit IP.
        val route = routing.snapshot(originalHost)
        var last403: AfterDarkNativeHttps.Response? = null
        var lastNetworkError: IOException? = null
        for (offset in 0 until MAX_TOR_ATTEMPTS) {
            if (Thread.currentThread().isInterrupted) throw InterruptedException("GoStrm Tor retry interrupted")
            val attempt = offset + 1
            val group = if (offset == 0) {
                route.preferredGroup ?: routing.allocate()
            } else {
                routing.allocate()
            }
            Log.i(TAG, "GoStrm Tor tentative $attempt/$MAX_TOR_ATTEMPTS ; groupe=$group")
            val http = OkHttpClient.Builder()
                .proxy(Proxy.NO_PROXY)
                .socketFactory(client.getSocketFactory("afterdark-gostrm-$group"))
                // Remote DNS: Orchid recognizes the 240.0.0.1 placeholder;
                // no Android DNS query for the destination GoStrm host.
                .dns(Dns { host -> listOf(OrchidSocketFactory.unresolvedAddress(host)) })
                .followRedirects(false)
                .followSslRedirects(false)
                .retryOnConnectionFailure(false)
                // Bound the stream-opening timeout without shortening API body reads.
                .connectTimeout(minOf(maxTime, TOR_CONNECT_TIMEOUT_SECONDS), TimeUnit.SECONDS)
                .readTimeout(maxTime, TimeUnit.SECONDS)
                .callTimeout(maxTime + 10L, TimeUnit.SECONDS)
                .build()

            val result = try {
                fetchOnCircuit(http, url, originalHost, maxBodyBytes)
            } catch (error: IOException) {
                lastNetworkError = error
                if (Thread.currentThread().isInterrupted) throw InterruptedException("GoStrm Tor retry interrupted")
                routing.forget(originalHost, group, route)
                Log.w(TAG, "Groupe Tor $group non joignable ($attempt/$MAX_TOR_ATTEMPTS) ; ${error.javaClass.simpleName}", error)
                if (attempt < MAX_TOR_ATTEMPTS) continue
                throw error
            }
            if (result.statusCode == 403) {
                last403 = result
                routing.forget(originalHost, group, route)
                Log.w(TAG, "GoStrm Tor 403 ; groupe=$group ($attempt/$MAX_TOR_ATTEMPTS) ; " +
                    "cf-mitigated=${result.mitigation ?: "absent"} ; cf-ray=${result.rayId ?: "absent"}")
                if (attempt < MAX_TOR_ATTEMPTS) continue
            }
            if (result.statusCode in 200..299) {
                val api = URI(result.finalUrl).path?.startsWith("/api/") == true
                val expectedContent = if (api) {
                    result.contentType?.startsWith("application/json", ignoreCase = true) == true
                } else {
                    result.contentType?.startsWith("text/html", ignoreCase = true) == true
                }
                // The resolver still checks the returned HTML/JSON before
                // allowing catalogue data from TMDB. HTTP 200 alone is not
                // sufficient to mark the domain validated.
                if (expectedContent && !result.mitigation.equals("challenge", ignoreCase = true)) {
                    routing.remember(originalHost, group, route)
                }
            }
            Log.i(TAG, "Tor GoStrm HTTP ${result.statusCode} via groupe=$group " +
                "type=${result.contentType.orEmpty().substringBefore(';')}")
            return@runInterruptible result
        }
        last403 ?: throw IOException("GoStrm: Tor circuits unavailable", lastNetworkError)
    }

    /** Strict HTTPS, redirects limited to the same GoStrm host, TLS validated
     * by OkHttp's regular trust manager + hostname verifier. */
    private fun fetchOnCircuit(
        http: OkHttpClient,
        url: String,
        originalHost: String,
        maxBodyBytes: Int,
    ): AfterDarkNativeHttps.Response {
        var current = url
        for (redirect in 0..MAX_REDIRECTS) {
            val request = Request.Builder()
                .url(current)
                .header("User-Agent", AfterDarkNativeHttps.USER_AGENT)
                .header("Accept", AfterDarkNativeHttps.ACCEPT)
                .header("Accept-Encoding", "identity")
                .get()
                .build()

            http.newCall(request).execute().use { response ->
                if (response.code in 300..399 && response.header("Location") != null) {
                    if (redirect == MAX_REDIRECTS) throw IOException("Too many GoStrm Tor redirects")
                    val nextUrl = response.request.url.resolve(response.header("Location")!!)
                        ?: throw IOException("Invalid GoStrm Tor redirect")
                    val nextHost = nextUrl.host.lowercase()
                    if (!nextUrl.isHttps || nextHost.removePrefix("www.") != originalHost.removePrefix("www.")) {
                        throw IOException("Tor redirect refused outside GoStrm HTTPS origin")
                    }
                    current = nextUrl.toString()
                    return@use
                }

                val bytes = ByteArrayOutputStream()
                var truncated = false
                response.body?.byteStream()?.use { input ->
                    val buffer = ByteArray(8192)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        val remaining = maxBodyBytes - bytes.size()
                        if (count > remaining) {
                            if (remaining > 0) bytes.write(buffer, 0, remaining)
                            truncated = true
                            break
                        }
                        bytes.write(buffer, 0, count)
                    }
                }
                if (truncated && response.isSuccessful) {
                    throw IOException("Tor GoStrm response exceeds $maxBodyBytes bytes")
                }
                return AfterDarkNativeHttps.Response(
                    statusCode = response.code,
                    finalUrl = response.request.url.toString(),
                    contentType = response.header("Content-Type"),
                    body = bytes.toString(Charsets.UTF_8.name()),
                    isTruncated = truncated,
                    mitigation = response.header("cf-mitigated"),
                    server = response.header("Server"),
                    rayId = response.header("cf-ray"),
                )
            }
        }
        throw IOException("GoStrm Tor redirect loop")
    }
}

/**
 * Process-local routing bookkeeping. A Retry clears the preferred route, not
 * the group sequence. The group number is a stream-isolation key, not an exit
 * address. No changes to Orchid's own relay selection or guard policy.
 */
internal class AfterDarkTorRouteState {
    data class Snapshot(val generation: Long, val preferredGroup: Long?)
    private data class Preferred(val host: String, val group: Long)
    private var sequence = 0L
    private var generation = 0L
    private var preferred: Preferred? = null

    @Synchronized fun allocate(): Long = ++sequence

    @Synchronized fun snapshot(host: String): Snapshot =
        Snapshot(generation, preferred?.takeIf { it.host == host }?.group)

    @Synchronized fun reset() {
        generation++
        preferred = null
    }

    @Synchronized fun forget(host: String, group: Long, snapshot: Snapshot) {
        if (snapshot.generation == generation && preferred == Preferred(host, group)) {
            preferred = null
        }
    }

    @Synchronized fun remember(host: String, group: Long, snapshot: Snapshot) {
        if (snapshot.generation != generation) return
        // A concurrent request may have invalidated the reused route. Do not
        // resurrect it when an older in-flight response eventually succeeds.
        if (snapshot.preferredGroup == group && preferred != Preferred(host, group)) return
        preferred = Preferred(host, group)
    }
}

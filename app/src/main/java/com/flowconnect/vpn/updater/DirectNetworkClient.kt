package com.flowconnect.vpn.updater

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import com.flowconnect.vpn.core.AppConfig
import com.flowconnect.vpn.core.LogBus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLException

enum class FetchPath {
    SYSTEM_DEFAULT,
    DIRECT_PHYSICAL,
    LOCAL_PROXY
}

data class FetchResponse(
    val url: String,
    val statusCode: Int,
    val body: String,
    val headers: Map<String, String>,
    val usedDirectNetwork: Boolean,
    val fetchPath: FetchPath = if (usedDirectNetwork) FetchPath.DIRECT_PHYSICAL else FetchPath.SYSTEM_DEFAULT
)

class DirectNetworkClient(private val context: Context) {

    companion object {
        private const val SUBSCRIPTION_USER_AGENT =
            "v2rayNG/1.9.30 (FlowConnect/1.1.0; Android; Hiddify; Happ)"

        private val trackedPhysicalNetworks = ConcurrentHashMap<Long, Network>()
        private val callbackRegistered = AtomicBoolean(false)

        /**
         * Registers a persistent physical-network tracker (NET_CAPABILITY_INTERNET +
         * NET_CAPABILITY_NOT_VPN) so we always have a live non-VPN Network handle on Android 10-15
         * without relying solely on deprecated cm.allNetworks.
         */
        fun ensurePhysicalNetworkTracker(
            context: Context,
            onPhysicalInternetAvailable: (() -> Unit)? = null
        ) {
            val appContext = context.applicationContext
            val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
            if (!callbackRegistered.compareAndSet(false, true)) return

            val request = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build()

            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    trackedPhysicalNetworks[network.networkHandle] = network
                    onPhysicalInternetAvailable?.invoke()
                }

                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                    if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                    ) {
                        trackedPhysicalNetworks[network.networkHandle] = network
                    } else {
                        trackedPhysicalNetworks.remove(network.networkHandle)
                    }
                }

                override fun onLost(network: Network) {
                    trackedPhysicalNetworks.remove(network.networkHandle)
                }
            }

            runCatching {
                cm.registerNetworkCallback(request, callback)
            }.onFailure {
                callbackRegistered.set(false)
                LogBus.error("NetTracker", "Failed to register physical network tracker: ${it.message}")
            }
        }

        /**
         * Determines the optimal network fallback order:
         * - When FlowConnect's own VPN is NOT connected (including when ANOTHER VPN app is active):
         *   1. SYSTEM_DEFAULT (uses system active route / other active VPN)
         *   2. DIRECT_PHYSICAL (bypasses VPN via physical Wi-Fi/Cellular if default fails)
         * - When FlowConnect's own VPN IS connected (including dead/rotated tunnel):
         *   - With directBypassEnabled: DIRECT_PHYSICAL -> LOCAL_PROXY -> SYSTEM_DEFAULT
         *   - Without directBypassEnabled: LOCAL_PROXY -> DIRECT_PHYSICAL -> SYSTEM_DEFAULT
         */
        fun resolveFetchOrder(
            isOwnVpnActive: Boolean,
            directBypassEnabled: Boolean
        ): List<FetchPath> {
            return if (!isOwnVpnActive) {
                listOf(FetchPath.SYSTEM_DEFAULT, FetchPath.DIRECT_PHYSICAL)
            } else if (directBypassEnabled) {
                listOf(FetchPath.DIRECT_PHYSICAL, FetchPath.LOCAL_PROXY, FetchPath.SYSTEM_DEFAULT)
            } else {
                listOf(FetchPath.LOCAL_PROXY, FetchPath.DIRECT_PHYSICAL, FetchPath.SYSTEM_DEFAULT)
            }
        }

        fun looksLikeHtmlErrorPage(body: String): Boolean {
            val sample = body.trim().take(500).lowercase()
            return sample.contains("<!doctype html") ||
                sample.contains("<html") ||
                sample.contains("<head>") ||
                sample.contains("<title>") ||
                sample.contains("502 bad gateway") ||
                sample.contains("503 service") ||
                sample.contains("403 forbidden") ||
                (sample.contains("cloudflare") && sample.contains("<body"))
        }

        fun formatHumanReadableError(error: Throwable, url: String): String {
            val host = url.toHttpUrlOrNull()?.host ?: url
            val cause = error.cause ?: error
            return when {
                error is UnknownHostException || cause is UnknownHostException ->
                    "DNS error: Could not resolve $host"
                error is SocketTimeoutException || cause is SocketTimeoutException ->
                    "Connection timed out ($host)"
                error is SSLException || cause is SSLException ->
                    "SSL/TLS error: ${(cause.message ?: error.message ?: "handshake failed").take(90)}"
                error is ConnectException || cause is ConnectException ->
                    "Connection failed ($host): ${(cause.message ?: "unreachable").take(70)}"
                !error.message.isNullOrBlank() ->
                    error.message!!.take(140)
                else ->
                    error.javaClass.simpleName
            }
        }
    }

    private val connectivityManager: ConnectivityManager?
        get() = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager

    /**
     * Finds the best active physical (non-VPN) network with internet capability.
     * Combines live NetworkCallback tracking, activeNetwork, and allNetworks so it works
     * reliably across Android 7 through Android 15 even while our own VPN TUN is up.
     */
    @Suppress("DEPRECATION")
    fun findPhysicalNetwork(): Network? {
        val cm = connectivityManager ?: return null
        val allCandidates = LinkedHashMap<Long, Network>()

        cm.activeNetwork?.let { allCandidates[it.networkHandle] = it }
        trackedPhysicalNetworks.values.forEach { allCandidates[it.networkHandle] = it }
        runCatching { cm.allNetworks }.getOrNull()?.forEach { allCandidates[it.networkHandle] = it }

        val scored = allCandidates.values.mapNotNull { network ->
            val caps = runCatching { cm.getNetworkCapabilities(network) }.getOrNull() ?: return@mapNotNull null
            val hasInternet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            val isNotVpn = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)

            if (hasInternet && isNotVpn) {
                val validatedScore = if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) 10 else 0
                val transportScore = when {
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> 4
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> 3
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> 2
                    else -> 1
                }
                Pair(network, validatedScore + transportScore)
            } else {
                null
            }
        }
        return scored.maxByOrNull { it.second }?.first
    }

    /**
     * True if any physical (non-VPN) network (or active network) has internet capability.
     */
    fun hasPhysicalInternet(): Boolean {
        if (findPhysicalNetwork() != null) return true
        val cm = connectivityManager ?: return false
        val activeCaps = runCatching { cm.getNetworkCapabilities(cm.activeNetwork) }.getOrNull() ?: return false
        return activeCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    /**
     * Standard OkHttpClient using Android's system default route.
     * Works on normal internet AND seamlessly routes through another active VPN app.
     */
    fun buildSystemDefaultClient(connectTimeoutSec: Long = 8, readTimeoutSec: Long = 10): OkHttpClient {
        return OkHttpClient.Builder()
            .followRedirects(true)
            .followSslRedirects(true)
            .connectTimeout(connectTimeoutSec, TimeUnit.SECONDS)
            .readTimeout(readTimeoutSec, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .callTimeout(connectTimeoutSec + readTimeoutSec + 2, TimeUnit.SECONDS)
            .build()
    }

    /**
     * Builds an OkHttpClient whose SocketFactory AND DNS resolver are BOTH explicitly bound
     * to the physical non-VPN network. Bypasses dead VPN tunnels and FakeDNS cleanly.
     */
    fun buildDirectClient(connectTimeoutSec: Long = 8, readTimeoutSec: Long = 10): OkHttpClient? {
        val physicalNetwork = findPhysicalNetwork() ?: return null
        val directDns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                return try {
                    val addresses = physicalNetwork.getAllByName(hostname).toList()
                    if (addresses.isEmpty()) throw UnknownHostException("Empty DNS result for $hostname")
                    addresses
                } catch (e: UnknownHostException) {
                    throw e
                } catch (e: Exception) {
                    throw UnknownHostException("Direct DNS failed for $hostname: ${e.message}")
                        .apply { initCause(e) }
                }
            }
        }

        return OkHttpClient.Builder()
            .socketFactory(physicalNetwork.socketFactory)
            .dns(directDns)
            .proxy(Proxy.NO_PROXY)
            .followRedirects(true)
            .followSslRedirects(true)
            .connectTimeout(connectTimeoutSec, TimeUnit.SECONDS)
            .readTimeout(readTimeoutSec, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .callTimeout(connectTimeoutSec + readTimeoutSec + 2, TimeUnit.SECONDS)
            .build()
    }

    /**
     * Builds an OkHttpClient routed through FlowConnect's local Xray HTTP proxy (127.0.0.1:10809).
     * Used only as fallback when FlowConnect's own VPN tunnel is active.
     */
    fun buildLocalProxyClient(connectTimeoutSec: Long = 8, readTimeoutSec: Long = 10): OkHttpClient {
        val localProxy = Proxy(
            Proxy.Type.HTTP,
            InetSocketAddress("127.0.0.1", AppConfig.LOCAL_HTTP_PORT)
        )
        return OkHttpClient.Builder()
            .proxy(localProxy)
            .followRedirects(true)
            .followSslRedirects(true)
            .connectTimeout(connectTimeoutSec, TimeUnit.SECONDS)
            .readTimeout(readTimeoutSec, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .callTimeout(connectTimeoutSec + readTimeoutSec + 2, TimeUnit.SECONDS)
            .build()
    }

    /**
     * Performs a validated HTTP GET on [path] with crisp error reporting.
     * Strips UTF-8 BOM & whitespace, rejects non-2xx responses, empty bodies, and HTML error pages.
     */
    suspend fun fetchSubscriptionPayload(
        url: String,
        path: FetchPath,
        connectTimeoutSec: Long = 8,
        readTimeoutSec: Long = 10
    ): Result<FetchResponse> = withContext(Dispatchers.IO) {
        val parsedHttpUrl = url.toHttpUrlOrNull()
            ?: return@withContext Result.failure(IllegalArgumentException("Malformed URL: $url"))

        val client = when (path) {
            FetchPath.SYSTEM_DEFAULT -> buildSystemDefaultClient(connectTimeoutSec, readTimeoutSec)
            FetchPath.DIRECT_PHYSICAL -> buildDirectClient(connectTimeoutSec, readTimeoutSec)
                ?: return@withContext Result.failure(
                    IOException("No active physical network available (Wi-Fi/Cellular offline)")
                )
            FetchPath.LOCAL_PROXY -> buildLocalProxyClient(connectTimeoutSec, readTimeoutSec)
        }

        try {
            val request = Request.Builder()
                .url(parsedHttpUrl)
                .header("User-Agent", SUBSCRIPTION_USER_AGENT)
                .header("Accept", "text/plain, */*")
                .header("Cache-Control", "no-cache, no-store")
                .header("Pragma", "no-cache")
                .get()
                .build()

            client.newCall(request).execute().use { response ->
                val code = response.code
                val rawBody = response.body?.string().orEmpty()
                val bodyText = ConfigLinkParser.stripBom(rawBody).trim()
                val headerMap = buildMap {
                    for (i in 0 until response.headers.size) {
                        put(response.headers.name(i).lowercase(), response.headers.value(i))
                    }
                }

                if (!response.isSuccessful) {
                    val statusDesc = response.message.ifBlank { "Error" }
                    throw IOException("HTTP $code ($statusDesc)")
                }
                if (bodyText.isBlank()) {
                    throw IOException("Empty subscription body (HTTP $code)")
                }
                if (looksLikeHtmlErrorPage(bodyText)) {
                    throw IOException("Server returned HTML page instead of configs (HTTP $code)")
                }

                Result.success(
                    FetchResponse(
                        url = url,
                        statusCode = code,
                        body = bodyText,
                        headers = headerMap,
                        usedDirectNetwork = path == FetchPath.DIRECT_PHYSICAL,
                        fetchPath = path
                    )
                )
            }
        } catch (e: Throwable) {
            val readable = formatHumanReadableError(e, url)
            LogBus.error("SubFetch", "[${path.name}] ($url) failed: $readable")
            Result.failure(IOException(readable, e))
        }
    }

    /**
     * Quick direct connectivity probe on physical network (used by Watchdog to distinguish
     * ISP outage vs. dead VPN tunnel).
     */
    suspend fun probePhysicalInternet(): Boolean = withContext(Dispatchers.IO) {
        val client = buildDirectClient(connectTimeoutSec = 4, readTimeoutSec = 4) ?: return@withContext false
        val urls = listOf(AppConfig.HEALTH_CHECK_URL, AppConfig.FALLBACK_HEALTH_CHECK_URL)
        for (probeUrl in urls) {
            try {
                val req = Request.Builder().url(probeUrl).get().build()
                client.newCall(req).execute().use { resp ->
                    if (resp.code in 200..399) return@withContext true
                }
            } catch (_: Throwable) {
                // Try next probe URL
            }
        }
        false
    }
}

package com.flowconnect.vpn.updater

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import com.flowconnect.vpn.core.AppConfig
import com.flowconnect.vpn.core.LogBus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit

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
            "v2rayNG/1.9.30 (FlowConnect/1.0.1; Android; Hiddify; Happ)"

        /**
         * Determines the optimal network fallback order:
         * - When FlowConnect's own VPN is NOT connected (including when ANOTHER VPN app is active):
         *   1. SYSTEM_DEFAULT (uses system active route / other active VPN!)
         *   2. DIRECT_PHYSICAL (bypasses VPN via physical Wi-Fi/Cellular if default failed)
         * - When FlowConnect's own VPN IS connected:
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
            val sample = body.trim().take(400).lowercase()
            return sample.contains("<!doctype html") ||
                sample.contains("<html") ||
                sample.contains("<head>") ||
                sample.contains("502 bad gateway") ||
                (sample.contains("cloudflare") && sample.contains("<body"))
        }
    }

    private val connectivityManager: ConnectivityManager?
        get() = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager

    /**
     * Finds the active physical (non-VPN) network with internet capability.
     * Prefers validated Wi-Fi / Cellular / Ethernet networks so requests never enter a dead TUN interface.
     */
    @Suppress("DEPRECATION")
    fun findPhysicalNetwork(): Network? {
        val cm = connectivityManager ?: return null
        val candidates = cm.allNetworks.mapNotNull { network ->
            val caps = cm.getNetworkCapabilities(network) ?: return@mapNotNull null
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
        return candidates.maxByOrNull { it.second }?.first
    }

    /**
     * True if any physical (non-VPN) network has internet capability.
     */
    fun hasPhysicalInternet(): Boolean {
        if (findPhysicalNetwork() != null) return true
        val cm = connectivityManager ?: return false
        val activeCaps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return activeCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    /**
     * Builds a standard OkHttpClient using Android's system default route.
     * Works on normal internet AND seamlessly routes through another active VPN app.
     */
    fun buildSystemDefaultClient(connectTimeoutSec: Long = 12, readTimeoutSec: Long = 12): OkHttpClient {
        return OkHttpClient.Builder()
            .followRedirects(true)
            .followSslRedirects(true)
            .connectTimeout(connectTimeoutSec, TimeUnit.SECONDS)
            .readTimeout(readTimeoutSec, TimeUnit.SECONDS)
            .writeTimeout(12, TimeUnit.SECONDS)
            .build()
    }

    /**
     * Builds an OkHttpClient whose SocketFactory AND DNS resolver are both bound directly
     * to the physical network. Binding DNS as well prevents FakeDNS / dead-TUN DNS lock-in.
     */
    fun buildDirectClient(connectTimeoutSec: Long = 12, readTimeoutSec: Long = 12): OkHttpClient? {
        val physicalNetwork = findPhysicalNetwork() ?: return null
        val directDns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                return try {
                    physicalNetwork.getAllByName(hostname).toList()
                } catch (e: Exception) {
                    throw IOException("Direct DNS lookup failed for $hostname: ${e.message}", e)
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
            .writeTimeout(12, TimeUnit.SECONDS)
            .build()
    }

    /**
     * Builds an OkHttpClient routed through FlowConnect's local Xray HTTP proxy (127.0.0.1:10809).
     * Only used when FlowConnect's own VPN tunnel is active.
     */
    fun buildLocalProxyClient(connectTimeoutSec: Long = 12, readTimeoutSec: Long = 12): OkHttpClient {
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
            .writeTimeout(12, TimeUnit.SECONDS)
            .build()
    }

    /**
     * Performs a validated HTTP GET with retry backoff on the requested [path].
     * Strips UTF-8 BOM & whitespace, rejects empty responses and HTML error pages,
     * and logs exact HTTP status / exception in Pro Logs.
     */
    suspend fun fetchSubscriptionPayload(
        url: String,
        path: FetchPath,
        maxAttempts: Int = 2
    ): Result<FetchResponse> = withContext(Dispatchers.IO) {
        val client = when (path) {
            FetchPath.SYSTEM_DEFAULT -> buildSystemDefaultClient()
            FetchPath.DIRECT_PHYSICAL -> buildDirectClient() ?: return@withContext Result.failure(
                IOException("No active physical network available for direct fetch")
            )
            FetchPath.LOCAL_PROXY -> buildLocalProxyClient()
        }

        var lastError: Throwable = IOException("Unknown fetch failure")
        for (attempt in 1..maxAttempts) {
            try {
                val request = Request.Builder()
                    .url(url)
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
                        throw IOException("HTTP $code (${response.message.ifBlank { "error" }}) from $url")
                    }
                    if (bodyText.isBlank()) {
                        throw IOException("Empty subscription body (HTTP $code) from $url")
                    }
                    if (looksLikeHtmlErrorPage(bodyText)) {
                        throw IOException("Server returned HTML page instead of subscription configs ($url)")
                    }

                    return@withContext Result.success(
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
                lastError = e
                LogBus.error(
                    "SubFetch",
                    "Attempt $attempt/$maxAttempts failed [${path.name}] ($url): ${e.javaClass.simpleName}: ${e.message}"
                )
                if (attempt < maxAttempts) {
                    delay(600L * attempt)
                }
            }
        }
        Result.failure(lastError)
    }

    /**
     * Quick direct connectivity probe on physical network (used by Watchdog to distinguish
     * ISP outage vs. dead VPN tunnel).
     */
    suspend fun probePhysicalInternet(): Boolean = withContext(Dispatchers.IO) {
        val client = buildDirectClient(connectTimeoutSec = 5, readTimeoutSec = 5) ?: return@withContext false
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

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

data class FetchResponse(
    val url: String,
    val statusCode: Int,
    val body: String,
    val headers: Map<String, String>,
    val usedDirectNetwork: Boolean
)

class DirectNetworkClient(private val context: Context) {

    private val connectivityManager: ConnectivityManager?
        get() = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager

    /**
     * Finds the active physical (non-VPN) network with internet capability.
     * Prefers validated Wi-Fi or Cellular networks so requests never enter a dead TUN interface.
     */
    @Suppress("DEPRECATION")
    fun findPhysicalNetwork(): Network? {
        val cm = connectivityManager ?: return null
        val candidates = cm.allNetworks.mapNotNull { network ->
            val caps = cm.getNetworkCapabilities(network) ?: return@mapNotNull null
            val hasInternet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            val isNotVpn = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            val isPhysicalTransport =
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ||
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)

            if (hasInternet && isNotVpn && isPhysicalTransport) {
                val validatedScore = if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) 10 else 0
                val wifiScore = if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) 2 else 1
                Pair(network, validatedScore + wifiScore)
            } else {
                null
            }
        }
        return candidates.maxByOrNull { it.second }?.first
    }

    /**
     * True if Wi-Fi / Cellular / Ethernet has active internet outside VPN.
     */
    fun hasPhysicalInternet(): Boolean {
        return findPhysicalNetwork() != null
    }

    /**
     * Builds an OkHttpClient whose SocketFactory AND DNS resolver are both bound directly
     * to the physical network. Binding DNS as well prevents FakeDNS / dead-TUN DNS lock-in.
     */
    fun buildDirectClient(connectTimeoutSec: Long = 10, readTimeoutSec: Long = 15): OkHttpClient? {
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
            .writeTimeout(10, TimeUnit.SECONDS)
            .build()
    }

    /**
     * Builds an OkHttpClient routed through local Xray HTTP proxy (used only as fallback
     * if the subscription domain is blocked on the direct ISP network while VPN is alive).
     */
    fun buildLocalProxyClient(connectTimeoutSec: Long = 10, readTimeoutSec: Long = 15): OkHttpClient {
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
            .build()
    }

    /**
     * Performs a validated HTTP GET with retry backoff.
     * Rejects empty responses and HTML error pages (e.g. Cloudflare 502/522 during server reset).
     */
    suspend fun fetchSubscriptionPayload(
        url: String,
        useDirectPhysical: Boolean,
        maxAttempts: Int = 2
    ): Result<FetchResponse> = withContext(Dispatchers.IO) {
        val client = if (useDirectPhysical) {
            buildDirectClient() ?: return@withContext Result.failure(
                IOException("No active physical network available for direct fetch")
            )
        } else {
            buildLocalProxyClient()
        }

        var lastError: Throwable = IOException("Unknown fetch failure")
        for (attempt in 1..maxAttempts) {
            try {
                val request = Request.Builder()
                    .url(url)
                    .header("User-Agent", "FlowConnect/1.0 (v2rayNG; Hiddify; Happ)")
                    .header("Accept", "text/plain, */*")
                    .header("Cache-Control", "no-cache, no-store")
                    .header("Pragma", "no-cache")
                    .get()
                    .build()

                client.newCall(request).execute().use { response ->
                    val code = response.code
                    val bodyText = response.body?.string().orEmpty().trim()
                    val headerMap = buildMap {
                        for (i in 0 until response.headers.size) {
                            put(response.headers.name(i).lowercase(), response.headers.value(i))
                        }
                    }

                    if (!response.isSuccessful) {
                        throw IOException("HTTP $code from $url")
                    }
                    if (bodyText.isBlank()) {
                        throw IOException("Empty subscription body from $url")
                    }
                    if (looksLikeHtmlErrorPage(bodyText)) {
                        throw IOException("Received HTML error page instead of subscription payload")
                    }

                    return@withContext Result.success(
                        FetchResponse(
                            url = url,
                            statusCode = code,
                            body = bodyText,
                            headers = headerMap,
                            usedDirectNetwork = useDirectPhysical
                        )
                    )
                }
            } catch (e: Throwable) {
                lastError = e
                LogBus.error(
                    "DirectNet",
                    "Attempt $attempt/$maxAttempts failed (${if (useDirectPhysical) "DIRECT" else "PROXY"}) [$url]: ${e.message}"
                )
                if (attempt < maxAttempts) {
                    delay(800L * attempt)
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

    private fun looksLikeHtmlErrorPage(body: String): Boolean {
        val sample = body.take(300).lowercase()
        return sample.contains("<!doctype html") ||
            sample.contains("<html") ||
            sample.contains("<head>") ||
            sample.contains("502 bad gateway") ||
            sample.contains("cloudflare") && sample.contains("<body")
    }
}

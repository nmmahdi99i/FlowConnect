package com.flowconnect.vpn.updater

import android.content.Context
import android.content.Intent
import com.flowconnect.vpn.FlowConnectApp
import com.flowconnect.vpn.core.LogBus
import com.flowconnect.vpn.data.local.entity.SubscriptionEntity
import com.flowconnect.vpn.vpn.VpnRuntimeState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.net.URI

sealed class SyncResult {
    data class Success(
        val subscription: SubscriptionEntity,
        val nodeCount: Int,
        val usedUrl: String,
        val usedDirectNetwork: Boolean
    ) : SyncResult()

    data class Failure(val reason: String) : SyncResult()
}

class SubscriptionFallbackManager(private val context: Context) {

    private val db = FlowConnectApp.instance.database
    private val prefs = FlowConnectApp.instance.preferences
    private val directClient = DirectNetworkClient(context)

    companion object {
        // Prevent overlapping syncs from Alarm + Watchdog + NetworkCallback at the same second
        private val syncMutex = Mutex()

        /**
         * Builds ordered fallback mirror list (pure JVM-testable):
         * 1. Last known working URL (fastest hit)
         * 2. Primary URL
         * 3. Explicit user backup URLs
         * 4. Auto-derived standard mirrors (https://sub.<root>, https://<root>, http://<root>)
         */
        fun buildCandidateUrls(
            subscription: SubscriptionEntity,
            autoGenerateMirrors: Boolean
        ): List<String> {
            val ordered = LinkedHashSet<String>()

            if (subscription.lastSuccessfulUrl.isNotBlank()) {
                ordered.add(subscription.lastSuccessfulUrl.trim())
            }
            ordered.add(subscription.primaryUrl.trim())
            subscription.backupUrls.forEach { if (it.isNotBlank()) ordered.add(it.trim()) }

            if (autoGenerateMirrors) {
                val parsed = runCatching { URI(subscription.primaryUrl.trim()) }.getOrNull()
                val host = parsed?.host
                val pathAndQuery = buildString {
                    append(parsed?.rawPath.orEmpty())
                    if (!parsed?.rawQuery.isNullOrBlank()) {
                        append("?")
                        append(parsed?.rawQuery)
                    }
                }

                if (!host.isNullOrBlank() && !isIpAddress(host)) {
                    val rootHost = host.removePrefix("sub.")
                    val portSuffix = if (parsed.port != -1 && parsed.port != 80 && parsed.port != 443) {
                        ":${parsed.port}"
                    } else {
                        ""
                    }
                    ordered.add("https://sub.$rootHost$portSuffix$pathAndQuery")
                    ordered.add("https://$rootHost$portSuffix$pathAndQuery")
                    ordered.add("http://$rootHost$portSuffix$pathAndQuery")
                }
            }

            return ordered.filter {
                it.startsWith("http://", ignoreCase = true) ||
                    it.startsWith("https://", ignoreCase = true)
            }
        }

        fun normalizeUrl(raw: String): String? {
            val trimmed = ConfigLinkParser.stripBom(raw).trim()
            if (trimmed.isBlank()) return null
            val withScheme = if (trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true)) {
                trimmed
            } else {
                "https://$trimmed"
            }
            val uri = runCatching { URI(withScheme) }.getOrNull() ?: return null
            return if (!uri.host.isNullOrBlank()) withScheme else null
        }

        private fun isIpAddress(host: String): Boolean {
            return Regex("^\\d{1,3}(\\.\\d{1,3}){3}$").matches(host) || host.contains(":")
        }
    }

    /**
     * Imports either a subscription URL (with optional backup URLs) or raw config link(s)
     * and immediately syncs servers.
     */
    suspend fun addOrImport(
        rawInput: String,
        customName: String = "",
        backupUrls: List<String> = emptyList()
    ): SyncResult = withContext(Dispatchers.IO) {
        val cleanedInput = ConfigLinkParser.stripBom(rawInput).trim()
        if (cleanedInput.isBlank()) {
            return@withContext SyncResult.Failure("Empty input")
        }

        // Case A: User pasted direct config URI(s) instead of an HTTP(S) subscription URL
        if (ConfigLinkParser.isDirectConfigUri(cleanedInput)) {
            val subDao = db.subscriptionDao()
            val nodeDao = db.serverNodeDao()
            val subName = customName.ifBlank { "Manual Config" }
            subDao.clearSelection()
            val subId = subDao.insert(
                SubscriptionEntity(
                    name = subName,
                    primaryUrl = "manual://local",
                    lastUpdatedMillis = System.currentTimeMillis(),
                    autoUpdateEnabled = false,
                    isSelected = true
                )
            )
            val nodes = ConfigLinkParser.parseSubscriptionPayload(subId, cleanedInput)
            if (nodes.isEmpty()) {
                subDao.getById(subId)?.let { subDao.delete(it) }
                return@withContext SyncResult.Failure("No valid server configurations found")
            }
            nodeDao.replaceSubscriptionNodes(subId, nodes)
            val inserted = subDao.getById(subId)!!
            return@withContext SyncResult.Success(inserted, nodes.size, "manual://local", true)
        }

        // Case B: HTTP/HTTPS subscription URL
        val normalizedPrimary = normalizeUrl(cleanedInput)
            ?: return@withContext SyncResult.Failure("Invalid subscription URL")
        val normalizedBackups = backupUrls.mapNotNull { normalizeUrl(it) }
            .filter { it != normalizedPrimary }
            .distinct()

        val hostLabel = runCatching { URI(normalizedPrimary).host }.getOrNull() ?: "Subscription"
        val subDao = db.subscriptionDao()
        subDao.clearSelection()
        val newId = subDao.insert(
            SubscriptionEntity(
                name = customName.ifBlank { hostLabel },
                primaryUrl = normalizedPrimary,
                backupUrls = normalizedBackups,
                isSelected = true
            )
        )

        syncSubscription(subscriptionId = newId, triggeredByResetOrWatchdog = false)
    }

    /**
     * Synchronizes a single subscription using Smart Dual-Path Fetching:
     * - When FlowConnect VPN is OFF (including when another VPN is ON):
     *   Tries SYSTEM_DEFAULT first, then falls back to DIRECT_PHYSICAL.
     * - When FlowConnect VPN is ON:
     *   Tries DIRECT_PHYSICAL first (outside dead tunnel), then LOCAL_PROXY, then SYSTEM_DEFAULT.
     */
    suspend fun syncSubscription(
        subscriptionId: Long,
        triggeredByResetOrWatchdog: Boolean = false
    ): SyncResult = syncMutex.withLock {
        withContext(Dispatchers.IO) {
            val subDao = db.subscriptionDao()
            val nodeDao = db.serverNodeDao()
            val subscription = subDao.getById(subscriptionId)
                ?: return@withContext SyncResult.Failure("Subscription not found")

            if (subscription.primaryUrl.startsWith("manual://")) {
                val count = nodeDao.getBySubscription(subscriptionId).size
                return@withContext SyncResult.Success(subscription, count, subscription.primaryUrl, true)
            }

            val settings = prefs.currentSettings()
            val candidates = buildCandidateUrls(subscription, settings.autoGenerateMirrors)
            val isOwnVpnActive = VpnRuntimeState.current.isTunnelActive
            val fetchPaths = DirectNetworkClient.resolveFetchOrder(
                isOwnVpnActive = isOwnVpnActive,
                directBypassEnabled = settings.directBypassSubUpdate
            )

            LogBus.info(
                "SubSync",
                "Syncing '${subscription.name}' (${candidates.size} URLs, paths=${fetchPaths.joinToString("->")}, ownVpn=$isOwnVpnActive)"
            )

            var lastErrorMessage = "Could not reach any subscription mirror"

            for (path in fetchPaths) {
                for (candidateUrl in candidates) {
                    val fetchResult = directClient.fetchSubscriptionPayload(
                        url = candidateUrl,
                        path = path,
                        maxAttempts = 2
                    )

                    if (fetchResult.isFailure) {
                        lastErrorMessage = fetchResult.exceptionOrNull()?.message ?: lastErrorMessage
                        continue
                    }

                    val response = fetchResult.getOrThrow()
                    val parsedNodes = ConfigLinkParser.parseSubscriptionPayload(subscriptionId, response.body)
                    if (parsedNodes.isEmpty()) {
                        lastErrorMessage = "No valid configs in response (HTTP ${response.statusCode}, $candidateUrl)"
                        LogBus.error("SubSync", lastErrorMessage)
                        continue
                    }

                    // Preserve favorite state & prior latency for unchanged URIs
                    val oldByUri = nodeDao.getBySubscription(subscriptionId).associateBy { it.rawUri }
                    val mergedNodes = parsedNodes.map { node ->
                        val old = oldByUri[node.rawUri]
                        if (old != null) {
                            node.copy(
                                isFavorite = old.isFavorite,
                                latencyMs = old.latencyMs,
                                lastTestedMillis = old.lastTestedMillis
                            )
                        } else {
                            node
                        }
                    }

                    val meta = SubscriptionHeaderParser.parse(response.headers)
                    val primaryHost = runCatching { URI(subscription.primaryUrl).host }.getOrNull()
                    val updatedSub = subscription.copy(
                        name = if (subscription.name == primaryHost && !meta.profileTitle.isNullOrBlank()) {
                            meta.profileTitle
                        } else {
                            subscription.name
                        },
                        uploadBytes = if (meta.uploadBytes > 0L || meta.totalBytes > 0L) meta.uploadBytes else subscription.uploadBytes,
                        downloadBytes = if (meta.downloadBytes > 0L || meta.totalBytes > 0L) meta.downloadBytes else subscription.downloadBytes,
                        totalBytes = if (meta.totalBytes > 0L) meta.totalBytes else subscription.totalBytes,
                        expireTimestampSec = if (meta.expireTimestampSec > 0L) meta.expireTimestampSec else subscription.expireTimestampSec,
                        announcement = meta.announcement.ifBlank { subscription.announcement },
                        lastUpdatedMillis = System.currentTimeMillis(),
                        lastSuccessfulUrl = response.url,
                        lastUpdateError = null
                    )

                    nodeDao.replaceSubscriptionNodes(subscriptionId, mergedNodes)
                    subDao.update(updatedSub)

                    LogBus.info(
                        "SubSync",
                        "Synced ${mergedNodes.size} servers via ${path.name} (${response.url})"
                    )

                    val event = SubscriptionUpdatedEvent(
                        subscriptionId = subscriptionId,
                        nodeCount = mergedNodes.size,
                        usedUrl = response.url,
                        triggeredByResetOrWatchdog = triggeredByResetOrWatchdog
                    )
                    UpdaterEvents.emitUpdated(event)
                    notifyVpnServiceOfUpdate(subscriptionId, triggeredByResetOrWatchdog)

                    return@withContext SyncResult.Success(
                        subscription = updatedSub,
                        nodeCount = mergedNodes.size,
                        usedUrl = response.url,
                        usedDirectNetwork = path == FetchPath.DIRECT_PHYSICAL
                    )
                }
            }

            subDao.update(subscription.copy(lastUpdateError = lastErrorMessage))
            LogBus.error("SubSync", "Sync failed for '${subscription.name}': $lastErrorMessage")
            SyncResult.Failure(lastErrorMessage)
        }
    }

    /**
     * Syncs all auto-update-enabled subscriptions that are either forced (daily reset / manual)
     * or stale past today's reset time / interval.
     */
    suspend fun syncAllDueSubscriptions(
        force: Boolean = false,
        triggeredByResetOrWatchdog: Boolean = false
    ): Int = withContext(Dispatchers.IO) {
        val settings = prefs.currentSettings()
        val subs = db.subscriptionDao().getAll().filter {
            it.autoUpdateEnabled && !it.primaryUrl.startsWith("manual://")
        }
        var successCount = 0
        for (sub in subs) {
            val isStaleAfterReset = ExactUpdateScheduler.isStaleAfterDailyReset(
                lastUpdatedMillis = sub.lastUpdatedMillis,
                resetHour = settings.dailyResetHour,
                resetMinute = settings.dailyResetMinute
            )
            val intervalMs = sub.updateIntervalMinutes.coerceAtLeast(15) * 60_000L
            val isIntervalDue = (System.currentTimeMillis() - sub.lastUpdatedMillis) >= intervalMs

            if (force || isStaleAfterReset || isIntervalDue) {
                val res = syncSubscription(
                    subscriptionId = sub.id,
                    triggeredByResetOrWatchdog = triggeredByResetOrWatchdog || isStaleAfterReset
                )
                if (res is SyncResult.Success) successCount++
            }
        }
        successCount
    }

    private fun notifyVpnServiceOfUpdate(subscriptionId: Long, forceHotReload: Boolean) {
        val intent = Intent(UpdaterEvents.ACTION_SUBSCRIPTION_UPDATED).apply {
            setPackage(context.packageName)
            putExtra(UpdaterEvents.EXTRA_SUBSCRIPTION_ID, subscriptionId)
            putExtra(UpdaterEvents.EXTRA_FORCE_HOT_RELOAD, forceHotReload)
        }
        context.sendBroadcast(intent)
    }
}

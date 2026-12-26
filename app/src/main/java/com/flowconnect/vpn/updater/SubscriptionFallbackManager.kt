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
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

sealed class SyncResult {
    data class Success(
        val subscription: SubscriptionEntity,
        val nodeCount: Int,
        val usedUrl: String,
        val usedDirectNetwork: Boolean
    ) : SyncResult()

    data class Failure(val reason: String) : SyncResult()
}

sealed class AddSubscriptionResult {
    data class SavedAndSynced(
        val subscription: SubscriptionEntity,
        val nodeCount: Int,
        val usedUrl: String
    ) : AddSubscriptionResult()

    /**
     * Subscription was validly parsed and SAVED to Room immediately so it appears in the UI,
     * even though the initial network fetch failed. The auto-retry backoff engine takes over.
     */
    data class SavedPendingRetry(
        val subscription: SubscriptionEntity,
        val errorReason: String
    ) : AddSubscriptionResult()

    data class InvalidInput(val reason: String) : AddSubscriptionResult()
}

data class NormalizedSubscriptionUrl(
    val fetchUrl: String,
    val host: String,
    val fragmentName: String?
)

class SubscriptionFallbackManager(private val context: Context) {

    private val db = FlowConnectApp.instance.database
    private val prefs = FlowConnectApp.instance.preferences
    private val directClient = DirectNetworkClient(context)

    companion object {
        // Per-subscription mutex map so refreshing sub A never blocks adding/refreshing sub B!
        private val perSubLocks = java.util.concurrent.ConcurrentHashMap<Long, Mutex>()

        private fun lockFor(subId: Long): Mutex =
            perSubLocks.computeIfAbsent(subId) { Mutex() }

        /**
         * Builds ordered fallback mirror list (pure JVM-testable):
         * 1. Last known working URL (fastest hit)
         * 2. Primary URL
         * 3. Explicit user backup URLs
         * 4. Optional auto-derived mirrors (only if explicitly enabled & host is a domain)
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
                val parsed = subscription.primaryUrl.trim().toHttpUrlOrNull()
                val host = parsed?.host
                if (!host.isNullOrBlank() && !isIpAddress(host)) {
                    val rootHost = host.removePrefix("sub.")
                    val pathAndQuery = buildString {
                        append(parsed.encodedPath)
                        if (!parsed.encodedQuery.isNullOrBlank()) {
                            append("?")
                            append(parsed.encodedQuery)
                        }
                    }
                    val portSuffix = if ((parsed.scheme == "https" && parsed.port != 443) ||
                        (parsed.scheme == "http" && parsed.port != 80)
                    ) {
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

        /**
         * Resilient URL normalizer supporting:
         * - Leading/trailing whitespace, newlines, UTF-8 BOM
         * - Multi-line text containing an http(s):// link (e.g. copied from Telegram)
         * - Deep link wrappers (sub://, v2rayng://install-sub?url=, hiddify://import/, happ://add/, flowconnect://)
         * - Both http:// and https:// URLs
         * - Subdomains with underscores, IPv4/IPv6, custom ports
         * - UTF-8 / space-containing #fragment (extracted cleanly as optional profile name & stripped from fetch URL!)
         */
        fun normalizeUrlDetailed(raw: String): NormalizedSubscriptionUrl? {
            var cleaned = ConfigLinkParser.stripBom(raw).trim()
            if (cleaned.isBlank()) return null

            // Unwrap sub://<base64>
            if (cleaned.startsWith("sub://", ignoreCase = true)) {
                val decoded = ConfigLinkParser.safeBase64Decode(cleaned.substring(6).substringBefore("#"))
                if (!decoded.isNullOrBlank()) cleaned = decoded.trim()
            }

            // Unwrap v2rayng:// / hiddify:// / happ:// / flowconnect:// wrapper links
            val lower = cleaned.lowercase()
            if (lower.startsWith("v2rayng://") || lower.startsWith("hiddify://") ||
                lower.startsWith("happ://") || lower.startsWith("flowconnect://")
            ) {
                val urlParamMatch = Regex("[?&]url=([^&#\\s]+)", RegexOption.IGNORE_CASE).find(cleaned)
                if (urlParamMatch != null) {
                    cleaned = ConfigLinkParser.decodePercent(urlParamMatch.groupValues[1], plusAsSpace = false).trim()
                } else {
                    val embedded = Regex("https?://\\S+", RegexOption.IGNORE_CASE).find(cleaned)?.value
                    if (embedded != null) cleaned = embedded
                }
            }

            // If user pasted multi-line message (e.g. from Telegram), extract the http(s):// line
            if (cleaned.contains('\n') || cleaned.contains('\r') || cleaned.contains(' ')) {
                val httpMatch = Regex("https?://[^\\s]+", RegexOption.IGNORE_CASE).find(cleaned)
                if (httpMatch != null) {
                    // Preserve any #fragment on the same line after the match
                    val lineStart = cleaned.lastIndexOf('\n', httpMatch.range.first).let { if (it < 0) 0 else it + 1 }
                    val lineEnd = cleaned.indexOf('\n', httpMatch.range.first).let { if (it < 0) cleaned.length else it }
                    val fullLine = cleaned.substring(lineStart, lineEnd).trim()
                    val urlIndex = fullLine.indexOf(httpMatch.value)
                    cleaned = if (urlIndex >= 0) fullLine.substring(urlIndex).trim() else httpMatch.value
                } else {
                    // Single non-space token without scheme?
                    val firstLine = cleaned.lineSequence().map { it.trim() }.firstOrNull { it.isNotBlank() } ?: return null
                    if (firstLine.contains(' ')) return null
                    cleaned = firstLine
                }
            }

            // Split optional #fragment BEFORE parsing with OkHttp HttpUrl (spaces/Persian in fragment are valid remarks)
            val hashIdx = cleaned.indexOf('#')
            val urlWithoutFragment = if (hashIdx >= 0) cleaned.substring(0, hashIdx).trim() else cleaned
            val rawFragment = if (hashIdx >= 0) cleaned.substring(hashIdx + 1).trim() else ""
            val fragmentName = ConfigLinkParser.decodePercent(rawFragment, plusAsSpace = false)
                .trim()
                .takeIf { it.isNotBlank() }

            if (urlWithoutFragment.isBlank()) return null

            val withScheme = if (urlWithoutFragment.startsWith("http://", true) ||
                urlWithoutFragment.startsWith("https://", true)
            ) {
                urlWithoutFragment
            } else if (urlWithoutFragment.contains('.') && !urlWithoutFragment.contains("://")) {
                "https://$urlWithoutFragment"
            } else {
                return null
            }

            // Remove stray invisible control characters / whitespace inside the URL
            val sanitized = withScheme.replace(Regex("[\\u200B-\\u200D\\uFEFF\\r\\n\\t]"), "")
            val parsed = sanitized.toHttpUrlOrNull() ?: return null
            if (parsed.host.isBlank()) return null

            return NormalizedSubscriptionUrl(
                fetchUrl = parsed.toString(),
                host = parsed.host,
                fragmentName = fragmentName
            )
        }

        fun normalizeUrl(raw: String): String? = normalizeUrlDetailed(raw)?.fetchUrl

        /**
         * Returns true if input contains one or more raw proxy links (VLESS/VMess/Trojan/SS)
         * or a Base64-encoded payload that decodes to valid proxy links.
         */
        fun containsDirectConfigs(raw: String): Boolean {
            val cleaned = ConfigLinkParser.stripBom(raw).trim()
            if (cleaned.isBlank()) return false
            if (ConfigLinkParser.isDirectConfigUri(cleaned)) return true
            if (cleaned.lineSequence().any { ConfigLinkParser.isDirectConfigUri(it) }) return true
            // Check raw Base64 payload pasted directly
            if (!cleaned.startsWith("http://", true) && !cleaned.startsWith("https://", true)) {
                val decoded = ConfigLinkParser.safeBase64Decode(cleaned)
                if (decoded != null && decoded.lineSequence().any { ConfigLinkParser.isDirectConfigUri(it) }) {
                    return true
                }
            }
            return false
        }

        private fun isIpAddress(host: String): Boolean {
            return Regex("^\\d{1,3}(\\.\\d{1,3}){3}$").matches(host) || host.contains(":")
        }
    }

    /**
     * Imports either raw config URI(s) or an HTTP(S) subscription URL.
     *
     * CRITICAL GUARANTEE (Zero Silent Failures):
     * - Trims/normalizes input cleanly (both http:// and https:// allowed).
     * - Saves the subscription to Room IMMEDIATELY before fetching so it NEVER vanishes from UI.
     * - If initial fetch fails, keeps the subscription saved with exact error message and returns
     *   [AddSubscriptionResult.SavedPendingRetry] so the auto-retry backoff engine takes over!
     */
    suspend fun addOrImport(
        rawInput: String,
        customName: String = "",
        backupUrls: List<String> = emptyList()
    ): AddSubscriptionResult = withContext(Dispatchers.IO) {
        val cleanedInput = ConfigLinkParser.stripBom(rawInput).trim()
        if (cleanedInput.isBlank()) {
            return@withContext AddSubscriptionResult.InvalidInput("Subscription URL or config link cannot be empty")
        }

        val subDao = db.subscriptionDao()
        val nodeDao = db.serverNodeDao()

        // Case A: User pasted direct config URI(s) or Base64 config block
        if (containsDirectConfigs(cleanedInput)) {
            val previewNodes = ConfigLinkParser.parseSubscriptionPayload(0L, cleanedInput)
            if (previewNodes.isEmpty()) {
                return@withContext AddSubscriptionResult.InvalidInput("No valid VLESS/VMess/Trojan/SS configs found")
            }
            val subName = customName.trim().ifBlank {
                if (previewNodes.size == 1) previewNodes.first().name else "Manual Config (${previewNodes.size})"
            }
            val subId = subDao.insertAndSelect(
                SubscriptionEntity(
                    name = subName,
                    primaryUrl = "manual://local",
                    lastUpdatedMillis = System.currentTimeMillis(),
                    autoUpdateEnabled = false,
                    isSelected = true
                )
            )
            val savedNodes = previewNodes.map { it.copy(subscriptionId = subId) }
            nodeDao.replaceSubscriptionNodes(subId, savedNodes)
            val inserted = subDao.getById(subId)!!
            LogBus.info("SubAdd", "Imported ${savedNodes.size} manual server(s) into '$subName'")
            return@withContext AddSubscriptionResult.SavedAndSynced(inserted, savedNodes.size, "manual://local")
        }

        // Case B: HTTP / HTTPS subscription URL
        val normalized = normalizeUrlDetailed(cleanedInput)
            ?: return@withContext AddSubscriptionResult.InvalidInput(
                "Invalid URL — enter a valid http:// or https:// subscription link or config URI"
            )

        val normalizedBackups = backupUrls
            .mapNotNull { normalizeUrl(it) }
            .filter { it != normalized.fetchUrl }
            .distinct()

        val initialName = customName.trim()
            .ifBlank { normalized.fragmentName.orEmpty() }
            .ifBlank { normalized.host }

        // Save to Room IMMEDIATELY so the user sees it in the list right away (atomic selection)
        val newId = subDao.insertAndSelect(
            SubscriptionEntity(
                name = initialName,
                primaryUrl = normalized.fetchUrl,
                backupUrls = normalizedBackups,
                lastUpdateError = null,
                isSelected = true
            )
        )
        LogBus.info("SubAdd", "Saved subscription #$newId '$initialName' (${normalized.fetchUrl}) — starting initial fetch")

        when (val syncResult = syncSubscription(subscriptionId = newId, triggeredByResetOrWatchdog = false)) {
            is SyncResult.Success -> {
                AddSubscriptionResult.SavedAndSynced(
                    subscription = syncResult.subscription,
                    nodeCount = syncResult.nodeCount,
                    usedUrl = syncResult.usedUrl
                )
            }
            is SyncResult.Failure -> {
                val saved = subDao.getById(newId) ?: SubscriptionEntity(
                    id = newId,
                    name = initialName,
                    primaryUrl = normalized.fetchUrl,
                    backupUrls = normalizedBackups,
                    lastUpdateError = syncResult.reason,
                    isSelected = true
                )
                AddSubscriptionResult.SavedPendingRetry(
                    subscription = saved,
                    errorReason = syncResult.reason
                )
            }
        }
    }

    /**
     * Updates an existing subscription's name, primary URL, and backup mirrors cleanly.
     */
    suspend fun updateSubscriptionDetails(
        subscriptionId: Long,
        customName: String,
        rawPrimaryUrl: String,
        backupUrls: List<String>
    ): Result<SubscriptionEntity> = withContext(Dispatchers.IO) {
        val subDao = db.subscriptionDao()
        val existing = subDao.getById(subscriptionId)
            ?: return@withContext Result.failure(IllegalArgumentException("Subscription not found"))

        if (existing.primaryUrl.startsWith("manual://")) {
            val updated = existing.copy(name = customName.trim().ifBlank { existing.name })
            subDao.update(updated)
            return@withContext Result.success(updated)
        }

        val normalized = normalizeUrlDetailed(rawPrimaryUrl)
            ?: return@withContext Result.failure(IllegalArgumentException("Invalid subscription URL"))

        val normalizedBackups = backupUrls
            .mapNotNull { normalizeUrl(it) }
            .filter { it != normalized.fetchUrl }
            .distinct()

        val updated = existing.copy(
            name = customName.trim().ifBlank { normalized.fragmentName ?: normalized.host },
            primaryUrl = normalized.fetchUrl,
            backupUrls = normalizedBackups,
            lastSuccessfulUrl = if (existing.primaryUrl == normalized.fetchUrl) existing.lastSuccessfulUrl else "",
            lastUpdateError = null
        )
        subDao.update(updated)
        Result.success(updated)
    }

    /**
     * Synchronizes a single subscription using Smart Dual-Path Fetching:
     * - When FlowConnect VPN is OFF (including when another VPN app is ON):
     *   Tries SYSTEM_DEFAULT first, then falls back to DIRECT_PHYSICAL.
     * - When FlowConnect VPN is ON (including dead/rotated tunnel):
     *   Tries DIRECT_PHYSICAL first (physical SocketFactory + DNS outside TUN), then LOCAL_PROXY, then SYSTEM_DEFAULT.
     *
     * Never overwrites existing valid servers if fetch or parse fails!
     */
    suspend fun syncSubscription(
        subscriptionId: Long,
        triggeredByResetOrWatchdog: Boolean = false
    ): SyncResult = lockFor(subscriptionId).withLock {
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
            val candidates = buildCandidateUrls(
                subscription = subscription,
                autoGenerateMirrors = settings.autoGenerateMirrors
            )
            if (candidates.isEmpty()) {
                val err = "No valid HTTP/HTTPS subscription URLs configured"
                subDao.update(subscription.copy(lastUpdateError = err))
                return@withContext SyncResult.Failure(err)
            }

            val isOwnVpnActive = VpnRuntimeState.current.isTunnelActive
            val fetchPaths = DirectNetworkClient.resolveFetchOrder(
                isOwnVpnActive = isOwnVpnActive,
                directBypassEnabled = settings.directBypassSubUpdate
            )

            LogBus.info(
                "SubSync",
                "Syncing '${subscription.name}' (${candidates.size} URL(s), paths=${fetchPaths.joinToString("->")}, ownVpn=$isOwnVpnActive)"
            )

            var primaryError: String? = null
            var lastErrorMessage = "Could not reach subscription server"

            for (path in fetchPaths) {
                for (candidateUrl in candidates) {
                    val fetchResult = directClient.fetchSubscriptionPayload(
                        url = candidateUrl,
                        path = path
                    )

                    if (fetchResult.isFailure) {
                        val msg = fetchResult.exceptionOrNull()?.message ?: lastErrorMessage
                        if (primaryError == null && candidateUrl == subscription.primaryUrl) {
                            primaryError = msg
                        }
                        lastErrorMessage = msg
                        continue
                    }

                    val response = fetchResult.getOrThrow()
                    val parsedNodes = ConfigLinkParser.parseSubscriptionPayload(subscriptionId, response.body)
                    if (parsedNodes.isEmpty()) {
                        val parseErr = "Parse error: No valid configs in response (HTTP ${response.statusCode})"
                        if (primaryError == null && candidateUrl == subscription.primaryUrl) {
                            primaryError = parseErr
                        }
                        lastErrorMessage = parseErr
                        LogBus.error("SubSync", "$parseErr ($candidateUrl)")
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
                    val primaryHost = subscription.primaryUrl.toHttpUrlOrNull()?.host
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
                        "Synced ${mergedNodes.size} servers for '${updatedSub.name}' via ${path.name} (${response.url})"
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

            // Prefer the primary URL's exact error over a derived mirror's DNS failure so users see the REAL reason!
            val reportedError = primaryError ?: lastErrorMessage
            subDao.update(subscription.copy(lastUpdateError = reportedError))
            LogBus.error("SubSync", "Sync failed for '${subscription.name}': $reportedError")
            SyncResult.Failure(reportedError)
        }
    }

    /**
     * Syncs all auto-update-enabled subscriptions that are due, kicking off the exact
     * backoff retry engine for any subscription that fails.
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
                when (res) {
                    is SyncResult.Success -> successCount++
                    is SyncResult.Failure -> {
                        // Engage exact 10 -> 20 -> 40 -> 80 -> 160 -> 320 -> 300s -> 10... retry engine!
                        FlowConnectApp.instance.autoRefreshManager.scheduleRetryAfterInitialFailure(
                            subscriptionId = sub.id,
                            initialError = res.reason,
                            triggeredByResetOrWatchdog = triggeredByResetOrWatchdog || isStaleAfterReset
                        )
                    }
                }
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

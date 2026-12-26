package com.flowconnect.vpn.updater

import android.content.Context
import com.flowconnect.vpn.FlowConnectApp
import com.flowconnect.vpn.core.LogBus
import com.flowconnect.vpn.data.model.SubscriptionSyncStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

data class AutoRefreshStatus(
    val status: SubscriptionSyncStatus = SubscriptionSyncStatus.IDLE,
    val subscriptionId: Long = -1L,
    val remainingSeconds: Long = 0L,
    val scheduledDelaySeconds: Long = 0L,
    val attemptNumber: Int = 0,
    val isCooldownCycle: Boolean = false,
    val lastError: String? = null
) {
    val isActiveRetry: Boolean
        get() = status == SubscriptionSyncStatus.RETRYING ||
            status == SubscriptionSyncStatus.PAUSED_OFFLINE ||
            status == SubscriptionSyncStatus.SYNCING
}

/**
 * Pure-Kotlin, 100% JVM-testable auto-refresh retry state machine implementing the exact
 * `10s -> 20s -> 40s -> 80s -> 160s -> 320s -> 300s cooldown -> 10s -> 20s...` backoff engine.
 *
 * Guarantees:
 * - Resets backoff cleanly to 10s on ANY success.
 * - Pauses cleanly when physical internet is offline, and immediately resets + retries on restore.
 * - Preempts waiting countdowns immediately on manual refresh.
 */
class AutoRefreshEngine(
    private val scope: CoroutineScope,
    private val isPhysicalOnline: () -> Boolean,
    private val attemptSync: suspend (subscriptionId: Long, triggeredByResetOrWatchdog: Boolean) -> SyncResult,
    private val sleepSeconds: suspend (seconds: Long, onTick: (remainingSec: Long) -> Unit) -> Unit = { totalSec, onTick ->
        var remaining = totalSec
        while (remaining > 0L) {
            onTick(remaining)
            delay(1_000L)
            remaining--
        }
        onTick(0L)
    }
) {
    private val _status = MutableStateFlow(AutoRefreshStatus())
    val status: StateFlow<AutoRefreshStatus> = _status.asStateFlow()

    private val schedules = ConcurrentHashMap<Long, RetryBackoffSchedule>()
    private val activeJobs = ConcurrentHashMap<Long, Job>()

    private val onlineLock = Any()
    @Volatile
    private var onlineGate: CompletableDeferred<Unit>? = null

    fun scheduleFor(subscriptionId: Long): RetryBackoffSchedule {
        return schedules.computeIfAbsent(subscriptionId) { RetryBackoffSchedule() }
    }

    /**
     * Triggers an immediate refresh for [subscriptionId].
     * If [resetBackoff] is true (e.g. manual refresh or freshly added subscription), cancels any
     * sleeping retry loop and resets the backoff schedule back to step 0 (10s).
     * If the attempt fails, automatically enters the exact cyclic backoff retry loop unless
     * [startRetryLoopOnFailure] is false.
     */
    fun triggerRefresh(
        subscriptionId: Long,
        triggeredByResetOrWatchdog: Boolean,
        resetBackoff: Boolean = true,
        startRetryLoopOnFailure: Boolean = true
    ): Job {
        val schedule = scheduleFor(subscriptionId)
        if (resetBackoff) {
            schedule.reset()
        }

        activeJobs.remove(subscriptionId)?.cancel()

        val job = scope.launch {
            var attempt = 0
            try {
                while (true) {
                    // Check physical internet before attempting network I/O
                    if (!isPhysicalOnline()) {
                        _status.value = AutoRefreshStatus(
                            status = SubscriptionSyncStatus.PAUSED_OFFLINE,
                            subscriptionId = subscriptionId,
                            attemptNumber = attempt,
                            lastError = _status.value.lastError
                        )
                        LogBus.info("AutoRefresh", "Physical internet offline — pausing retry for sub #$subscriptionId")
                        awaitInternetRestored()
                        // Internet returned: reset backoff and attempt immediately!
                        schedule.reset()
                        attempt = 0
                        LogBus.info("AutoRefresh", "Physical internet restored — resetting backoff and retrying sub #$subscriptionId")
                    }

                    attempt++
                    _status.value = AutoRefreshStatus(
                        status = SubscriptionSyncStatus.SYNCING,
                        subscriptionId = subscriptionId,
                        attemptNumber = attempt,
                        lastError = _status.value.lastError
                    )

                    val result = attemptSync(subscriptionId, triggeredByResetOrWatchdog)
                    when (result) {
                        is SyncResult.Success -> {
                            schedule.reset()
                            _status.value = AutoRefreshStatus(
                                status = SubscriptionSyncStatus.IDLE,
                                subscriptionId = subscriptionId,
                                attemptNumber = 0,
                                lastError = null
                            )
                            LogBus.info("AutoRefresh", "Subscription #$subscriptionId synced (${result.nodeCount} servers) — backoff reset")
                            return@launch
                        }
                        is SyncResult.Failure -> {
                            if (!startRetryLoopOnFailure) {
                                _status.value = AutoRefreshStatus(
                                    status = SubscriptionSyncStatus.ERROR,
                                    subscriptionId = subscriptionId,
                                    attemptNumber = attempt,
                                    lastError = result.reason
                                )
                                return@launch
                            }

                            // If internet dropped during the attempt, pause cleanly until online
                            if (!isPhysicalOnline()) {
                                _status.value = AutoRefreshStatus(
                                    status = SubscriptionSyncStatus.PAUSED_OFFLINE,
                                    subscriptionId = subscriptionId,
                                    attemptNumber = attempt,
                                    lastError = result.reason
                                )
                                LogBus.info("AutoRefresh", "Offline after failed attempt — waiting for internet")
                                awaitInternetRestored()
                                schedule.reset()
                                attempt = 0
                                continue
                            }

                            val step = schedule.nextStep()
                            val label = if (step.isCooldown) {
                                "5m cooldown (${step.delaySeconds}s) before restarting 10s cycle"
                            } else {
                                "${step.delaySeconds}s"
                            }
                            LogBus.error(
                                "AutoRefresh",
                                "Sub #$subscriptionId failed (${result.reason}) — retrying in $label"
                            )

                            sleepSeconds(step.delaySeconds) { remaining ->
                                _status.value = AutoRefreshStatus(
                                    status = SubscriptionSyncStatus.RETRYING,
                                    subscriptionId = subscriptionId,
                                    remainingSeconds = remaining,
                                    scheduledDelaySeconds = step.delaySeconds,
                                    attemptNumber = attempt,
                                    isCooldownCycle = step.isCooldown,
                                    lastError = result.reason
                                )
                            }
                        }
                    }
                }
            } catch (_: CancellationException) {
                // Preempted by manual refresh, delete, or shutdown
            } finally {
                val currentJob = coroutineContext[Job]
                if (activeJobs[subscriptionId] === currentJob) {
                    activeJobs.remove(subscriptionId)
                }
            }
        }

        activeJobs[subscriptionId] = job
        return job
    }

    /**
     * Enters the exact backoff retry loop right after an initial attempt ALREADY failed
     * (e.g., user just added a subscription whose initial fetch failed — starts waiting 10s,
     * then 20s, 40s, 80s, 160s, 320s, 300s cooldown, 10s...).
     */
    fun scheduleRetryAfterInitialFailure(
        subscriptionId: Long,
        initialError: String,
        triggeredByResetOrWatchdog: Boolean = false
    ): Job {
        val schedule = scheduleFor(subscriptionId)
        schedule.reset()
        activeJobs.remove(subscriptionId)?.cancel()

        val job = scope.launch {
            var attempt = 1
            var lastError = initialError
            try {
                while (true) {
                    if (!isPhysicalOnline()) {
                        _status.value = AutoRefreshStatus(
                            status = SubscriptionSyncStatus.PAUSED_OFFLINE,
                            subscriptionId = subscriptionId,
                            attemptNumber = attempt,
                            lastError = lastError
                        )
                        LogBus.info("AutoRefresh", "Offline — pausing retry for sub #$subscriptionId until internet returns")
                        awaitInternetRestored()
                        schedule.reset()
                        attempt = 0
                    } else {
                        val step = schedule.nextStep()
                        val label = if (step.isCooldown) {
                            "5m cooldown (${step.delaySeconds}s) before restarting 10s cycle"
                        } else {
                            "${step.delaySeconds}s"
                        }
                        LogBus.info("AutoRefresh", "Retrying sub #$subscriptionId in $label")
                        sleepSeconds(step.delaySeconds) { remaining ->
                            _status.value = AutoRefreshStatus(
                                status = SubscriptionSyncStatus.RETRYING,
                                subscriptionId = subscriptionId,
                                remainingSeconds = remaining,
                                scheduledDelaySeconds = step.delaySeconds,
                                attemptNumber = attempt,
                                isCooldownCycle = step.isCooldown,
                                lastError = lastError
                            )
                        }
                    }

                    attempt++
                    _status.value = AutoRefreshStatus(
                        status = SubscriptionSyncStatus.SYNCING,
                        subscriptionId = subscriptionId,
                        attemptNumber = attempt,
                        lastError = lastError
                    )

                    when (val result = attemptSync(subscriptionId, triggeredByResetOrWatchdog)) {
                        is SyncResult.Success -> {
                            schedule.reset()
                            _status.value = AutoRefreshStatus(
                                status = SubscriptionSyncStatus.IDLE,
                                subscriptionId = subscriptionId,
                                attemptNumber = 0,
                                lastError = null
                            )
                            LogBus.info("AutoRefresh", "Retry succeeded for sub #$subscriptionId (${result.nodeCount} servers)")
                            return@launch
                        }
                        is SyncResult.Failure -> {
                            lastError = result.reason
                        }
                    }
                }
            } catch (_: CancellationException) {
                // Cancelled cleanly
            } finally {
                val currentJob = coroutineContext[Job]
                if (activeJobs[subscriptionId] === currentJob) {
                    activeJobs.remove(subscriptionId)
                }
            }
        }

        activeJobs[subscriptionId] = job
        return job
    }

    /**
     * Called when ConnectivityManager reports physical internet is back.
     * Unblocks any paused retry loop and resets backoff cleanly.
     */
    fun notifyPhysicalInternetRestored() {
        val gate = synchronized(onlineLock) {
            onlineGate.also { onlineGate = null }
        }
        gate?.complete(Unit)
    }

    /**
     * Cancels any active retry loop for [subscriptionId] (e.g., on delete or manual success).
     */
    fun cancelFor(subscriptionId: Long) {
        activeJobs.remove(subscriptionId)?.cancel()
        schedules.remove(subscriptionId)
        if (_status.value.subscriptionId == subscriptionId) {
            _status.value = AutoRefreshStatus()
        }
    }

    fun isRetrying(subscriptionId: Long): Boolean {
        val job = activeJobs[subscriptionId]
        return job != null && job.isActive
    }

    private suspend fun awaitInternetRestored() {
        val deferred = synchronized(onlineLock) {
            val existing = onlineGate
            if (existing != null && !existing.isCompleted) {
                existing
            } else {
                CompletableDeferred<Unit>().also { onlineGate = it }
            }
        }
        deferred.await()
    }
}

/**
 * Application-wide Android manager wiring [AutoRefreshEngine] to [SubscriptionFallbackManager],
 * [DirectNetworkClient], and live physical-network recovery callbacks.
 */
class SubscriptionAutoRefreshManager(context: Context) {

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val directClient = DirectNetworkClient(appContext)
    private val fallbackManager = SubscriptionFallbackManager(appContext)

    private val engine = AutoRefreshEngine(
        scope = scope,
        isPhysicalOnline = { directClient.hasPhysicalInternet() },
        attemptSync = { subId, triggeredByResetOrWatchdog ->
            fallbackManager.syncSubscription(
                subscriptionId = subId,
                triggeredByResetOrWatchdog = triggeredByResetOrWatchdog
            )
        }
    )

    val status: StateFlow<AutoRefreshStatus> = engine.status

    init {
        DirectNetworkClient.ensurePhysicalNetworkTracker(appContext) {
            onPhysicalNetworkAvailable()
        }
    }

    fun triggerRefreshWithBackoff(
        subscriptionId: Long,
        triggeredByResetOrWatchdog: Boolean = false,
        resetBackoff: Boolean = true
    ): Job {
        return engine.triggerRefresh(
            subscriptionId = subscriptionId,
            triggeredByResetOrWatchdog = triggeredByResetOrWatchdog,
            resetBackoff = resetBackoff,
            startRetryLoopOnFailure = true
        )
    }

    fun scheduleRetryAfterInitialFailure(
        subscriptionId: Long,
        initialError: String,
        triggeredByResetOrWatchdog: Boolean = false
    ): Job {
        return engine.scheduleRetryAfterInitialFailure(
            subscriptionId = subscriptionId,
            initialError = initialError,
            triggeredByResetOrWatchdog = triggeredByResetOrWatchdog
        )
    }

    /**
     * Runs a single immediate sync (used by manual tap / UI) and cleanly integrates with the
     * backoff engine: cancels any active retry countdown, resets backoff on success, or starts
     * the exact 10 -> 20 -> 40 -> 80 -> 160 -> 320 -> 300s -> 10... retry loop on failure.
     */
    suspend fun manualRefreshNow(subscriptionId: Long): SyncResult {
        engine.cancelFor(subscriptionId)
        val result = fallbackManager.syncSubscription(
            subscriptionId = subscriptionId,
            triggeredByResetOrWatchdog = false
        )
        if (result is SyncResult.Failure) {
            engine.scheduleRetryAfterInitialFailure(
                subscriptionId = subscriptionId,
                initialError = result.reason,
                triggeredByResetOrWatchdog = false
            )
        }
        return result
    }

    fun onSubscriptionDeleted(subscriptionId: Long) {
        engine.cancelFor(subscriptionId)
    }

    fun onPhysicalNetworkAvailable() {
        engine.notifyPhysicalInternetRestored()
        // Also check any subscriptions stale past today's daily reset window or having lastUpdateError
        scope.launch {
            runCatching {
                val db = FlowConnectApp.instance.database
                val settings = FlowConnectApp.instance.preferences.currentSettings()
                val subs = db.subscriptionDao().getAll().filter {
                    it.autoUpdateEnabled && !it.primaryUrl.startsWith("manual://")
                }
                for (sub in subs) {
                    val isStale = ExactUpdateScheduler.isStaleAfterDailyReset(
                        lastUpdatedMillis = sub.lastUpdatedMillis,
                        resetHour = settings.dailyResetHour,
                        resetMinute = settings.dailyResetMinute
                    )
                    val hasPendingError = !sub.lastUpdateError.isNullOrBlank()
                    if ((isStale || hasPendingError) && !engine.isRetrying(sub.id)) {
                        LogBus.info("NetRecovery", "Internet restored -> triggering auto-refresh for '${sub.name}'")
                        engine.triggerRefresh(
                            subscriptionId = sub.id,
                            triggeredByResetOrWatchdog = isStale,
                            resetBackoff = true,
                            startRetryLoopOnFailure = true
                        )
                    }
                }
            }
        }
    }
}

package com.flowconnect.vpn.updater

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

data class SubscriptionUpdatedEvent(
    val subscriptionId: Long,
    val nodeCount: Int,
    val usedUrl: String,
    val triggeredByResetOrWatchdog: Boolean
)

object UpdaterEvents {
    const val ACTION_SUBSCRIPTION_UPDATED = "com.flowconnect.vpn.ACTION_SUBSCRIPTION_UPDATED"
    const val EXTRA_SUBSCRIPTION_ID = "extra_subscription_id"
    const val EXTRA_FORCE_HOT_RELOAD = "extra_force_hot_reload"

    private val _events = MutableSharedFlow<SubscriptionUpdatedEvent>(extraBufferCapacity = 16)
    val events: SharedFlow<SubscriptionUpdatedEvent> = _events.asSharedFlow()

    fun emitUpdated(event: SubscriptionUpdatedEvent) {
        _events.tryEmit(event)
    }
}

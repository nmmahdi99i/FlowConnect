package com.flowconnect.vpn.updater

/**
 * Exact cyclic exponential retry backoff schedule for subscription auto-refresh:
 *
 * - Initial attempt fails -> retry after **10 seconds**
 * - Fails -> retry after **20 seconds**
 * - Fails -> retry after **40 seconds**
 * - Fails -> retry after **80 seconds**
 * - Fails -> retry after **160 seconds**
 * - Fails -> retry after **320 seconds**
 * - Fails after the 320s attempt -> **wait 5 minutes (300 seconds)**, then restart cycle from **10 seconds**
 *
 * Full cycle: `10 -> 20 -> 40 -> 80 -> 160 -> 320 -> 300 -> 10 -> 20 -> ...`
 * Resets cleanly to index 0 (10s) on any success, manual refresh, or physical internet restoration.
 */
class RetryBackoffSchedule {

    companion object {
        const val COOLDOWN_SECONDS: Long = 300L

        val SEQUENCE_SECONDS: List<Long> = listOf(
            10L,
            20L,
            40L,
            80L,
            160L,
            320L,
            COOLDOWN_SECONDS
        )
    }

    private var stepIndex: Int = 0

    data class BackoffStep(
        val delaySeconds: Long,
        val isCooldown: Boolean,
        val stepIndexBeforeAdvance: Int
    )

    /**
     * Records a failed attempt and returns the exact delay before the next attempt.
     */
    fun nextStep(): BackoffStep {
        val currentIdx = stepIndex
        val delay = SEQUENCE_SECONDS[currentIdx]
        val isCooldown = currentIdx == SEQUENCE_SECONDS.lastIndex
        stepIndex = (currentIdx + 1) % SEQUENCE_SECONDS.size
        return BackoffStep(
            delaySeconds = delay,
            isCooldown = isCooldown,
            stepIndexBeforeAdvance = currentIdx
        )
    }

    fun nextDelaySeconds(): Long = nextStep().delaySeconds

    fun currentStepIndex(): Int = stepIndex

    fun reset() {
        stepIndex = 0
    }
}

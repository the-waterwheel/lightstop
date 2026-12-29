package com.lightmeter.rawmeter

/** Allows a focus sample to settle before offering manual distance. */
internal class AutomaticDistanceFeedback(private val timeoutMs: Long = 4_000L) {
    private var waitingSinceMs: Long? = null

    fun reset() { waitingSinceMs = null }

    /** Null means there is no fallback to schedule. Zero means Auto cannot be used. */
    fun delayUntilFallback(
        status: DistanceMeasurementStatus,
        hasUsableDistance: Boolean,
        nowMs: Long,
    ): Long? {
        if (hasUsableDistance) {
            reset()
            return null
        }
        if (status == DistanceMeasurementStatus.UNSUPPORTED) return 0L
        val started = waitingSinceMs ?: nowMs.also { waitingSinceMs = it }
        return (timeoutMs - (nowMs - started)).coerceAtLeast(0L)
    }
}

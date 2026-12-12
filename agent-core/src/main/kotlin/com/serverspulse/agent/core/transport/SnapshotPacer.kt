package com.serverspulse.agent.core.transport

import com.serverspulse.agent.api.dto.CustomTelemetry
import com.serverspulse.agent.core.config.AgentConfig
import java.util.concurrent.TimeUnit

internal data class SnapshotThrottle(val retryAfterSeconds: Int?, val minimumSeconds: Int?)

internal class SnapshotPacer(
    private val configuredSeconds: Int,
    private val nanoTime: () -> Long = System::nanoTime
) {
    private var interval = configuredSeconds
    private var due = deadline(interval)
    private var inFlight = false
    private var retries = 0
    private var pending: CustomTelemetry? = null

    private fun deadline(seconds: Int) = nanoTime() + TimeUnit.SECONDS.toNanos(seconds.toLong())

    @Synchronized
    fun tryBegin(): Boolean {
        if (inFlight || nanoTime() - due < 0) return false
        inFlight = true
        due = deadline(interval)
        return true
    }

    // Preserve the original batch ID for backend deduplication. New events stay
    // in their bounded queues until this batch has finished.
    @Synchronized
    fun batch(drain: () -> CustomTelemetry?): CustomTelemetry? = pending ?: drain()

    @Synchronized
    fun finish(batch: CustomTelemetry?, throttle: SnapshotThrottle?): Boolean {
        inFlight = false
        if (throttle != null) {
            val cooldown = throttle.retryAfterSeconds
            val minimum = throttle.minimumSeconds ?: maxOf(AgentConfig.DEFAULT_INTERVAL_SECONDS, cooldown ?: 0)
            interval = maxOf(configuredSeconds, minimum)
            due = deadline(maxOf(configuredSeconds, cooldown ?: interval))
            if (batch != null && retries < 3) {
                retries++
                pending = batch
                return true
            }
        }
        retries = 0
        pending = null
        return throttle == null || batch == null
    }
}

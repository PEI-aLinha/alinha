package pt.alinha.core.aigateway.internal

import java.time.Clock
import java.time.Duration
import java.time.Instant

/**
 * Stops calling a service that keeps failing (#35): after [threshold] failures since the last success the circuit
 * opens and [allows] says no for [openFor]; then one call, the probe, is let through, and nothing else until it
 * reports back ([succeeded], [failed] or [refused]), which closes or reopens the circuit. Every allowed call must
 * report. The user's page then carries on without AI at once, instead of waiting for a timeout on every request.
 */
internal class CircuitBreaker(
    private val threshold: Int,
    private val openFor: Duration,
    private val clock: Clock,
) {
    init {
        require(threshold >= 1) { "threshold must be at least 1" }
    }

    private var failures = 0
    private var openUntil: Instant? = null
    private var probing = false

    @Synchronized
    fun allows(): Boolean {
        val until = openUntil ?: return true
        if (probing || clock.instant().isBefore(until)) return false
        probing = true // half open
        return true
    }

    @Synchronized
    fun succeeded() {
        failures = 0
        openUntil = null
        probing = false
    }

    @Synchronized
    fun failed() {
        failures += 1
        if (probing || failures >= threshold) openUntil = clock.instant().plus(openFor)
        probing = false
    }

    /**
     * The service answered but refused the request (a 4xx other than 429): not a failure; from a probe, proof that
     * it is back.
     */
    @Synchronized
    fun refused() {
        if (probing) succeeded()
    }
}

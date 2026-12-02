package pt.alinha.core.aigateway.internal

import java.time.Clock
import java.time.Duration
import java.time.Instant

/**
 * Stops calling a service that keeps failing (#35): after [threshold] consecutive failures the circuit opens and
 * [allows] says no for [openFor]; then one call is let through, and its outcome closes or reopens the circuit.
 * The user's page then carries on without AI at once, instead of waiting for a timeout on every request.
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

    @Synchronized
    fun allows(): Boolean {
        val until = openUntil ?: return true
        if (clock.instant().isBefore(until)) return false
        // Half open: let this call through; one more failure reopens the circuit at once.
        openUntil = null
        failures = threshold - 1
        return true
    }

    @Synchronized
    fun succeeded() {
        failures = 0
        openUntil = null
    }

    @Synchronized
    fun failed() {
        failures += 1
        if (failures >= threshold) openUntil = clock.instant().plus(openFor)
    }
}

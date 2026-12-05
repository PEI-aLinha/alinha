package pt.alinha.core.aigateway.internal

import java.time.Clock
import java.time.Duration
import java.time.Instant

/**
 * After [threshold] consecutive failures the circuit opens for [openFor]: calls are refused at once instead of each
 * waiting for the read timeout inside a user request (#35). After that one call is let through; if it succeeds the
 * circuit closes, otherwise it opens again.
 */
class CircuitBreaker(
    private val threshold: Int,
    private val openFor: Duration,
    private val clock: Clock = Clock.systemUTC(),
) {
    private var failures = 0
    private var openUntil: Instant? = null

    @Synchronized
    fun allows(): Boolean {
        val until = openUntil ?: return true
        if (clock.instant().isBefore(until)) return false
        // Half-open: let one call probe the service; further calls wait for its result.
        openUntil = clock.instant().plus(openFor)
        return true
    }

    @Synchronized
    fun succeeded() {
        failures = 0
        openUntil = null
    }

    @Synchronized
    fun failed() {
        failures++
        if (failures >= threshold) openUntil = clock.instant().plus(openFor)
    }
}

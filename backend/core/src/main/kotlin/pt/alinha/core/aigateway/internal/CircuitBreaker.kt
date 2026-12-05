package pt.alinha.core.aigateway.internal

import java.time.Clock
import java.time.Duration
import java.time.Instant

/**
 * Stops calling a service that keeps failing (#35): after [threshold] consecutive outages the circuit opens and
 * [tryAcquire] says no for [openFor]; then one call, the probe, is let through, and nothing else until it reports
 * back, which closes or reopens the circuit. The user's page then carries on without AI at once, instead of waiting
 * for a timeout on every request.
 *
 * Every allowed call gets a [Permit] and reports with it, exactly once. Only the probe's report decides a half-open
 * circuit: a straggler (a call let through before the circuit opened, finishing late) can neither close it while it is
 * open or probing, nor reopen it.
 */
internal class CircuitBreaker(
    private val threshold: Int,
    private val openFor: Duration,
    private val clock: Clock,
) {
    init {
        require(threshold >= 1) { "threshold must be at least 1" }
    }

    /** What an allowed call reports with. Compared by identity. */
    class Permit internal constructor()

    private var failures = 0
    private var openUntil: Instant? = null
    private var probe: Permit? = null

    /** A permit for one call, or null when the circuit is open or a probe is in flight. */
    @Synchronized
    fun tryAcquire(): Permit? {
        val until = openUntil ?: return Permit()
        if (probe != null || clock.instant().isBefore(until)) return null
        return Permit().also { probe = it } // half open
    }

    /** The service answered (with a draft or a refusal of this one request): it is up, so the count starts over. */
    @Synchronized
    fun succeeded(permit: Permit) {
        if (!decides(permit)) return
        failures = 0
        openUntil = null
        probe = null
    }

    /** No answer, a timeout, or a gateway-level 5xx (502, 503, 504): the service cannot take calls now. */
    @Synchronized
    fun failed(permit: Permit) {
        if (!decides(permit)) return
        failures += 1
        if (permit === probe || failures >= threshold) open()
    }

    /**
     * The call ended without saying whether the service is up (an unexpected error on our side). It does not count;
     * from the probe, it reopens the circuit rather than leave it waiting for a report that never comes.
     */
    @Synchronized
    fun inconclusive(permit: Permit) {
        if (permit === probe) open()
    }

    /** Closed: any report counts. Open or half open: only the probe's. */
    private fun decides(permit: Permit) = openUntil == null || permit === probe

    private fun open() {
        openUntil = clock.instant().plus(openFor)
        probe = null
        failures = 0
    }
}

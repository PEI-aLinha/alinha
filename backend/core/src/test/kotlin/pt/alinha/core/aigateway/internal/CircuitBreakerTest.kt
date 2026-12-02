package pt.alinha.core.aigateway.internal

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors

class CircuitBreakerTest {
    private val clock = MutableClock()
    private val openFor = Duration.ofSeconds(60)
    private val circuit = CircuitBreaker(threshold = 1, openFor = openFor, clock = clock)

    private fun openAndWait() {
        circuit.failed()
        clock.advance(openFor.plusSeconds(1))
    }

    @Test
    fun `half open, only one of many concurrent calls is let through`() {
        openAndWait()
        val pool = Executors.newFixedThreadPool(CALLS)
        val start = CountDownLatch(1)
        try {
            val answers = List(CALLS) { pool.submit(Callable { start.await(); circuit.allows() }) }
            start.countDown()

            assertThat(answers.map { it.get() }.count { it }).isEqualTo(1)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `no other call passes while the probe has not reported, however long it takes`() {
        openAndWait()
        assertThat(circuit.allows()).isTrue()

        clock.advance(openFor.multipliedBy(3))

        assertThat(circuit.allows()).isFalse()
    }

    @Test
    fun `a probe that succeeds closes the circuit`() {
        openAndWait()
        circuit.allows()
        circuit.succeeded()

        assertThat(circuit.allows()).isTrue()
        assertThat(circuit.allows()).isTrue()
    }

    @Test
    fun `a probe that fails reopens it, and a new probe is allowed later`() {
        openAndWait()
        circuit.allows()
        circuit.failed()

        assertThat(circuit.allows()).isFalse()
        clock.advance(openFor.plusSeconds(1))
        assertThat(circuit.allows()).isTrue()
    }

    @Test
    fun `a probe the service answers with a refusal closes the circuit`() {
        openAndWait()
        circuit.allows()
        circuit.refused()

        assertThat(circuit.allows()).isTrue()
        assertThat(circuit.allows()).isTrue()
    }

    @Test
    fun `a refusal while closed neither counts as a failure nor clears the count`() {
        val tolerant = CircuitBreaker(threshold = 2, openFor = openFor, clock = clock)
        tolerant.failed()
        tolerant.refused()
        assertThat(tolerant.allows()).isTrue()

        tolerant.failed()

        assertThat(tolerant.allows()).isFalse()
    }

    private companion object {
        const val CALLS = 16
    }
}

/** A clock the test moves by hand. */
internal class MutableClock(private var now: Instant = Instant.parse("2026-12-02T10:00:00Z")) : Clock() {
    fun advance(by: Duration) {
        now = now.plus(by)
    }

    override fun instant(): Instant = now
    override fun getZone(): ZoneId = ZoneOffset.UTC
    override fun withZone(zone: ZoneId?): Clock = this
}

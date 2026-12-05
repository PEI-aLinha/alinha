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

    private fun acquire(): CircuitBreaker.Permit = checkNotNull(circuit.tryAcquire()) { "the circuit refused the call" }

    private fun openAndWait() {
        circuit.failed(acquire())
        clock.advance(openFor.plusSeconds(1))
    }

    @Test
    fun `half open, only one of many concurrent calls is let through`() {
        openAndWait()
        val pool = Executors.newFixedThreadPool(CALLS)
        val start = CountDownLatch(1)
        try {
            val answers = List(CALLS) { pool.submit(Callable { start.await(); circuit.tryAcquire() }) }
            start.countDown()

            assertThat(answers.mapNotNull { it.get() }).hasSize(1)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `no other call passes while the probe has not reported, however long it takes`() {
        openAndWait()
        assertThat(circuit.tryAcquire()).isNotNull()

        clock.advance(openFor.multipliedBy(3))

        assertThat(circuit.tryAcquire()).isNull()
    }

    @Test
    fun `a probe that succeeds closes the circuit`() {
        openAndWait()
        circuit.succeeded(acquire())

        assertThat(circuit.tryAcquire()).isNotNull()
        assertThat(circuit.tryAcquire()).isNotNull()
    }

    @Test
    fun `a probe that fails reopens it, and a new probe is allowed later`() {
        openAndWait()
        circuit.failed(acquire())

        assertThat(circuit.tryAcquire()).isNull()
        clock.advance(openFor.plusSeconds(1))
        assertThat(circuit.tryAcquire()).isNotNull()
    }

    @Test
    fun `a probe that ends inconclusively reopens it instead of leaving it waiting`() {
        openAndWait()
        circuit.inconclusive(acquire())

        assertThat(circuit.tryAcquire()).isNull()
        clock.advance(openFor.plusSeconds(1))
        assertThat(circuit.tryAcquire()).isNotNull()
    }

    @Test
    fun `an inconclusive call while closed does not count`() {
        repeat(3) { circuit.inconclusive(acquire()) }

        assertThat(circuit.tryAcquire()).isNotNull()
    }

    @Test
    fun `an answer between two outages starts the count over, so only consecutive outages open the circuit`() {
        val tolerant = CircuitBreaker(threshold = 2, openFor = openFor, clock = clock)
        tolerant.failed(checkNotNull(tolerant.tryAcquire()))
        tolerant.succeeded(checkNotNull(tolerant.tryAcquire()))
        tolerant.failed(checkNotNull(tolerant.tryAcquire()))

        assertThat(tolerant.tryAcquire()).isNotNull()
    }

    @Test
    fun `a straggler that succeeds during the probe neither closes the circuit nor lets other calls through`() {
        val straggler = acquire() // let through while closed, still running
        circuit.failed(acquire())
        clock.advance(openFor.plusSeconds(1))
        val probe = acquire()

        circuit.succeeded(straggler)

        assertThat(circuit.tryAcquire()).isNull()
        circuit.failed(probe) // the probe still decides
        clock.advance(openFor.minusSeconds(1))
        assertThat(circuit.tryAcquire()).isNull()
    }

    @Test
    fun `a straggler that fails during the probe does not reopen the circuit the probe then closes`() {
        val straggler = acquire()
        circuit.failed(acquire())
        clock.advance(openFor.plusSeconds(1))
        val probe = acquire()

        circuit.failed(straggler)
        assertThat(circuit.tryAcquire()).isNull() // still half open, waiting for the probe
        circuit.succeeded(probe)

        assertThat(circuit.tryAcquire()).isNotNull()
    }

    @Test
    fun `a straggler's success while open does not close the circuit early`() {
        val straggler = acquire()
        circuit.failed(acquire())

        circuit.succeeded(straggler)

        assertThat(circuit.tryAcquire()).isNull()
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

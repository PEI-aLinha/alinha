package pt.alinha.core.aigateway.internal

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import pt.alinha.pluginapi.TenantId
import java.time.Duration
import java.util.UUID

/** #318: a 429 pauses only the organization that got it, for what the AI Service asked, within bounds. */
class TenantBackoffTest {
    private val clock = MutableClock()
    private val backoff = TenantBackoff(clock)
    private val acme = TenantId(UUID.randomUUID())
    private val other = TenantId(UUID.randomUUID())

    @Test
    fun `only the limited organization waits, for the time asked, then may call again`() {
        assertThat(backoff.limited(acme, Duration.ofSeconds(45))).isEqualTo(Duration.ofSeconds(45))

        assertThat(backoff.remaining(acme)).isEqualTo(Duration.ofSeconds(45))
        assertThat(backoff.remaining(other)).isNull()
        clock.advance(Duration.ofSeconds(45))
        assertThat(backoff.remaining(acme)).isNull()
    }

    @Test
    fun `no Retry-After waits the default, and a huge one is capped`() {
        assertThat(backoff.limited(acme, null)).isEqualTo(TenantBackoff.DEFAULT)
        assertThat(backoff.limited(other, Duration.ofDays(1))).isEqualTo(TenantBackoff.MAX)
        assertThat(backoff.limited(TenantId(UUID.randomUUID()), Duration.ZERO)).isEqualTo(TenantBackoff.DEFAULT)
    }

    @Test
    fun `a shorter wait never shortens a longer one already set`() {
        backoff.limited(acme, Duration.ofMinutes(5))
        backoff.limited(acme, Duration.ofSeconds(10))

        assertThat(backoff.remaining(acme)).isEqualTo(Duration.ofMinutes(5))
    }
}

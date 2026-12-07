package pt.alinha.bff.ratelimit

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory
import org.springframework.data.redis.core.ReactiveStringRedisTemplate
import org.testcontainers.containers.GenericContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.utility.DockerImageName
import pt.alinha.bff.BffProperties
import java.time.Duration

/** The counter itself, in a real Redis: the Lua script, its TTL and the window reset (#279). */
@Testcontainers
class RateLimitGuardRedisTest {

    private val props = BffProperties(rateLimit = BffProperties.RateLimit(requests = 2, window = Duration.ofMinutes(1)))
    private val guard = RateLimitGuard(redis, props)

    @BeforeEach
    fun flush() {
        redis.execute { it.serverCommands().flushAll() }.blockLast()
    }

    @Test
    fun `the window counts up to the limit and then answers the time left`() {
        assertThat(guard.retryAfterSeconds("user:one", 2).block()).isZero()
        assertThat(guard.retryAfterSeconds("user:one", 2).block()).isZero()

        assertThat(guard.retryAfterSeconds("user:one", 2).block()).isBetween(1L, 60L)
    }

    @Test
    fun `the window expires and counting starts again`() {
        val short = BffProperties(rateLimit = BffProperties.RateLimit(requests = 1, window = Duration.ofMillis(300)))
        val shortGuard = RateLimitGuard(redis, short)

        assertThat(shortGuard.retryAfterSeconds("user:two", 1).block()).isZero()
        assertThat(shortGuard.retryAfterSeconds("user:two", 1).block()).isPositive()

        Thread.sleep(400)

        assertThat(shortGuard.retryAfterSeconds("user:two", 1).block()).isZero()
    }

    @Test
    fun `the counter carries the window as its ttl, so a quiet key cannot live forever`() {
        guard.retryAfterSeconds("user:three", 5).block()

        assertThat(redis.getExpire("alinha:bff:rate:user:three").block()).isPositive()
    }

    companion object {
        @Container
        @JvmStatic
        val container = GenericContainer<Nothing>(DockerImageName.parse("redis:8-alpine"))
            .apply { withExposedPorts(6379) }

        private val connections by lazy {
            LettuceConnectionFactory(container.host, container.getMappedPort(6379)).apply { afterPropertiesSet() }
        }

        val redis by lazy { ReactiveStringRedisTemplate(connections) }

        @AfterAll
        @JvmStatic
        fun close() = connections.destroy()
    }
}

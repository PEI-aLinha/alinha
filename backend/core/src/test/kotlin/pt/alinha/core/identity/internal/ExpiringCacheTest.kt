package pt.alinha.core.identity.internal

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset

class ExpiringCacheTest {
    private var now = Instant.parse("2026-12-01T10:00:00Z")
    private val clock = object : Clock() {
        override fun instant() = now
        override fun getZone() = ZoneOffset.UTC
        override fun withZone(zone: java.time.ZoneId?) = this
    }
    private val cache = ExpiringCache<String, String>(Duration.ofSeconds(60), maxSize = 2, clock)
    private val loads = mutableListOf<String>()
    private fun get(key: String) = cache.getOrPut(key) { loads += key; "v-$key" }

    @Test
    fun `keeps a value until it expires`() {
        get("a")
        now = now.plusSeconds(59)
        get("a")
        now = now.plusSeconds(1)
        get("a")

        assertThat(loads).containsExactly("a", "a")
    }

    @Test
    fun `a full cache drops the expired entries first`() {
        get("a")
        now = now.plusSeconds(30)
        get("b")
        now = now.plusSeconds(31) // a expired, b not
        get("c")
        get("b")

        assertThat(loads).containsExactly("a", "b", "c")
    }

    @Test
    fun `a full cache of live entries starts over`() {
        get("a")
        get("b")
        get("c")
        get("a")

        assertThat(loads).containsExactly("a", "b", "c", "a")
    }

    @Test
    fun `a failed load is not cached`() {
        assertThrows<IllegalStateException> { cache.getOrPut("a") { error("down") } }

        assertThat(get("a")).isEqualTo("v-a")
    }

    @Test
    fun `an invalidated key is loaded again`() {
        get("a")
        get("b")
        cache.invalidate("a")
        get("a")
        get("b")

        assertThat(loads).containsExactly("a", "b", "a")
    }

    @Test
    fun `a value loaded while its key was invalidated is returned but not kept`() {
        val value = cache.getOrPut("a") {
            cache.invalidate("a") // e.g. a membership change committed while the old list was being read
            "stale"
        }
        get("a")

        assertThat(value).isEqualTo("stale")
        assertThat(loads).containsExactly("a")
    }
}

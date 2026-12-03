package pt.alinha.core.identity.internal

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/**
 * A small in-memory cache whose entries expire [ttl] after they were stored. When it reaches [maxSize] it drops the
 * expired entries, and everything if that is not enough: a cold cache only costs lookups, never correctness.
 */
internal class ExpiringCache<K : Any, V : Any>(
    private val ttl: Duration,
    private val maxSize: Int,
    private val clock: Clock,
) {
    private data class Entry<V>(val value: V, val expiresAt: Instant)

    private val entries = ConcurrentHashMap<K, Entry<V>>()

    /** The cached value of [key], or [load]'s, which is then stored. Exceptions from [load] are not cached. */
    fun getOrPut(key: K, load: () -> V): V {
        val now = clock.instant()
        entries[key]?.takeIf { now.isBefore(it.expiresAt) }?.let { return it.value }
        val value = load()
        if (entries.size >= maxSize) evict(now)
        entries[key] = Entry(value, now.plus(ttl))
        return value
    }

    private fun evict(now: Instant) {
        entries.entries.removeIf { !now.isBefore(it.value.expiresAt) }
        if (entries.size >= maxSize) entries.clear()
    }
}

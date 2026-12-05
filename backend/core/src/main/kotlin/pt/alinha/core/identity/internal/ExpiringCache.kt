package pt.alinha.core.identity.internal

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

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

    /** Bumped by every [invalidate]: a load that overlapped one may have read the old state. */
    private val invalidations = AtomicLong()

    /**
     * The cached value of [key], or [load]'s, which is then stored. Exceptions from [load] are not cached, and neither
     * is a value loaded while any key was invalidated: it is returned, and the next call loads again.
     */
    fun getOrPut(key: K, load: () -> V): V {
        val now = clock.instant()
        entries[key]?.takeIf { now.isBefore(it.expiresAt) }?.let { return it.value }
        val started = invalidations.get()
        val value = load()
        if (invalidations.get() != started) return value
        if (entries.size >= maxSize) evict(now)
        val entry = Entry(value, now.plus(ttl))
        entries[key] = entry
        // An invalidation between the check and the store must still win.
        if (invalidations.get() != started) entries.remove(key, entry)
        return value
    }

    /** Drops [key], and keeps a load that is running now from storing what it read before. */
    fun invalidate(key: K) {
        invalidations.incrementAndGet()
        entries.remove(key)
    }

    private fun evict(now: Instant) {
        entries.entries.removeIf { !now.isBefore(it.value.expiresAt) }
        if (entries.size >= maxSize) entries.clear()
    }
}

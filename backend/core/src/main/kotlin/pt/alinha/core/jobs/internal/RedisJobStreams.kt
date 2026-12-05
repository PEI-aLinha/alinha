package pt.alinha.core.jobs.internal

import io.lettuce.core.RedisCommandExecutionException
import org.springframework.dao.DataAccessException
import org.springframework.data.domain.Range
import org.springframework.data.redis.connection.Limit
import org.springframework.data.redis.connection.stream.Consumer
import org.springframework.data.redis.connection.stream.MapRecord
import org.springframework.data.redis.connection.stream.PendingMessage
import org.springframework.data.redis.connection.stream.ReadOffset
import org.springframework.data.redis.connection.stream.RecordId
import org.springframework.data.redis.connection.stream.StreamOffset
import org.springframework.data.redis.connection.stream.StreamReadOptions
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.stereotype.Component
import java.time.Duration
import java.time.Instant

typealias ResultRecord = MapRecord<String, String, String>

@Component
class RedisJobStreams(private val redis: StringRedisTemplate) {
    private val streams get() = redis.opsForStream<String, String>()
    private val attemptCounts get() = redis.opsForHash<String, String>()

    /**
     * XADD without MAXLEN: trimming by length would also drop entries no worker has read yet, and the outbox
     * already says `published`, so the job would be lost (RNF02). Only acknowledged entries may be trimmed (#87).
     * `attempt` lives in the entry, not the envelope, so the contract is the same on every retry.
     */
    fun publish(job: OutboxJob): RecordId = checkNotNull(
        streams.add(
            streamKey(job.type, job.version),
            mapOf(ENVELOPE to job.envelope, ATTEMPT to job.attempt.toString()),
        ),
    ) { "Redis returned no record id for job ${job.id}" }

    /** XGROUP CREATE … 0 MKSTREAM: results written before the core first starts are read too. Idempotent. */
    fun ensureResultsGroup() {
        try {
            streams.createGroup(RESULTS_STREAM, ReadOffset.from("0"), RESULTS_GROUP)
        } catch (e: DataAccessException) {
            if (!e.redisError(BUSYGROUP)) throw e
        }
    }

    /** XREADGROUP … > : entries never delivered to any consumer of the group. Does not block. */
    fun readResults(consumer: String, count: Int): List<ResultRecord> =
        streams.read(
            Consumer.from(RESULTS_GROUP, consumer),
            StreamReadOptions.empty().count(count.toLong()),
            StreamOffset.create(RESULTS_STREAM, ReadOffset.lastConsumed()),
        ).orEmpty()

    /** XPENDING … IDLE: entries delivered at least [minIdle] ago and never acknowledged, by any consumer. */
    fun staleResults(minIdle: Duration, count: Int): List<PendingMessage> =
        streams.pending(RESULTS_STREAM, RESULTS_GROUP, Range.unbounded<String>(), count.toLong(), minIdle).toList()

    /** XCLAIM with the same [minIdle]: an entry another consumer took in the meantime is left to it. */
    fun claimResults(consumer: String, minIdle: Duration, ids: List<RecordId>): List<ResultRecord> =
        if (ids.isEmpty()) emptyList()
        else streams.claim(RESULTS_STREAM, RESULTS_GROUP, consumer, minIdle, *ids.toTypedArray()).orEmpty()

    /**
     * Times the core actually tried to apply this entry. Not the stream's delivery count: XCLAIM and XREADGROUP add
     * a delivery to every entry of a batch, including the ones a round never reached.
     */
    fun attempts(id: RecordId): Long = attemptCounts.get(RESULTS_ATTEMPTS, id.value)?.toLongOrNull() ?: 0

    /** Counted before applying, so an instance that dies while applying a result still uses up one attempt. */
    fun beginAttempt(id: RecordId) {
        attemptCounts.increment(RESULTS_ATTEMPTS, id.value, 1)
    }

    /** The attempt never reached a working database: it does not count. */
    fun giveBackAttempt(id: RecordId) {
        attemptCounts.increment(RESULTS_ATTEMPTS, id.value, -1)
    }

    /**
     * XACK, then XDEL: an applied result is in the outbox row, so Redis need not keep it (it may hold collected
     * evidence). Should XDEL fail, the entry is only left behind; it is acknowledged, so never read again.
     */
    fun ack(id: RecordId) {
        streams.acknowledge(RESULTS_STREAM, RESULTS_GROUP, id)
        attemptCounts.delete(RESULTS_ATTEMPTS, id.value)
        streams.delete(RESULTS_STREAM, id)
    }

    /**
     * Keeps the worker's fields as they came (minus [RESULT] when [dropResult]: too large to keep), plus where the
     * entry came from and why it was refused.
     */
    fun deadLetter(record: ResultRecord, reason: String, dropResult: Boolean = false) {
        val fields = if (dropResult) record.value - RESULT else record.value
        streams.add(RESULTS_DLQ, fields + mapOf(SOURCE_ID to record.id.value, REASON to reason.take(MAX_REASON)))
    }

    /**
     * Deletes entries of the results dead-letter stream added before [cutoff] (alinha#87). Stream ids start with the
     * time in milliseconds, so the cutoff is a range, not a MAXLEN: nothing newer is touched.
     * Reads and deletes [batchSize] at a time, so a large backlog is never loaded into memory at once.
     * @return entries deleted.
     */
    fun trimDeadLetters(cutoff: Instant, batchSize: Int): Long {
        val before = Range.closed("0-0", "${cutoff.toEpochMilli() - 1}-${Long.MAX_VALUE}")
        var total = 0L
        do {
            val old = streams.range(RESULTS_DLQ, before, Limit.limit().count(batchSize)).orEmpty()
            val deleted = if (old.isEmpty()) 0L else streams.delete(RESULTS_DLQ, *old.map { it.id }.toTypedArray()) ?: 0L
            total += deleted
        } while (old.size == batchSize && deleted > 0)
        return total
    }

    companion object {
        const val ENVELOPE = "envelope"
        const val ATTEMPT = "attempt"

        const val RESULTS_STREAM = "alinha:jobs:results"
        const val RESULTS_DLQ = "alinha:jobs:results:dead"
        const val RESULTS_ATTEMPTS = "alinha:jobs:results:attempts"
        const val RESULTS_GROUP = "alinha-core"
        const val RESULT = "result"
        const val SOURCE_ID = "sourceId"
        const val REASON = "reason"

        private const val BUSYGROUP = "BUSYGROUP"
        private const val NOGROUP = "NOGROUP"
        private const val WRONGTYPE = "WRONGTYPE"
        private const val NOPERM = "NOPERM"
        private const val MAX_REASON = 500

        fun streamKey(type: String, version: Int) = "alinha:jobs:$type:v$version"

        /** The results group is gone (Redis lost its data): create it again. */
        fun DataAccessException.isNoGroup() = redisError(NOGROUP)

        /**
         * Redis answered this job's XADD with an error reply (WRONGTYPE, NOPERM, CROSSSLOT, MOVED, a too-large
         * envelope, …): a problem with this job, not an outage, so it counts towards `dead`. Replies about Redis
         * itself ([OUTAGE_REPLIES]: out of memory, loading, read-only replica, …) stay an outage, as does anything
         * without a reply (connection lost, timeout).
         */
        fun DataAccessException.isJobRejected(): Boolean {
            val reply = generateSequence<Throwable>(this) { it.cause }
                .filterIsInstance<RedisCommandExecutionException>()
                .firstOrNull()
                ?: return redisError(WRONGTYPE) || redisError(NOPERM)
            return reply.message.orEmpty().substringBefore(' ') !in OUTAGE_REPLIES
        }

        /** Error-reply prefixes that say Redis as a whole cannot take the write right now. */
        private val OUTAGE_REPLIES = setOf(
            "OOM", "LOADING", "BUSY", "READONLY", "MISCONF", "MASTERDOWN", "CLUSTERDOWN", "TRYAGAIN", "NOAUTH",
            "NOREPLICAS",
        )

        private fun DataAccessException.redisError(code: String) =
            generateSequence<Throwable>(this) { it.cause }.any { it.message.orEmpty().contains(code) }
    }
}

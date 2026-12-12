package pt.alinha.core.aigateway.internal.conversation

import org.slf4j.LoggerFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.stereotype.Component
import java.time.Duration
import java.util.UUID

/** Who can be shown as typing: a role, never a name or an id (ADR 0026). */
enum class TypingRole(val value: String) { CLIENT("client"), CONSULTANT("consultant"), AI("ai") }

/**
 * "Is writing..." for a conversation (ADR 0026): a Redis key per tenant, conversation and role that expires on its own.
 * Ephemeral by design: no audit, no PostgreSQL. A Redis outage (or no Redis) is silent: nobody is shown as typing.
 */
@Component
class TypingStore(private val redis: ObjectProvider<StringRedisTemplate>) {
    private val log = LoggerFactory.getLogger(javaClass)

    /** Marks [role] as typing for [ttl]; a repeated call renews it. */
    fun mark(tenant: UUID, conversation: UUID, role: TypingRole, ttl: Duration = HUMAN_TTL) =
        softly("mark") { it.opsForValue().set(key(tenant, conversation, role), "1", ttl) }

    fun clear(tenant: UUID, conversation: UUID, role: TypingRole) =
        softly("clear") { it.delete(key(tenant, conversation, role)) }

    /** The roles typing now, except [exclude]: what the caller is shown. */
    fun typing(tenant: UUID, conversation: UUID, exclude: TypingRole): List<TypingRole> {
        val roles = TypingRole.entries.filter { it != exclude }
        val values = try {
            redis.ifAvailable?.opsForValue()?.multiGet(roles.map { key(tenant, conversation, it) })
        } catch (e: Exception) {
            logOutage("read", e)
            null
        } ?: return emptyList()
        return roles.filterIndexed { index, _ -> values.getOrNull(index) != null }
    }

    private fun softly(action: String, block: (StringRedisTemplate) -> Unit) {
        try {
            redis.ifAvailable?.let(block)
        } catch (e: Exception) {
            logOutage(action, e)
        }
    }

    private fun logOutage(action: String, e: Exception) =
        log.debug("Typing indicator {} skipped, Redis unavailable: {}", action, e.message)

    private fun key(tenant: UUID, conversation: UUID, role: TypingRole) = "typing:$tenant:$conversation:${role.value}"

    companion object {
        /** Longer than the client's 3 s ping, so one lost ping does not blink the indicator. */
        val HUMAN_TTL: Duration = Duration.ofSeconds(6)
        /** The AI's own mark is cleared when the turn ends; this only bounds a crashed one. */
        val AI_TTL: Duration = Duration.ofSeconds(150)
    }
}

package pt.alinha.core.aigateway.internal.conversation

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyList
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.springframework.beans.factory.ObjectProvider
import org.springframework.data.redis.RedisConnectionFailureException
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.redis.core.ValueOperations
import java.util.UUID

class TypingStoreTest {
    private val tenant = UUID.randomUUID()
    private val conversation = UUID.randomUUID()
    private val ops = mock(ValueOperations::class.java) as ValueOperations<String, String>
    private val template = mock(StringRedisTemplate::class.java).also { `when`(it.opsForValue()).thenReturn(ops) }
    private val provider = mock(ObjectProvider::class.java) as ObjectProvider<StringRedisTemplate>

    private fun store(redis: StringRedisTemplate? = template): TypingStore {
        `when`(provider.ifAvailable).thenReturn(redis)
        return TypingStore(provider)
    }

    @Test
    fun `a mark is a role-only key with a short expiry`() {
        store().mark(tenant, conversation, TypingRole.CLIENT)

        verify(ops).set("typing:$tenant:$conversation:client", "1", TypingStore.HUMAN_TTL)
        assertThat(TypingStore.HUMAN_TTL.seconds).isBetween(5, 7)
    }

    @Test
    fun `reading leaves out the caller's own role`() {
        `when`(ops.multiGet(listOf("typing:$tenant:$conversation:consultant", "typing:$tenant:$conversation:ai")))
            .thenReturn(listOf("1", null))

        val roles = store().typing(tenant, conversation, exclude = TypingRole.CLIENT)

        assertThat(roles).containsExactly(TypingRole.CONSULTANT)
    }

    @Test
    fun `a Redis failure is silent on every operation`() {
        `when`(ops.set(any(), any(), any<java.time.Duration>())).thenThrow(RedisConnectionFailureException("down"))
        `when`(template.delete(any<String>())).thenThrow(RedisConnectionFailureException("down"))
        `when`(ops.multiGet(anyList())).thenThrow(RedisConnectionFailureException("down"))
        val store = store()

        store.mark(tenant, conversation, TypingRole.AI)
        store.clear(tenant, conversation, TypingRole.AI)

        assertThat(store.typing(tenant, conversation, TypingRole.CLIENT)).isEmpty()
    }

    @Test
    fun `without Redis nobody is typing and nothing fails`() {
        val store = store(redis = null)

        store.mark(tenant, conversation, TypingRole.CLIENT)
        store.clear(tenant, conversation, TypingRole.CLIENT)

        assertThat(store.typing(tenant, conversation, TypingRole.CLIENT)).isEmpty()
    }
}

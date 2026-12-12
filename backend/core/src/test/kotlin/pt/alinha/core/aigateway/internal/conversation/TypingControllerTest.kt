package pt.alinha.core.aigateway.internal.conversation

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.transaction.support.TransactionOperations
import org.springframework.transaction.support.TransactionCallback
import pt.alinha.core.access.Permissions
import pt.alinha.core.tenant.TenantContext
import pt.alinha.pluginapi.TenantId
import java.security.Principal
import java.util.UUID

class TypingControllerTest {
    private val tenant = UUID.randomUUID()
    private val id = UUID.randomUUID()
    private val store = mock(TypingStore::class.java)
    private val repository = mock(ConversationRepository::class.java)
    private val permissions = mock(Permissions::class.java)
    private val tenants = mock(TenantContext::class.java)
    private val conversation = mock(Conversation::class.java)
    private val tx = TransactionOperations.withoutTransaction()
    private lateinit var mvc: MockMvc

    @BeforeEach
    fun setUp() {
        `when`(tenants.current()).thenReturn(TenantId(tenant))
        `when`(repository.findById(id)).thenReturn(conversation)
        `when`(conversation.ownerSub).thenReturn("ana")
        `when`(conversation.status).thenReturn(ConversationStatus.OPEN)
        mvc = MockMvcBuilders.standaloneSetup(TypingController(store, repository, permissions, tenants, tx))
            .setControllerAdvice(AssistantProblems()).build()
    }

    private fun asPerson(sub: String) = Principal { sub }

    @Test
    fun `a client's ping marks the client role and answers 204`() {
        mvc.perform(post("/api/assistant/conversations/$id/typing").principal(asPerson("ana")))
            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isNoContent)

        verify(store).mark(tenant, id, TypingRole.CLIENT)
    }

    @Test
    fun `a consultant on a conversation sent to the team is marked as consultant`() {
        `when`(permissions.has("conversation", "review")).thenReturn(true)
        `when`(conversation.status).thenReturn(ConversationStatus.HANDED_OFF)

        mvc.perform(post("/api/assistant/conversations/$id/typing").principal(asPerson("marta")))
            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isNoContent)

        verify(store).mark(tenant, id, TypingRole.CONSULTANT)
    }

    @Test
    fun `a reviewer in their own conversation is its client, not a consultant`() {
        `when`(permissions.has("conversation", "review")).thenReturn(true)

        mvc.perform(post("/api/assistant/conversations/$id/typing").principal(asPerson("ana")))
            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isNoContent)

        verify(store).mark(tenant, id, TypingRole.CLIENT)
    }

    @Test
    fun `stopping clears the caller's own role marker and answers 204`() {
        mvc.perform(delete("/api/assistant/conversations/$id/typing").principal(asPerson("ana")))
            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isNoContent)

        verify(store).clear(tenant, id, TypingRole.CLIENT)
    }

    @Test
    fun `stopping in someone else's conversation is a 404 and clears nothing`() {
        mvc.perform(delete("/api/assistant/conversations/$id/typing").principal(asPerson("rui")))
            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isNotFound)

        verifyNoInteractions(store)
    }

    @Test
    fun `someone else's conversation does not exist for a client`() {
        mvc.perform(post("/api/assistant/conversations/$id/typing").principal(asPerson("rui")))
            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isNotFound)

        verifyNoInteractions(store)
    }

    @Test
    fun `an unknown conversation is a 404 on read`() {
        val other = UUID.randomUUID()

        mvc.perform(get("/api/assistant/conversations/$other/typing").principal(asPerson("ana")))
            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isNotFound)
    }

    @Test
    fun `reading returns the other roles typing, never the caller's own`() {
        `when`(store.typing(tenant, id, TypingRole.CLIENT)).thenReturn(listOf(TypingRole.AI))

        val body = mvc.perform(get("/api/assistant/conversations/$id/typing").principal(asPerson("ana")).accept(MediaType.APPLICATION_JSON))
            .andReturn().response.contentAsString

        assertThat(body).isEqualTo("""{"typing":["ai"]}""")
    }
}

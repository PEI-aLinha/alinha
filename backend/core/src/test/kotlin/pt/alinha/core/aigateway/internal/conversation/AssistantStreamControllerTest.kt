package pt.alinha.core.aigateway.internal.conversation

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.springframework.context.support.StaticApplicationContext
import org.springframework.http.MediaType
import org.springframework.http.converter.json.JacksonJsonHttpMessageConverter
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.servlet.mvc.method.annotation.ExceptionHandlerExceptionResolver
import pt.alinha.core.access.Permissions
import pt.alinha.core.tenant.TenantContext
import pt.alinha.pluginapi.TenantId
import tools.jackson.databind.json.JsonMapper
import java.security.Principal
import java.time.Instant
import java.util.UUID

/**
 * ADR 0020: `POST .../messages/stream` writes `status` events as [Conversations.send] moves on, then one `message`
 * (the body of the plain endpoint) or one `error` (the advice's problem JSON). Without a database: the service is a mock.
 */
class AssistantStreamControllerTest {
    private val json = JsonMapper.builder().findAndAddModules()
        .addMixIn(org.springframework.http.ProblemDetail::class.java, org.springframework.http.converter.json.ProblemDetailJacksonMixin::class.java).build()
    /** What the next `send` does (it may report stages first), and the arguments it was called with. */
    private var behaviour: ((SendStage) -> Unit) -> ConversationView = { view }
    private val calls = mutableListOf<List<Any?>>()
    private val conversations = mock(Conversations::class.java) { call ->
        check(call.method.name == "send") { "unexpected ${call.method.name}" }
        calls += call.arguments.toList()
        @Suppress("UNCHECKED_CAST")
        val result = behaviour(call.arguments[4] as (SendStage) -> Unit)
        @Suppress("UNCHECKED_CAST")
        consulting?.let { (call.arguments[5] as (String) -> Unit)(it) }
        result
    }
    /** A tool the next `send` reports, after its stages. */
    private var consulting: String? = null
    private val id = UUID.randomUUID()
    private val ana = Principal { "ana" }
    private val tenant = UUID.randomUUID()
    private val tenants = mock(TenantContext::class.java)
    private val typingStore = mock(TypingStore::class.java)
    private lateinit var mvc: MockMvc

    private val view = ConversationView(
        id, "question", "Tópico", "open", null, true, Instant.parse("2026-01-01T00:00:00Z"),
        Instant.parse("2026-01-01T00:00:00Z"), emptyList(),
    )

    @BeforeEach
    fun setUp() {
        val context = StaticApplicationContext().apply {
            registerSingleton("assistantProblems", AssistantProblems::class.java)
            refresh()
        }
        val resolver = ExceptionHandlerExceptionResolver().apply {
            setApplicationContext(context)
            setMessageConverters(listOf(JacksonJsonHttpMessageConverter(json)))
            afterPropertiesSet()
        }
        val permissions = mock(Permissions::class.java)
        `when`(tenants.current()).thenReturn(TenantId(tenant))
        `when`(permissions.has("conversation", "review")).thenReturn(false)
        val controller = AssistantController(conversations, permissions, json, resolver, typingStore, tenants)
        mvc = MockMvcBuilders.standaloneSetup(controller)
            .setControllerAdvice(AssistantProblems())
            .setMessageConverters(JacksonJsonHttpMessageConverter(json))
            .build()
    }

    private fun stream(body: String = """{"text":"O que é a NIS2?"}""") = mvc.perform(
        org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/assistant/conversations/$id/messages/stream")
            .principal(ana)
            .accept(MediaType.TEXT_EVENT_STREAM, MediaType.APPLICATION_PROBLEM_JSON, MediaType.APPLICATION_JSON)
            .contentType(MediaType.APPLICATION_JSON)
            .content(body),
    )

    /** `event: x` + `data: {...}` blocks, in order. */
    private fun events(body: String): List<Pair<String, String>> =
        body.trim().split("\n\n").filter { it.isNotBlank() }.map { block ->
            val lines = block.lines()
            lines[0].removePrefix("event: ") to lines[1].removePrefix("data: ")
        }

    @Test
    fun `status events follow the core's steps and one message ends the stream`() {
        behaviour = { progress -> SendStage.entries.forEach(progress); view }

        val result = stream().andReturn().response

        assertThat(result.status).isEqualTo(200)
        assertThat(result.contentType).startsWith("text/event-stream")
        val events = events(result.contentAsString)
        assertThat(events.map { it.first }).containsExactly("status", "status", "status", "message")
        assertThat(events.take(3).map { json.readTree(it.second).get("stage").asString() })
            .containsExactly("retrieving", "drafting", "verifying")
        // The very JSON the plain endpoint returns for the same view.
        assertThat(json.readTree(events.last().second)).isEqualTo(json.readTree(json.writeValueAsString(view)))
    }

    @Test
    fun `a tool being run is a consulting status event with its label`() {
        consulting = "A ver os seus ativos…"
        behaviour = { progress -> progress(SendStage.DRAFTING); view }

        val events = events(stream().andReturn().response.contentAsString)

        assertThat(events.map { it.first }).containsExactly("status", "status", "message")
        val status = json.readTree(events[1].second)
        assertThat(status.get("stage").asString()).isEqualTo("consulting")
        assertThat(status.get("label").asString()).isEqualTo("A ver os seus ativos…")
        assertThat(status.get("step").asInt()).isEqualTo(1)
    }

    @Test
    fun `the AI is marked as typing once the turn has started and cleared when it ends`() {
        behaviour = { progress -> progress(SendStage.DRAFTING); view }

        stream().andReturn()

        val order = org.mockito.Mockito.inOrder(typingStore)
        order.verify(typingStore).mark(tenant, id, TypingRole.AI, TypingStore.AI_TTL)
        order.verify(typingStore).clear(tenant, id, TypingRole.AI)
    }

    @Test
    fun `the AI mark is cleared when the turn fails after it started`() {
        behaviour = { progress -> progress(SendStage.DRAFTING); throw IllegalStateException("boom") }

        stream().andReturn()

        org.mockito.Mockito.verify(typingStore).clear(tenant, id, TypingRole.AI)
    }

    @Test
    fun `a conversation that is not the caller's is never marked nor cleared`() {
        behaviour = { throw ConversationNotFoundException() }

        stream().andReturn()

        org.mockito.Mockito.verify(typingStore, org.mockito.Mockito.never()).mark(tenant, id, TypingRole.AI, TypingStore.AI_TTL)
        org.mockito.Mockito.verify(typingStore, org.mockito.Mockito.never()).clear(tenant, id, TypingRole.AI)
    }

    @Test
    fun `the work runs with the same arguments as the plain endpoint`() {
        stream("""{"text":"  Olá, o que é a NIS2?  ","page":{"route":"risks"}}""").andReturn()

        assertThat(calls).hasSize(1)
        assertThat(calls.single().take(4)).containsExactly(Caller("ana", false), id, "Olá, o que é a NIS2?", "risks")
    }

    @Test
    fun `a failure after the stream started is one error event with the problem json`() {
        behaviour = { progress -> progress(SendStage.RETRIEVING); throw ConversationNotFoundException() }

        val events = events(stream().andReturn().response.contentAsString)

        assertThat(events.map { it.first }).containsExactly("status", "error")
        val problem = json.readTree(events.last().second)
        assertThat(problem.get("status").asInt()).isEqualTo(404)
        assertThat(problem.get("code").asString()).isEqualTo("CONVERSATION_NOT_FOUND")
    }

    @Test
    fun `an unavailable AI Service is an error event, nothing else`() {
        behaviour = { throw AssistantUpstreamException() }

        val events = events(stream().andReturn().response.contentAsString)

        assertThat(events.map { it.first }).containsExactly("error")
        assertThat(json.readTree(events.single().second).get("code").asString()).isEqualTo("AI_UNAVAILABLE")
    }

    @Test
    fun `invalid input is refused with the plain problem before the stream starts`() {
        val result = stream("""{"text":"?!"}""").andReturn().response

        assertThat(result.status).isEqualTo(422)
        assertThat(result.contentType).contains("json")
        assertThat(result.contentAsString).doesNotContain("event:")
        assertThat(calls).isEmpty()
    }
}

package pt.alinha.core.aigateway.internal

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.assertThrows
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.test.web.client.ExpectedCount.never
import org.springframework.test.web.client.MockRestServiceServer
import org.springframework.test.web.client.match.MockRestRequestMatchers.content
import org.springframework.test.web.client.match.MockRestRequestMatchers.header
import org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath
import org.springframework.test.web.client.match.MockRestRequestMatchers.method
import org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo
import org.springframework.test.web.client.response.MockRestResponseCreators.withException
import org.springframework.test.web.client.response.MockRestResponseCreators.withStatus
import org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess
import org.springframework.web.client.RestClient
import pt.alinha.core.aigateway.AiDraftItem
import pt.alinha.core.aigateway.AiServiceException
import pt.alinha.core.contracts.ContractExamples
import tools.jackson.databind.json.JsonMapper
import java.io.IOException
import java.net.SocketTimeoutException
import java.time.Instant

class HttpAiGatewayTest {
    private val json = JsonMapper.builder().build()
    private val validator = AiContractValidator(json)
    private val builder = RestClient.builder()
    private val server = MockRestServiceServer.bindTo(builder).build()
    private val gateway = HttpAiGateway(AiServiceProperties(baseUrl = "http://ai/", token = "svc-token"), validator, builder)

    private val actions = listOf(
        mapOf("id" to "ID.GA-1-B", "title" to "Inventário de equipamentos", "status" to "gap"),
        mapOf("id" to "PR.SD-5-B", "title" to "Cópias de segurança", "status" to "partial"),
    )
    private val context = mapOf("organization" to mapOf("sector" to "industria"), "actions" to actions)

    private fun draft(items: String) = """
        {"text": "1. Inventário de equipamentos — Primeiro.", "model": "eu-model-1", "promptVersion": "roadmap.v3",
         "sources": ["Regulamento 756/2026, anexos I e III, ID.GA-1"], "generatedAt": "2026-11-30T10:00:00+00:00",
         "aiGenerated": true, "requiresHumanReview": true, "items": $items}
    """.trimIndent()

    private val rankedItems = """
        [{"actionId": "ID.GA-1-B", "rank": 1, "rationale": "Primeiro.", "sources": ["Regulamento 756/2026, anexos I e III, ID.GA-1"]},
         {"actionId": "PR.SD-5-B", "rank": 2, "rationale": "Depois.", "sources": []}]
    """.trimIndent()

    private fun expectDraft(): org.springframework.test.web.client.ResponseActions =
        server.expect(requestTo("http://ai/v1/drafts")).andExpect(method(HttpMethod.POST))

    @Test
    fun `sends the task and context with the service token and maps the structured draft`() {
        expectDraft()
            .andExpect(header("Authorization", "Bearer svc-token"))
            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
            .andExpect(jsonPath("$.task").value("roadmap"))
            .andExpect(jsonPath("$.context.actions[1].id").value("PR.SD-5-B"))
            .andRespond(withSuccess(draft(rankedItems), MediaType.APPLICATION_JSON))

        val result = gateway.draft("roadmap", context)

        server.verify()
        assertThat(result.promptVersion).isEqualTo("roadmap.v3")
        assertThat(result.generatedAt).isEqualTo(Instant.parse("2026-11-30T10:00:00Z"))
        assertThat(result.aiGenerated).isTrue()
        assertThat(result.requiresHumanReview).isTrue()
        assertThat(result.items).containsExactly(
            AiDraftItem("ID.GA-1-B", 1, "Primeiro.", listOf("Regulamento 756/2026, anexos I e III, ID.GA-1")),
            AiDraftItem("PR.SD-5-B", 2, "Depois.", emptyList()),
        )
        assertThat(result.provenance().sources).containsExactly("Regulamento 756/2026, anexos I e III, ID.GA-1")
    }

    @Test
    fun `an explanation has items without rank`() {
        val items = """[{"actionId": "ID.GA-1-B", "rationale": "É a lista.", "sources": []},
                        {"actionId": "PR.SD-5-B", "rationale": "É uma cópia.", "sources": []}]"""
        expectDraft().andRespond(withSuccess(draft(items), MediaType.APPLICATION_JSON))

        val result = gateway.draft("explanation", context)

        assertThat(result.items.map { it.rank }).containsOnlyNulls()
    }

    @Test
    fun `a draft of a free-text task has no items, and unknown fields are ignored`() {
        val body = """{"text": "Rascunho.", "model": "m", "promptVersion": "roadmap.v2", "sources": [],
                       "generatedAt": "2026-11-30T10:00:00Z", "aiGenerated": true, "requiresHumanReview": true,
                       "tokensUsed": 512}"""
        expectDraft().andRespond(withSuccess(body, MediaType.APPLICATION_JSON))

        val result = gateway.draft("summary", mapOf("gaps" to listOf("MFA em falta")))

        assertThat(result.text).isEqualTo("Rascunho.")
        assertThat(result.items).isEmpty()
    }

    @TestFactory
    fun `every valid draft example of the contract maps to an AiDraft`() =
        ContractExamples.of("ai").filter { it.valid && it.contract.endsWith("/AiDraft") }.map { example ->
            DynamicTest.dynamicTest(example.name) {
                val server = MockRestServiceServer.bindTo(builder).build()
                val gateway = HttpAiGateway(AiServiceProperties(baseUrl = "http://ai", token = "t"), validator, builder)
                val body = example.file.toFile().readText()
                server.expect(requestTo("http://ai/v1/drafts")).andRespond(withSuccess(body, MediaType.APPLICATION_JSON))
                val document = example.document(json)
                // Send the actions the example's items answer, as a real request would.
                val sent = (document["items"] as List<*>?).orEmpty().map { mapOf("id" to (it as Map<*, *>)["actionId"]) }

                // The task whose answer the example is: ranked items, unranked items, or free text.
                val ranks = (document["items"] as List<*>?).orEmpty().map { (it as Map<*, *>)["rank"] }
                val task = when {
                    sent.isEmpty() -> "summary"
                    ranks.all { it != null } -> "roadmap"
                    else -> "explanation"
                }

                val result = gateway.draft(task, if (sent.isEmpty()) emptyMap() else mapOf("actions" to sent))

                assertThat(result.text).isEqualTo(document["text"])
                assertThat(result.items.map { it.actionId }).isEqualTo(sent.map { it["id"] })
            }
        }

    @Test
    fun `an error of the AI Service keeps its contract code`() {
        expectDraft().andRespond(
            withStatus(HttpStatus.BAD_GATEWAY).contentType(MediaType.APPLICATION_JSON)
                .body("""{"code": "invalid_draft", "message": "The model's answer does not match the actions it was given."}"""),
        )

        val e = assertThrows<AiServiceException> { gateway.draft("roadmap", context) }

        assertThat(e.code).isEqualTo("invalid_draft")
        assertThat(e.status).isEqualTo(502)
    }

    @Test
    fun `an error without a contract body is invalid_response`() {
        expectDraft().andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE).contentType(MediaType.TEXT_HTML).body("<h1>down</h1>"))

        val e = assertThrows<AiServiceException> { gateway.draft("roadmap", context) }

        assertThat(e.code).isEqualTo("invalid_response")
        assertThat(e.status).isEqualTo(503)
    }

    @Test
    fun `an error code that is not a short snake case word is invalid_response`() {
        val forged = listOf("x\\nERROR forged line", "provider_error\\n", "Not A Code", "a".repeat(65))
        forged.forEach { code ->
            server.expect(requestTo("http://ai/v1/drafts")).andRespond(
                withStatus(HttpStatus.BAD_GATEWAY).contentType(MediaType.APPLICATION_JSON)
                    .body("""{"code": "$code", "message": "m"}"""),
            )

            assertThat(assertThrows<AiServiceException> { gateway.draft("roadmap", context) }.code)
                .isEqualTo("invalid_response")
            server.reset()
        }
    }

    @Test
    fun `a draft the contract refuses is never returned, and the message does not quote it`() {
        val unlabelled = draft(rankedItems).replace("\"aiGenerated\": true", "\"aiGenerated\": false")
        expectDraft().andRespond(withSuccess(unlabelled, MediaType.APPLICATION_JSON))

        val e = assertThrows<AiServiceException> { gateway.draft("roadmap", context) }

        assertThat(e.code).isEqualTo("invalid_response")
        assertThat(e.message).doesNotContain("Primeiro", "Inventário")
    }

    @Test
    fun `a draft whose items are not the actions sent is refused`() {
        val invented = rankedItems.replace("PR.SD-5-B", "XX.YY-9-B")
        expectDraft().andRespond(withSuccess(draft(invented), MediaType.APPLICATION_JSON))

        val e = assertThrows<AiServiceException> { gateway.draft("roadmap", context) }

        assertThat(e.code).isEqualTo("invalid_response")
    }

    @Test
    fun `a draft that repeats an action is refused`() {
        val repeated = rankedItems.replace("PR.SD-5-B", "ID.GA-1-B")
        expectDraft().andRespond(withSuccess(draft(repeated), MediaType.APPLICATION_JSON))

        assertThat(assertThrows<AiServiceException> { gateway.draft("roadmap", context) }.code).isEqualTo("invalid_response")
    }

    @Test
    fun `a structured task whose draft has no items is refused`() {
        val body = """{"text": "Rascunho.", "model": "m", "promptVersion": "roadmap.v3", "sources": [],
                       "generatedAt": "2026-11-30T10:00:00Z", "aiGenerated": true, "requiresHumanReview": true}"""
        server.expect(requestTo("http://ai/v1/drafts")).andRespond(withSuccess(body, MediaType.APPLICATION_JSON))
        server.expect(requestTo("http://ai/v1/drafts")).andRespond(withSuccess(draft("[]"), MediaType.APPLICATION_JSON))

        assertThat(assertThrows<AiServiceException> { gateway.draft("roadmap", context) }.code).isEqualTo("invalid_response")
        assertThat(assertThrows<AiServiceException> { gateway.draft("explanation", context) }.code).isEqualTo("invalid_response")
    }

    @Test
    fun `a roadmap whose ranks are not 1 to n is refused`() {
        val tied = rankedItems.replace("\"rank\": 2", "\"rank\": 1")
        val missing = rankedItems.replace("\"rank\": 2, ", "")
        val gap = rankedItems.replace("\"rank\": 2", "\"rank\": 3")
        listOf(tied, missing, gap).forEach { items ->
            server.expect(requestTo("http://ai/v1/drafts")).andRespond(withSuccess(draft(items), MediaType.APPLICATION_JSON))
        }

        repeat(3) {
            assertThat(assertThrows<AiServiceException> { gateway.draft("roadmap", context) }.code).isEqualTo("invalid_response")
        }
        server.verify()
    }

    @Test
    fun `an explanation with ranks is refused`() {
        expectDraft().andRespond(withSuccess(draft(rankedItems), MediaType.APPLICATION_JSON))

        assertThat(assertThrows<AiServiceException> { gateway.draft("explanation", context) }.code).isEqualTo("invalid_response")
    }

    @Test
    fun `a 200 without a body is invalid_response`() {
        expectDraft().andRespond(withSuccess())

        assertThat(assertThrows<AiServiceException> { gateway.draft("roadmap", context) }.code).isEqualTo("invalid_response")
    }

    @Test
    fun `no answer is unavailable`() {
        expectDraft().andRespond(withException(SocketTimeoutException("read timed out")))

        val e = assertThrows<AiServiceException> { gateway.draft("roadmap", context) }

        assertThat(e.code).isEqualTo("unavailable")
        assertThat(e.cause).isNotNull()
    }

    @Test
    fun `a connection failure is unavailable`() {
        expectDraft().andRespond(withException(IOException("connection refused")))

        assertThat(assertThrows<AiServiceException> { gateway.draft("roadmap", context) }.code).isEqualTo("unavailable")
    }

    @Test
    fun `a request the contract refuses is never sent`() {
        server.expect(never(), requestTo("http://ai/v1/drafts"))
        val notJson = object {
            @Suppress("unused") val value: String get() = error("unreadable") // Jackson cannot write it: not a DraftRequest
        }

        assertThrows<IllegalArgumentException> { gateway.draft("roadmap", mapOf("value" to notJson)) }
        server.verify()
    }

    @Test
    fun `a structured task without valid actions is never sent`() {
        server.expect(never(), requestTo("http://ai/v1/drafts"))
        val action = mapOf("id" to "ID.GA-1-B", "title" to "Inventário", "status" to "gap")
        val invalid = listOf(
            emptyMap(),
            mapOf("actions" to emptyList<Any>()),
            mapOf("actions" to listOf(action, action)),
            mapOf("actions" to listOf(action - "id")),
            mapOf("actions" to listOf(action + ("id" to 7))),
            mapOf("actions" to listOf(action + ("id" to "x".repeat(201)))),
            mapOf("actions" to (1..101).map { action + ("id" to "a$it") }),
        )

        invalid.forEach { context ->
            listOf("roadmap", "explanation").forEach { task ->
                assertThrows<IllegalArgumentException> { gateway.draft(task, context) }
            }
        }
        server.verify()
    }

    @Test
    fun `without a service token nothing is sent`() {
        val builder = RestClient.builder()
        val server = MockRestServiceServer.bindTo(builder).build()
        server.expect(never(), requestTo("http://ai/v1/drafts"))
        val unconfigured = HttpAiGateway(AiServiceProperties(baseUrl = "http://ai", token = " "), validator, builder)

        assertThat(assertThrows<AiServiceException> { unconfigured.draft("roadmap", context) }.code).isEqualTo("not_configured")
        server.verify()
    }
}

package pt.alinha.core.aigateway.internal

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.test.web.client.ExpectedCount
import org.springframework.test.web.client.MockRestServiceServer
import org.springframework.test.web.client.ResponseCreator
import org.springframework.test.web.client.match.MockRestRequestMatchers.content
import org.springframework.test.web.client.match.MockRestRequestMatchers.header
import org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath
import org.springframework.test.web.client.match.MockRestRequestMatchers.method
import org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo
import org.springframework.test.web.client.response.MockRestResponseCreators.withStatus
import org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess
import org.springframework.web.client.RestClient
import pt.alinha.core.aigateway.AiServiceUnavailableException
import java.io.IOException
import java.time.Duration

class HttpAiServiceClientTest {
    private val builder = RestClient.builder()
    private val server = MockRestServiceServer.bindTo(builder).build()
    private val client = HttpAiServiceClient(AiServiceProperties(baseUrl = "http://ai.test/", token = "t0k"), builder)

    private val request = mapOf("task" to "roadmap", "context" to mapOf("gaps" to emptyList<Any>()))

    @Test
    fun `posts JSON to v1 drafts with the bearer token and returns the parsed body`() {
        server.expect(requestTo("http://ai.test/v1/drafts"))
            .andExpect(method(HttpMethod.POST))
            .andExpect(header(HttpHeaders.AUTHORIZATION, "Bearer t0k"))
            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
            .andExpect(jsonPath("$.task").value("roadmap"))
            .andRespond(withSuccess("""{"text":"Rascunho","aiGenerated":true}""", MediaType.APPLICATION_JSON))

        assertThat(client.createDraft(request)).isEqualTo(mapOf("text" to "Rascunho", "aiGenerated" to true))
        server.verify()
    }

    @Test
    fun `an agent turn is posted to v1 agent turns with the same token`() {
        server.expect(requestTo("http://ai.test/v1/agent/turns"))
            .andExpect(method(HttpMethod.POST))
            .andExpect(header(HttpHeaders.AUTHORIZATION, "Bearer t0k"))
            .andExpect(jsonPath("$.task").value("question"))
            .andRespond(withSuccess("""{"kind":"final"}""", MediaType.APPLICATION_JSON))

        assertThat(client.createAgentTurn(mapOf("task" to "question"))).isEqualTo(mapOf("kind" to "final"))
        server.verify()
    }

    @Test
    fun `an agent turn shares the circuit with drafts, and a missing path does not open it`() {
        val properties = AiServiceProperties(baseUrl = "http://ai.test", token = "t0k", failureThreshold = 1)
        val breaking = HttpAiServiceClient(properties, builder, MutableClock())
        server.expect(requestTo("http://ai.test/v1/agent/turns")).andRespond(withStatus(HttpStatus.NOT_FOUND))
        server.expect(requestTo("http://ai.test/v1/agent/turns")).andRespond(withStatus(HttpStatus.BAD_GATEWAY))

        assertThat(assertThrows<AiServiceUnavailableException> { breaking.createAgentTurn(request) }.status).isEqualTo(404)
        assertThat(assertThrows<AiServiceUnavailableException> { breaking.createAgentTurn(request) }.status).isEqualTo(502)

        assertThat(assertThrows<AiServiceUnavailableException> { breaking.createDraft(request) }.code).isEqualTo("circuit_open")
        server.verify()
    }

    private fun timeout() = withStatus(HttpStatus.GATEWAY_TIMEOUT).contentType(MediaType.APPLICATION_JSON)
        .body("""{"code":"provider_timeout","message":"x"}""")

    private fun turn(timeoutSeconds: Int?) =
        mapOf("task" to "question") + listOfNotNull(timeoutSeconds?.let { "timeoutSeconds" to it })

    private fun breaking(threshold: Int) = HttpAiServiceClient(
        AiServiceProperties(baseUrl = "http://ai.test", token = "t0k", failureThreshold = threshold), builder, MutableClock(),
    )

    @Test
    fun `a timeout on a turn the deadline shortened neither counts nor starts the count over`() {
        val client = breaking(threshold = 2)
        server.expect(requestTo("http://ai.test/v1/drafts")).andRespond(withStatus(HttpStatus.BAD_GATEWAY))
        repeat(3) { server.expect(requestTo("http://ai.test/v1/agent/turns")).andRespond(timeout()) }
        server.expect(requestTo("http://ai.test/v1/drafts")).andRespond(withStatus(HttpStatus.BAD_GATEWAY))

        assertThrows<AiServiceUnavailableException> { client.createDraft(request) }
        repeat(3) {
            val e = assertThrows<AiServiceUnavailableException> { client.createAgentTurn(turn(20)) }
            assertThat(e.code).isEqualTo("provider_timeout")
        }
        // The second real outage, with the first one still counted.
        assertThrows<AiServiceUnavailableException> { client.createDraft(request) }

        assertThat(assertThrows<AiServiceUnavailableException> { client.createDraft(request) }.code).isEqualTo("circuit_open")
        server.verify()
    }

    @Test
    fun `a full-length timeout of a turn counts`() {
        listOf(120, null).forEach { seconds ->
            server.reset()
            val client = breaking(threshold = 1)
            server.expect(requestTo("http://ai.test/v1/agent/turns")).andRespond(timeout())

            assertThrows<AiServiceUnavailableException> { client.createAgentTurn(turn(seconds)) }

            assertThat(assertThrows<AiServiceUnavailableException> { client.createDraft(request) }.code).isEqualTo("circuit_open")
            server.verify()
        }
    }

    @Test
    fun `other outages of a shortened turn still count`() {
        listOf<ResponseCreator>(
            withStatus(HttpStatus.GATEWAY_TIMEOUT), // a proxy's, not the AI Service's own deadline
            withStatus(HttpStatus.BAD_GATEWAY),
            withStatus(HttpStatus.SERVICE_UNAVAILABLE),
            ResponseCreator { throw IOException("read timed out") },
        ).forEach { answer ->
            server.reset()
            val client = breaking(threshold = 1)
            server.expect(requestTo("http://ai.test/v1/agent/turns")).andRespond(answer)

            assertThrows<AiServiceUnavailableException> { client.createAgentTurn(turn(20)) }

            assertThat(assertThrows<AiServiceUnavailableException> { client.createDraft(request) }.code).isEqualTo("circuit_open")
            server.verify()
        }
    }

    @Test
    fun `a blank token fails without any HTTP call`() {
        val unconfigured = HttpAiServiceClient(AiServiceProperties(baseUrl = "http://ai.test", token = " "), builder)

        val e = assertThrows<AiServiceUnavailableException> { unconfigured.createDraft(request) }

        assertThat(e.status).isNull()
        assertThat(e.code).isEqualTo("not_configured")
        server.verify() // no request expected, none made
    }

    @Test
    fun `a token of none, in any case, is not configured either, without any HTTP call (alinha#237)`() {
        listOf("none", "NONE", " None ").forEach { token ->
            val unconfigured = HttpAiServiceClient(AiServiceProperties(baseUrl = "http://ai.test", token = token), builder)

            val e = assertThrows<AiServiceUnavailableException> { unconfigured.createDraft(request) }

            assertThat(e.code).isEqualTo("not_configured")
        }
        server.verify()
    }

    @Test
    fun `the default read timeout waits a margin past the AI Service's 120 second LLM timeout`() {
        assertThat(AiServiceProperties().readTimeout).isEqualTo(Duration.ofSeconds(125))
    }

    @Test
    fun `the default lease outlasts a call that runs to the read timeout`() {
        val properties = AiServiceProperties()
        assertThat(properties.retry.lease).isGreaterThan(properties.connectTimeout + properties.readTimeout)
    }

    @Test
    fun `after repeated failures the circuit opens and calls fail at once, then one call is tried again`() {
        val clock = MutableClock()
        val properties = AiServiceProperties(baseUrl = "http://ai.test", token = "t0k", failureThreshold = 2)
        val breaking = HttpAiServiceClient(properties, builder, clock)
        repeat(2) {
            server.expect(requestTo("http://ai.test/v1/drafts")).andRespond { throw IOException("connection refused") }
        }
        repeat(2) { assertThrows<AiServiceUnavailableException> { breaking.createDraft(request) } }

        val open = assertThrows<AiServiceUnavailableException> { breaking.createDraft(request) }
        assertThat(open.code).isEqualTo("circuit_open")
        server.verify() // no third request

        clock.advance(properties.openFor.plusSeconds(1))
        server.reset()
        server.expect(requestTo("http://ai.test/v1/drafts"))
            .andRespond(withSuccess("""{"text":"Rascunho"}""", MediaType.APPLICATION_JSON))
        assertThat(breaking.createDraft(request)).containsEntry("text", "Rascunho")
        server.verify()
    }

    @Test
    fun `a 502, 503 or 504 counts as an outage for the circuit`() {
        listOf(HttpStatus.BAD_GATEWAY, HttpStatus.SERVICE_UNAVAILABLE, HttpStatus.GATEWAY_TIMEOUT).forEach { status ->
            server.reset()
            val properties = AiServiceProperties(baseUrl = "http://ai.test", token = "t0k", failureThreshold = 1)
            val breaking = HttpAiServiceClient(properties, builder, MutableClock())
            server.expect(requestTo("http://ai.test/v1/drafts")).andRespond(withStatus(status))

            assertThat(assertThrows<AiServiceUnavailableException> { breaking.createDraft(request) }.status)
                .isEqualTo(status.value())
            assertThat(assertThrows<AiServiceUnavailableException> { breaking.createDraft(request) }.code)
                .isEqualTo("circuit_open")
            server.verify()
        }
    }

    @Test
    fun `a 4xx, a 429 or a 500 is about one request and never opens the circuit`() {
        val properties = AiServiceProperties(baseUrl = "http://ai.test", token = "t0k", failureThreshold = 1)
        val breaking = HttpAiServiceClient(properties, builder, MutableClock())
        val statuses = listOf(HttpStatus.UNPROCESSABLE_CONTENT, HttpStatus.TOO_MANY_REQUESTS, HttpStatus.INTERNAL_SERVER_ERROR)
        statuses.forEach { server.expect(requestTo("http://ai.test/v1/drafts")).andRespond(withStatus(it)) }

        statuses.forEach { status ->
            assertThat(assertThrows<AiServiceUnavailableException> { breaking.createDraft(request) }.status)
                .isEqualTo(status.value())
        }
        server.verify() // every one was called: the circuit stayed closed
    }

    @Test
    fun `a 429 keeps the Retry-After the AI Service asked for, in seconds or as a date (#318)`() {
        val clock = MutableClock()
        val paced = HttpAiServiceClient(AiServiceProperties(baseUrl = "http://ai.test", token = "t0k"), builder, clock)
        val inTwoMinutes = java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME
            .format(clock.instant().plusSeconds(120).atZone(java.time.ZoneOffset.UTC))
        server.expect(requestTo("http://ai.test/v1/drafts"))
            .andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS).header("Retry-After", "45"))
        server.expect(requestTo("http://ai.test/v1/drafts"))
            .andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS).header("Retry-After", inTwoMinutes))
        server.expect(requestTo("http://ai.test/v1/drafts")).andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS))

        assertThat(assertThrows<AiServiceUnavailableException> { paced.createDraft(request) }.retryAfter)
            .isEqualTo(java.time.Duration.ofSeconds(45))
        assertThat(assertThrows<AiServiceUnavailableException> { paced.createDraft(request) }.retryAfter)
            .isEqualTo(java.time.Duration.ofSeconds(120))
        assertThat(assertThrows<AiServiceUnavailableException> { paced.createDraft(request) }.retryAfter).isNull()
        server.verify()
    }

    @Test
    fun `a 502 draft_truncated is about one draft and never opens the circuit`() {
        val properties = AiServiceProperties(baseUrl = "http://ai.test", token = "t0k", failureThreshold = 1)
        val breaking = HttpAiServiceClient(properties, builder, MutableClock())
        repeat(2) {
            server.expect(requestTo("http://ai.test/v1/drafts")).andRespond(
                withStatus(HttpStatus.BAD_GATEWAY).contentType(MediaType.APPLICATION_JSON)
                    .body("""{"code":"draft_truncated","message":"m"}"""),
            )
        }

        repeat(2) {
            assertThat(assertThrows<AiServiceUnavailableException> { breaking.createDraft(request) }.code)
                .isEqualTo("draft_truncated")
        }
        server.verify() // both were called: the circuit stayed closed
    }

    @Test
    fun `a 502 provider_error still counts as an outage`() {
        val properties = AiServiceProperties(baseUrl = "http://ai.test", token = "t0k", failureThreshold = 1)
        val breaking = HttpAiServiceClient(properties, builder, MutableClock())
        server.expect(requestTo("http://ai.test/v1/drafts")).andRespond(
            withStatus(HttpStatus.BAD_GATEWAY).contentType(MediaType.APPLICATION_JSON)
                .body("""{"code":"provider_error","message":"m"}"""),
        )

        assertThrows<AiServiceUnavailableException> { breaking.createDraft(request) }

        assertThat(assertThrows<AiServiceUnavailableException> { breaking.createDraft(request) }.code)
            .isEqualTo("circuit_open")
        server.verify()
    }

    @Test
    fun `a probe that ends with an Error reopens the circuit instead of leaving it half open for good`() {
        val clock = MutableClock()
        val properties = AiServiceProperties(baseUrl = "http://ai.test", token = "t0k", failureThreshold = 1)
        val breaking = HttpAiServiceClient(properties, builder, clock)
        server.expect(requestTo("http://ai.test/v1/drafts")).andRespond { throw IOException("connection refused") }
        server.expect(requestTo("http://ai.test/v1/drafts")).andRespond { throw StackOverflowError() }
        server.expect(requestTo("http://ai.test/v1/drafts"))
            .andRespond(withSuccess("""{"text":"Rascunho"}""", MediaType.APPLICATION_JSON))
        assertThrows<AiServiceUnavailableException> { breaking.createDraft(request) }
        clock.advance(properties.openFor.plusSeconds(1))
        assertThrows<StackOverflowError> { breaking.createDraft(request) }

        assertThat(assertThrows<AiServiceUnavailableException> { breaking.createDraft(request) }.code)
            .isEqualTo("circuit_open") // reopened, not stuck with a probe in flight
        clock.advance(properties.openFor.plusSeconds(1))
        assertThat(breaking.createDraft(request)).containsEntry("text", "Rascunho")
        server.verify()
    }

    @Test
    fun `a probe that fails unexpectedly reopens the circuit instead of leaving it stuck`() {
        val clock = MutableClock()
        val properties = AiServiceProperties(baseUrl = "http://ai.test", token = "t0k", failureThreshold = 1)
        val breaking = HttpAiServiceClient(properties, builder, clock)
        server.expect(requestTo("http://ai.test/v1/drafts")).andRespond { throw IOException("connection refused") }
        server.expect(requestTo("http://ai.test/v1/drafts")).andRespond { throw IllegalStateException("bug") }
        server.expect(requestTo("http://ai.test/v1/drafts"))
            .andRespond(withSuccess("""{"text":"Rascunho"}""", MediaType.APPLICATION_JSON))
        assertThrows<AiServiceUnavailableException> { breaking.createDraft(request) }
        clock.advance(properties.openFor.plusSeconds(1))
        assertThrows<IllegalStateException> { breaking.createDraft(request) }

        clock.advance(properties.openFor.plusSeconds(1))

        assertThat(breaking.createDraft(request)).containsEntry("text", "Rascunho")
        server.verify()
    }

    @Test
    fun `an error maps to AiServiceUnavailableException with status and code, never the body`() {
        server.expect(requestTo("http://ai.test/v1/drafts")).andRespond(
            withStatus(HttpStatus.BAD_GATEWAY).contentType(MediaType.APPLICATION_JSON)
                .body("""{"code":"provider_error","message":"leaked s3cr3t context"}"""),
        )

        val e = assertThrows<AiServiceUnavailableException> { client.createDraft(request) }

        assertThat(e.status).isEqualTo(502)
        assertThat(e.code).isEqualTo("provider_error")
        assertThat(e.message).doesNotContain("s3cr3t")
    }

    @Test
    fun `an unsafe error code is dropped`() {
        server.expect(requestTo("http://ai.test/v1/drafts")).andRespond(
            withStatus(HttpStatus.UNPROCESSABLE_ENTITY).contentType(MediaType.APPLICATION_JSON)
                .body("""{"code":"x; s3cr3t","message":"m"}"""),
        )

        val e = assertThrows<AiServiceUnavailableException> { client.createDraft(request) }

        assertThat(e.status).isEqualTo(422)
        assertThat(e.code).isNull()
    }

    @Test
    fun `an error body that is not JSON has no code`() {
        server.expect(requestTo("http://ai.test/v1/drafts"))
            .andRespond(withStatus(HttpStatus.INTERNAL_SERVER_ERROR).body("<html>s3cr3t</html>"))

        val e = assertThrows<AiServiceUnavailableException> { client.createDraft(request) }

        assertThat(e.status).isEqualTo(500)
        assertThat(e.code).isNull()
    }

    @Test
    fun `a success body that is not JSON maps to invalid_body`() {
        server.expect(requestTo("http://ai.test/v1/drafts")).andRespond(withSuccess("not json", MediaType.APPLICATION_JSON))

        val e = assertThrows<AiServiceUnavailableException> { client.createDraft(request) }

        assertThat(e.status).isEqualTo(200)
        assertThat(e.code).isEqualTo("invalid_body")
    }

    @Test
    fun `a connection error maps to AiServiceUnavailableException with no status`() {
        server.expect(requestTo("http://ai.test/v1/drafts")).andRespond { throw IOException("connection refused") }

        val e = assertThrows<AiServiceUnavailableException> { client.createDraft(request) }

        assertThat(e.status).isNull()
        assertThat(e.code).isEqualTo("unreachable")
    }

    @Test
    fun `gets the excerpt of a reference with the bearer token, the reference encoded`() {
        server.expect(requestTo("http://ai.test/v1/excerpts?reference=Lei%20n.%C2%BA%2046%2F2018%2C%20art.%2027.%C2%BA"))
            .andExpect(method(HttpMethod.GET))
            .andExpect(header(HttpHeaders.AUTHORIZATION, "Bearer t0k"))
            .andRespond(withSuccess("""{"reference":"x","text":"Artigo 27.º ..."}""", MediaType.APPLICATION_JSON))

        assertThat(client.getExcerpt("Lei n.º 46/2018, art. 27.º")).isEqualTo("Artigo 27.º ...")
        server.verify()
    }

    @Test
    fun `an unknown reference is null and is not an outage`() {
        server.expect(ExpectedCount.times(5), requestTo("http://ai.test/v1/excerpts?reference=x"))
            .andRespond(withStatus(HttpStatus.NOT_FOUND))
        repeat(5) { assertThat(client.getExcerpt("x")).isNull() }
        // The circuit is still closed: the next call reaches the service.
        server.reset()
        server.expect(requestTo("http://ai.test/v1/excerpts?reference=x")).andRespond(withSuccess("""{"text":"ok"}""", MediaType.APPLICATION_JSON))
        assertThat(client.getExcerpt("x")).isEqualTo("ok")
    }

    @Test
    fun `an excerpt error maps to the unavailable exception and a body without text is invalid`() {
        server.expect(requestTo("http://ai.test/v1/excerpts?reference=x"))
            .andRespond(withStatus(HttpStatus.BAD_GATEWAY).body("""{"code":"provider_error","detail":"secret"}""").contentType(MediaType.APPLICATION_JSON))
        val outage = assertThrows<AiServiceUnavailableException> { client.getExcerpt("x") }
        assertThat(outage.status).isEqualTo(502)
        assertThat(outage.code).isEqualTo("provider_error")

        server.reset()
        server.expect(requestTo("http://ai.test/v1/excerpts?reference=x")).andRespond(withSuccess("""{"reference":"x"}""", MediaType.APPLICATION_JSON))
        assertThat(assertThrows<AiServiceUnavailableException> { client.getExcerpt("x") }.code).isEqualTo("invalid_body")
    }

    @Test
    fun `a blank token fails an excerpt without any HTTP call`() {
        val unconfigured = HttpAiServiceClient(AiServiceProperties(baseUrl = "http://ai.test", token = ""), builder)

        assertThat(assertThrows<AiServiceUnavailableException> { unconfigured.getExcerpt("x") }.code).isEqualTo("not_configured")
        server.verify()
    }
}

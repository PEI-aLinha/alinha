package pt.alinha.core.aigateway.internal

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.test.web.client.MockRestServiceServer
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
    fun `a blank token fails without any HTTP call`() {
        val unconfigured = HttpAiServiceClient(AiServiceProperties(baseUrl = "http://ai.test", token = " "), builder)

        val e = assertThrows<AiServiceUnavailableException> { unconfigured.createDraft(request) }

        assertThat(e.status).isNull()
        assertThat(e.code).isEqualTo("not_configured")
        server.verify() // no request expected, none made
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
}

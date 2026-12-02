package pt.alinha.bff.session

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.web.reactive.function.client.ClientResponse
import org.springframework.web.reactive.function.client.WebClient
import org.springframework.web.reactive.function.client.WebClientResponseException
import pt.alinha.bff.BffProperties
import reactor.core.publisher.Mono
import reactor.test.StepVerifier
import java.time.Duration
import java.util.concurrent.TimeoutException

class AppClientTest {

    private val hungApp = WebClient.builder().exchangeFunction { Mono.never() }
    private val client = AppClient(hungApp, BffProperties(appTimeout = Duration.ofMillis(50)))

    @Test
    fun `a hung application times out instead of hanging the session`() {
        StepVerifier.create(client.internalMe("token"))
            .expectError(TimeoutException::class.java)
            .verify(Duration.ofSeconds(5))
    }

    @Test
    fun `a hung organization lookup times out too`() {
        StepVerifier.create(client.organization("token", "tenant"))
            .expectError(TimeoutException::class.java)
            .verify(Duration.ofSeconds(5))
    }

    /** An application that answers each path with the given status and body, and records the paths asked. */
    private fun app(vararg answers: Pair<String, Pair<HttpStatus, String>>): Pair<AppClient, MutableList<String>> {
        val asked = mutableListOf<String>()
        val byPath = answers.toMap()
        val builder = WebClient.builder().exchangeFunction { request ->
            asked += request.url().path
            val (status, body) = byPath[request.url().path] ?: (HttpStatus.NOT_FOUND to "")
            Mono.just(
                ClientResponse.create(status)
                    .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                    .body(body)
                    .build(),
            )
        }
        return AppClient(builder, BffProperties(appTimeout = Duration.ofSeconds(5))) to asked
    }

    @Test
    fun `the organization's name comes from the summary, which an analyst may read`() {
        val (client, asked) = app(SUMMARY to (HttpStatus.OK to """{"id": "$ID", "name": "Componentes Águeda"}"""))

        StepVerifier.create(client.organization("token", "tenant"))
            .expectNext(AppOrganization("Componentes Águeda"))
            .verifyComplete()
        assertThat(asked).containsExactly(SUMMARY)
    }

    @Test
    fun `an application without the summary yet still gives the name from the profile`() {
        val (client, asked) = app(PROFILE to (HttpStatus.OK to """{"id": "$ID", "name": "Componentes Águeda"}"""))

        StepVerifier.create(client.organization("token", "tenant"))
            .expectNext(AppOrganization("Componentes Águeda"))
            .verifyComplete()
        assertThat(asked).containsExactly(SUMMARY, PROFILE)
    }

    @Test
    fun `an organization that is not registered yet is not asked for its profile too`() {
        val problem = """{"status": 404, "code": "ORGANIZATION_NOT_REGISTERED"}"""
        val (client, asked) = app(SUMMARY to (HttpStatus.NOT_FOUND to problem))

        StepVerifier.create(client.organization("token", "tenant"))
            .expectError(WebClientResponseException.NotFound::class.java)
            .verify(Duration.ofSeconds(5))
        assertThat(asked).containsExactly(SUMMARY)
    }

    @Test
    fun `a refused summary is not retried on the profile`() {
        val (client, asked) = app(SUMMARY to (HttpStatus.FORBIDDEN to ""))

        StepVerifier.create(client.organization("token", "tenant"))
            .expectError(WebClientResponseException.Forbidden::class.java)
            .verify(Duration.ofSeconds(5))
        assertThat(asked).containsExactly(SUMMARY)
    }

    private companion object {
        const val SUMMARY = "/api/organization/summary"
        const val PROFILE = "/api/organization/profile"
        const val ID = "0b9f6c2e-1f43-4c5a-9d7e-3a2b1c0d9e8f"
    }
}

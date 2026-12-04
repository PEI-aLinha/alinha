package pt.alinha

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse.BodyHandlers
import java.time.Duration
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.test.annotation.DirtiesContext
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer

private val WAIT = Duration.ofSeconds(30)

/**
 * The whole application against an identity provider without the consultants group that refuses to create it (#212):
 * `/actuator/health` says so, and the group the production healthcheck reads stays up.
 */
@Testcontainers
@DirtiesContext
@SpringBootTest(classes = [AlinhaApplication::class], webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ConsultantsGroupHealthTest {
    companion object {
        @Container
        @JvmStatic
        val postgres = PostgreSQLContainer("postgres:17")

        private val identityProvider = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { exchange ->
                when {
                    exchange.requestURI.path.endsWith("/token") ->
                        exchange.answer(200, """{"access_token":"token","expires_in":300}""")
                    exchange.requestMethod == "GET" -> exchange.answer(200, "[]")
                    else -> exchange.answer(403, "{}")
                }
            }
            start()
        }

        private fun HttpExchange.answer(status: Int, body: String) {
            requestBody.use { it.readAllBytes() }
            val bytes = body.toByteArray()
            responseHeaders.add("Content-Type", "application/json")
            sendResponseHeaders(status, bytes.size.toLong())
            responseBody.use { it.write(bytes) }
        }

        @DynamicPropertySource
        @JvmStatic
        fun properties(registry: DynamicPropertyRegistry) {
            registry.add("spring.datasource.url", postgres::getJdbcUrl)
            registry.add("spring.datasource.username", postgres::getUsername)
            registry.add("spring.datasource.password", postgres::getPassword)
            registry.add("spring.flyway.user", postgres::getUsername)
            registry.add("spring.flyway.password", postgres::getPassword)
            registry.add("alinha.jobs.relay.enabled") { "false" }
            registry.add("alinha.jobs.results.enabled") { "false" }
            registry.add("alinha.identity.base-url") { "http://127.0.0.1:${identityProvider.address.port}" }
            registry.add("alinha.identity.client-secret") { "test-only" }
        }

        @AfterAll
        @JvmStatic
        fun stopIdentityProvider() = identityProvider.stop(0)
    }

    @LocalServerPort private var port = 0

    private val http = HttpClient.newHttpClient()

    @Test
    fun `a missing consultants group turns health down, but not the group the healthcheck reads`() {
        val deadline = System.nanoTime() + WAIT.toNanos()
        while (status("/actuator/health") != 503 && System.nanoTime() < deadline) Thread.sleep(200)

        assertThat(status("/actuator/health")).isEqualTo(503)
        assertThat(status("/actuator/health/runtime")).isEqualTo(200)
    }

    private fun status(path: String): Int = http.send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path")).build(), BodyHandlers.discarding(),
    ).statusCode()
}

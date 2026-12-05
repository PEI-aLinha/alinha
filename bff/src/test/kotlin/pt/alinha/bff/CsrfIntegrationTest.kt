package pt.alinha.bff

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.ApplicationContext
import org.springframework.http.MediaType
import org.springframework.security.test.web.reactive.server.SecurityMockServerConfigurers.mockUser
import org.springframework.security.test.web.reactive.server.SecurityMockServerConfigurers.springSecurity
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import org.springframework.security.oauth2.client.oidc.server.session.InMemoryReactiveOidcSessionRegistry
import org.springframework.session.ReactiveMapSessionRepository
import org.springframework.session.Session
import org.springframework.session.config.annotation.web.server.EnableSpringWebSession
import org.springframework.test.web.reactive.server.WebTestClient
import org.springframework.web.reactive.function.BodyInserters
import java.util.concurrent.ConcurrentHashMap

/** The CSRF token is bound to the session (#222): the cookie only hands it to the shell, the session decides. */
@SpringBootTest
class CsrfIntegrationTest {

    @Autowired
    lateinit var context: ApplicationContext

    private val client: WebTestClient
        get() = WebTestClient.bindToApplicationContext(context)
            .apply(springSecurity())
            .apply(mockUser())
            .build()

    /** A session as the shell holds it: the HttpOnly session cookie and the readable CSRF cookie. */
    private data class BrowserSession(val id: String, val csrf: String)

    @Test
    fun `a write with the session's token in X-XSRF-TOKEN is not rejected`() {
        val session = newSession()

        // Past CSRF, the refresh answers 401 because a mock user has no authorized client to refresh.
        refresh(session.id, cookie = session.csrf, header = session.csrf).expectStatus().isUnauthorized
    }

    @Test
    fun `a write without X-XSRF-TOKEN is 403 CSRF_INVALID problem details`() {
        val session = newSession()

        client.post().uri("/auth/refresh")
            .cookie(SESSION_COOKIE, session.id)
            .cookie(CSRF_COOKIE, session.csrf)
            .exchange()
            .expectStatus().isForbidden
            .expectHeader().contentType(MediaType.APPLICATION_PROBLEM_JSON)
            .expectBody()
            .jsonPath("$.type").isEqualTo("about:blank")
            .jsonPath("$.title").isEqualTo("Forbidden")
            .jsonPath("$.status").isEqualTo(403)
            .jsonPath("$.code").isEqualTo("CSRF_INVALID")
            .jsonPath("$.detail").isEqualTo("A página está desatualizada. Recarregue a página e tente de novo.")
    }

    @Test
    fun `a token from another session is rejected`() {
        val victim = newSession()
        val attacker = newSession()

        refresh(victim.id, cookie = attacker.csrf, header = attacker.csrf)
            .expectStatus().isForbidden
            .expectBody().jsonPath("$.code").isEqualTo("CSRF_INVALID")
    }

    @Test
    fun `a matching cookie and header the BFF never issued are rejected`() {
        val session = newSession()

        refresh(session.id, cookie = "forged", header = "forged")
            .expectStatus().isForbidden
            .expectBody().jsonPath("$.code").isEqualTo("CSRF_INVALID")
    }

    @Test
    fun `a lost CSRF cookie is written again with the session's token`() {
        val session = newSession()

        val rewritten = client.get().uri(HEALTH)
            .cookie(SESSION_COOKIE, session.id)
            .exchange()
            .expectStatus().isOk
            .returnResult(String::class.java)
            .responseCookies.getFirst(CSRF_COOKIE)?.value

        assertThat(rewritten).isEqualTo(session.csrf)
    }

    @Test
    fun `logout accepts the token as the _csrf form field and expires the CSRF cookie`() {
        val session = newSession()

        val result = client.post().uri("/auth/logout")
            .cookie(SESSION_COOKIE, session.id)
            .cookie(CSRF_COOKIE, session.csrf)
            .contentType(MediaType.APPLICATION_FORM_URLENCODED)
            .body(BodyInserters.fromFormData("_csrf", session.csrf))
            .exchange()
            .expectStatus().isFound
            .returnResult(String::class.java)

        assertThat(result.responseCookies.getFirst(CSRF_COOKIE)?.maxAge?.isZero).isTrue()
    }

    @Test
    fun `logout without the token is refused`() {
        val session = newSession()

        client.post().uri("/auth/logout")
            .cookie(SESSION_COOKIE, session.id)
            .cookie(CSRF_COOKIE, session.csrf)
            .contentType(MediaType.APPLICATION_FORM_URLENCODED)
            .exchange()
            .expectStatus().isForbidden
    }

    @Test
    fun `an anonymous health probe starts no session`() {
        STORED_SESSIONS.clear()

        WebTestClient.bindToApplicationContext(context).apply(springSecurity()).build()
            .get().uri(HEALTH).exchange()
            .expectStatus().isOk
            .expectCookie().doesNotExist(CSRF_COOKIE)
            .expectCookie().doesNotExist(SESSION_COOKIE)

        assertThat(STORED_SESSIONS).isEmpty()
    }

    private fun refresh(sessionId: String, cookie: String, header: String) =
        client.post().uri("/auth/refresh")
            .cookie(SESSION_COOKIE, sessionId)
            .cookie(CSRF_COOKIE, cookie)
            .header("X-XSRF-TOKEN", header)
            .exchange()

    /** A signed-in GET starts the session and materialises the CSRF cookie, as the shell's first `/api/me` does. */
    private fun newSession(): BrowserSession {
        val cookies = client.get().uri(HEALTH).exchange()
            .expectStatus().isOk
            .expectCookie().exists(SESSION_COOKIE)
            .expectCookie().exists(CSRF_COOKIE)
            .returnResult(String::class.java)
            .responseCookies
        return BrowserSession(
            id = requireNotNull(cookies.getFirst(SESSION_COOKIE)).value,
            csrf = requireNotNull(cookies.getFirst(CSRF_COOKIE)).value,
        )
    }

    companion object {
        private const val HEALTH = "/actuator/health/liveness"
        private const val SESSION_COOKIE = "ALINHA_SESSION"
        private const val CSRF_COOKIE = "XSRF-TOKEN"

        val STORED_SESSIONS = ConcurrentHashMap<String, Session>()
    }

    /** No Redis in the tests: the WebSession store is an in-memory map, replacing the Redis repository. */
    @TestConfiguration
    @EnableSpringWebSession
    class InMemorySessions {
        @Bean
        fun sessionRepository() = ReactiveMapSessionRepository(STORED_SESSIONS)

        /** The back-channel logout registry is in Redis too. */
        @Bean
        @Primary
        fun oidcSessionRegistry() = InMemoryReactiveOidcSessionRegistry()
    }
}

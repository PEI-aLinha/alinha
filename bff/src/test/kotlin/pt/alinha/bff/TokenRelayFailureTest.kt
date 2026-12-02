package pt.alinha.bff

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import org.springframework.security.oauth2.client.oidc.server.session.InMemoryReactiveOidcSessionRegistry
import org.springframework.http.MediaType
import org.springframework.security.oauth2.client.ClientAuthorizationException
import org.springframework.security.oauth2.client.OAuth2AuthorizeRequest
import org.springframework.security.oauth2.client.ReactiveOAuth2AuthorizedClientManager
import org.springframework.security.oauth2.core.OAuth2Error
import org.springframework.security.test.web.reactive.server.SecurityMockServerConfigurers.mockOidcLogin
import org.springframework.security.test.web.reactive.server.SecurityMockServerConfigurers.springSecurity
import org.springframework.session.ReactiveMapSessionRepository
import org.springframework.session.Session
import org.springframework.session.config.annotation.web.server.EnableSpringWebSession
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.reactive.server.WebTestClient
import reactor.core.publisher.Mono
import java.util.concurrent.ConcurrentHashMap

@SpringBootTest
class TokenRelayFailureTest {

    @Autowired
    lateinit var context: ApplicationContext

    @Autowired
    lateinit var sessionRepository: ReactiveMapSessionRepository

    @MockitoBean
    lateinit var clientManager: ReactiveOAuth2AuthorizedClientManager

    @BeforeEach
    fun clearSessions() = STORED_SESSIONS.clear()

    private fun givenRefreshFails(code: String) {
        Mockito.`when`(clientManager.authorize(Mockito.any<OAuth2AuthorizeRequest>()))
            .thenReturn(Mono.error(ClientAuthorizationException(OAuth2Error(code), "keycloak")))
    }

    private fun client() = WebTestClient.bindToApplicationContext(context)
        .apply(springSecurity())
        .apply(mockOidcLogin())
        .build()

    private fun storedSession(): String {
        val session = sessionRepository.createSession().block()!!
        sessionRepository.save(session).block()
        return session.id
    }

    @Test
    fun `a rejected refresh token on a relayed call answers 401 JSON, not 500`() {
        givenRefreshFails("invalid_grant")

        client().get().uri("/api/organization/assets").exchange()
            .expectStatus().isUnauthorized
            .expectHeader().contentType(MediaType.APPLICATION_PROBLEM_JSON)
            .expectBody()
            .jsonPath("$.title").isEqualTo("Unauthorized")
            .jsonPath("$.status").isEqualTo(401)
    }

    /** A removed or disabled account: the next call must not find a session to try again with. */
    @Test
    fun `a rejected refresh token on a relayed call ends the BFF session`() {
        givenRefreshFails("invalid_grant")
        val sessionId = storedSession()

        client().get().uri("/api/organization/assets").cookie("ALINHA_SESSION", sessionId).exchange()
            .expectStatus().isUnauthorized

        assertThat(STORED_SESSIONS).isEmpty()
    }

    @Test
    fun `another token endpoint error keeps the BFF session`() {
        givenRefreshFails("invalid_token_response")
        val sessionId = storedSession()

        client().get().uri("/api/organization/assets").cookie("ALINHA_SESSION", sessionId).exchange()
            .expectStatus().isUnauthorized

        assertThat(STORED_SESSIONS).containsKey(sessionId)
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

    private companion object {
        val STORED_SESSIONS = ConcurrentHashMap<String, Session>()
    }
}

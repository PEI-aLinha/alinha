package pt.alinha.bff.auth

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.JOSEObjectType
import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.RSAKey
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import com.sun.net.httpserver.HttpServer
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.http.MediaType
import org.springframework.security.oauth2.client.oidc.server.session.ReactiveOidcSessionRegistry
import org.springframework.security.oauth2.client.oidc.session.OidcSessionInformation
import org.springframework.security.oauth2.core.oidc.OidcIdToken
import org.springframework.security.oauth2.core.oidc.user.DefaultOidcUser
import org.springframework.session.ReactiveSessionRepository
import org.springframework.session.Session
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.reactive.server.WebTestClient
import org.springframework.web.reactive.function.BodyInserters
import org.testcontainers.containers.GenericContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.utility.DockerImageName
import java.net.InetSocketAddress
import java.time.Instant
import java.util.Date
import java.util.UUID

/**
 * OIDC back-channel logout (#218): Keycloak posts a signed logout token when a session ends there (a member removed,
 * an account disabled, an admin logout) and the BFF deletes the matching session from Redis at once, instead of
 * letting it live until the access token expires.
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class BackChannelLogoutTest {

    @LocalServerPort
    var port: Int = 0

    @Autowired
    lateinit var sessionRepository: ReactiveSessionRepository<*>

    @Suppress("UNCHECKED_CAST")
    private val sessions get() = sessionRepository as ReactiveSessionRepository<Session>

    @Autowired
    lateinit var registry: ReactiveOidcSessionRegistry

    private val client: WebTestClient
        get() = WebTestClient.bindToServer().baseUrl("http://localhost:$port").build()

    /** A logged-in BFF session for the Keycloak session [sid], as the login leaves it. */
    private fun loggedIn(sid: String): String {
        val session = sessions.createSession().block()!!
        session.setAttribute("marker", "logged in")
        sessions.save(session).block()
        val user = DefaultOidcUser(
            emptyList(),
            OidcIdToken.withTokenValue("id-token").issuer(ISSUER).audience(listOf("bff")).subject(SUBJECT)
                .claim("sid", sid).issuedAt(Instant.now()).expiresAt(Instant.now().plusSeconds(300)).build(),
        )
        registry.saveSessionInformation(OidcSessionInformation(session.id, emptyMap(), user)).block()
        return session.id
    }

    private fun postLogout(token: String) =
        client.post().uri("/logout/connect/back-channel/keycloak")
            .contentType(MediaType.APPLICATION_FORM_URLENCODED)
            .body(BodyInserters.fromFormData("logout_token", token))
            .exchange()

    @Test
    fun `a valid logout token deletes the matching BFF session`() {
        val sid = UUID.randomUUID().toString()
        val sessionId = loggedIn(sid)
        val other = loggedIn(UUID.randomUUID().toString())

        postLogout(logoutToken(sid)).expectStatus().isOk

        assertThat(sessions.findById(sessionId).block()).isNull()
        assertThat(sessions.findById(other).block()).isNotNull
    }

    /** No CSRF token and no session cookie: Keycloak calls server to server. */
    @Test
    fun `the endpoint needs neither a session nor a CSRF token`() {
        postLogout(logoutToken(UUID.randomUUID().toString())).expectStatus().isOk
    }

    @Test
    fun `a logout token signed by another key is refused and deletes nothing`() {
        val sid = UUID.randomUUID().toString()
        val sessionId = loggedIn(sid)

        postLogout(logoutToken(sid, key = RSAKeyGenerator(2048).keyID("kc").generate())).expectStatus().isBadRequest

        assertThat(sessions.findById(sessionId).block()).isNotNull
    }

    @Test
    fun `a logout token from another issuer is refused`() {
        val sid = UUID.randomUUID().toString()
        val sessionId = loggedIn(sid)

        postLogout(logoutToken(sid, issuer = "http://evil.test/realms/alinha")).expectStatus().isBadRequest

        assertThat(sessions.findById(sessionId).block()).isNotNull
    }

    @Test
    fun `a token that is not a logout token is refused`() {
        val sid = UUID.randomUUID().toString()
        val sessionId = loggedIn(sid)

        postLogout(logoutToken(sid, events = false)).expectStatus().isBadRequest

        assertThat(sessions.findById(sessionId).block()).isNotNull
    }

    private fun logoutToken(
        sid: String,
        key: RSAKey = SIGNING_KEY,
        issuer: String = ISSUER,
        events: Boolean = true,
    ): String {
        val claims = JWTClaimsSet.Builder()
            .issuer(issuer)
            .audience("bff")
            .subject(SUBJECT)
            .issueTime(Date())
            .jwtID(UUID.randomUUID().toString())
            .claim("sid", sid)
            .apply { if (events) claim("events", mapOf(BACK_CHANNEL_LOGOUT_EVENT to emptyMap<String, Any>())) }
            .build()
        val header = JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.keyID).type(JOSEObjectType("logout+jwt")).build()
        return SignedJWT(header, claims).apply { sign(RSASSASigner(key)) }.serialize()
    }

    companion object {
        private const val ISSUER = "http://keycloak.test/realms/alinha"
        private const val SUBJECT = "analyst-1"
        private const val BACK_CHANNEL_LOGOUT_EVENT = "http://schemas.openid.net/event/backchannel-logout"

        private val SIGNING_KEY: RSAKey = RSAKeyGenerator(2048).keyID("kc").generate()

        /** Keycloak's JWK set endpoint, serving the public half of [SIGNING_KEY]. */
        private val jwks: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            val body = JWKSet(SIGNING_KEY.toPublicJWK()).toString().toByteArray()
            createContext("/certs") { exchange ->
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
            start()
        }

        @Container
        @JvmStatic
        val redis = GenericContainer<Nothing>(DockerImageName.parse("redis:8-alpine"))
            .apply { withExposedPorts(6379) }

        @DynamicPropertySource
        @JvmStatic
        fun properties(registry: DynamicPropertyRegistry) {
            registry.add("spring.data.redis.host") { redis.host }
            registry.add("spring.data.redis.port") { redis.getMappedPort(6379) }
            registry.add("spring.security.oauth2.client.provider.keycloak.jwk-set-uri") {
                "http://127.0.0.1:${jwks.address.port}/certs"
            }
            registry.add("alinha.bff.issuer-uri") { ISSUER }
        }

        @AfterAll
        @JvmStatic
        fun stopJwks() = jwks.stop(0)
    }
}

package pt.alinha.bff.auth

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory
import org.springframework.data.redis.core.ReactiveStringRedisTemplate
import org.springframework.security.oauth2.client.oidc.authentication.logout.OidcLogoutToken
import org.springframework.security.oauth2.client.oidc.session.OidcSessionInformation
import org.springframework.security.oauth2.core.oidc.OidcIdToken
import org.springframework.security.oauth2.core.oidc.user.DefaultOidcUser
import org.testcontainers.containers.GenericContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.utility.DockerImageName
import java.time.Instant

/** The registry must live in Redis: Keycloak's logout call may reach any BFF instance, not the one that logged in. */
@Testcontainers
class RedisOidcSessionRegistryTest {

    private val registry = RedisOidcSessionRegistry(redis)

    @BeforeEach
    fun flush() {
        redis.execute { it.serverCommands().flushAll() }.blockLast()
    }

    @Test
    fun `a logout token with a sid removes that provider session only`() {
        registry.saveSessionInformation(info("client-1", sid = "kc-1")).block()
        registry.saveSessionInformation(info("client-2", sid = "kc-2")).block()

        val removed = registry.removeSessionInformation(logoutToken(sid = "kc-1")).collectList().block()!!

        assertThat(removed.map { it.sessionId }).containsExactly("client-1")
        assertThat(registry.removeSessionInformation("client-2").block()?.sessionId).isEqualTo("client-2")
    }

    @Test
    fun `a logout token without a sid removes every session of the subject`() {
        registry.saveSessionInformation(info("client-1", sid = "kc-1")).block()
        registry.saveSessionInformation(info("client-2", sid = "kc-2")).block()
        registry.saveSessionInformation(info("client-3", sid = "kc-3", subject = "someone-else")).block()

        val removed = registry.removeSessionInformation(logoutToken(sid = null)).collectList().block()!!

        assertThat(removed.map { it.sessionId }).containsExactlyInAnyOrder("client-1", "client-2")
    }

    @Test
    fun `a logout token from another issuer or for another client removes nothing`() {
        registry.saveSessionInformation(info("client-1", sid = "kc-1")).block()

        val otherIssuer =
            registry.removeSessionInformation(logoutToken(sid = "kc-1", issuer = "http://evil.test/realms/alinha"))
        val otherClient = registry.removeSessionInformation(logoutToken(sid = "kc-1", audience = "another-client"))

        assertThat(otherIssuer.collectList().block()).isEmpty()
        assertThat(otherClient.collectList().block()).isEmpty()
        assertThat(registry.removeSessionInformation("client-1").block()).isNotNull
    }

    /** Spring renames the session at login (changeSessionId): it removes the old id and saves the information again. */
    @Test
    fun `removing by client session id answers the information and forgets it`() {
        registry.saveSessionInformation(info("client-1", sid = "kc-1")).block()

        val removed = registry.removeSessionInformation("client-1").block()!!
        registry.saveSessionInformation(removed.withSessionId("client-1b")).block()

        assertThat(removed.principal.getClaimAsString("sid")).isEqualTo("kc-1")
        assertThat(registry.removeSessionInformation("client-1").block()).isNull()
        val byToken = registry.removeSessionInformation(logoutToken(sid = "kc-1")).collectList().block()!!
        assertThat(byToken.map { it.sessionId }).containsExactly("client-1b")
    }

    @Test
    fun `entries expire with the session`() {
        registry.saveSessionInformation(info("client-1", sid = "kc-1")).block()

        val ttls = redis.keys("alinha:bff:oidc:*").flatMap { redis.getExpire(it) }.collectList().block()!!

        assertThat(ttls).hasSize(3).allSatisfy { assertThat(it).isPositive() }
    }

    private fun info(clientSessionId: String, sid: String, subject: String = SUBJECT) = OidcSessionInformation(
        clientSessionId,
        mapOf("X-XSRF-TOKEN" to "csrf"),
        DefaultOidcUser(
            emptyList(),
            OidcIdToken.withTokenValue("id-token")
                .issuer(ISSUER)
                .audience(listOf("bff"))
                .subject(subject)
                .claim("sid", sid)
                .issuedAt(Instant.now())
                .expiresAt(Instant.now().plusSeconds(300))
                .build(),
        ),
    )

    private fun logoutToken(sid: String?, issuer: String = ISSUER, audience: String = "bff") =
        OidcLogoutToken.withTokenValue("logout-token")
            .issuer(issuer)
            .audience(listOf(audience))
            .subject(SUBJECT)
            .issuedAt(Instant.now())
            .jti("logout-1")
            .apply { if (sid != null) sessionId(sid) }
            .build()

    companion object {
        private const val ISSUER = "http://localhost:8180/realms/alinha"
        private const val SUBJECT = "analyst-1"

        @Container
        @JvmStatic
        val container = GenericContainer<Nothing>(DockerImageName.parse("redis:8-alpine"))
            .apply { withExposedPorts(6379) }

        private val connections by lazy {
            LettuceConnectionFactory(container.host, container.getMappedPort(6379)).apply { afterPropertiesSet() }
        }

        val redis by lazy { ReactiveStringRedisTemplate(connections) }

        @AfterAll
        @JvmStatic
        fun close() = connections.destroy()
    }
}

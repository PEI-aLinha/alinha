package pt.alinha.bff.session

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.mockito.Mockito.mock
import org.slf4j.LoggerFactory
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.mock.http.server.reactive.MockServerHttpRequest
import org.springframework.mock.web.server.MockServerWebExchange
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.oauth2.client.ClientAuthorizationException
import org.springframework.security.oauth2.client.OAuth2AuthorizeRequest
import org.springframework.security.oauth2.client.OAuth2AuthorizedClient
import org.springframework.security.oauth2.client.ReactiveOAuth2AuthorizedClientManager
import org.springframework.security.oauth2.client.registration.ClientRegistration
import org.springframework.security.oauth2.core.AuthorizationGrantType
import org.springframework.security.oauth2.core.OAuth2AccessToken
import org.springframework.security.oauth2.core.OAuth2Error
import org.springframework.security.oauth2.core.OAuth2RefreshToken
import org.springframework.security.oauth2.core.oidc.OidcIdToken
import org.springframework.security.oauth2.core.oidc.user.DefaultOidcUser
import org.springframework.web.reactive.function.client.WebClientResponseException
import org.springframework.web.server.ResponseStatusException
import pt.alinha.bff.BffProperties
import pt.alinha.bff.auth.TokenRefreshService
import reactor.core.publisher.Mono
import reactor.test.StepVerifier
import java.time.Duration
import java.time.Instant
import java.util.UUID

class MeServiceTest {

    private val token = "access-token"
    private val exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/api/me").build())
    private val authentication = UsernamePasswordAuthenticationToken("rui", null, emptyList())
    private val clients = mock(ReactiveOAuth2AuthorizedClientManager::class.java)
    private val app = mock(AppClient::class.java)

    private val refresher = mock(TokenRefreshService::class.java)

    private val registration = ClientRegistration.withRegistrationId("keycloak")
        .clientId("bff")
        .clientSecret("secret")
        .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
        .redirectUri("http://localhost:8081/login/oauth2/code/keycloak")
        .authorizationUri("http://keycloak/auth")
        .tokenUri("http://keycloak/token")
        .build()

    private fun authorizedClient(value: String, issuedAt: Instant) = OAuth2AuthorizedClient(
        registration,
        "rui",
        OAuth2AccessToken(OAuth2AccessToken.TokenType.BEARER, value, issuedAt, issuedAt.plusSeconds(300)),
        OAuth2RefreshToken("refresh", issuedAt),
    )

    private val authorizedClient = authorizedClient(token, Instant.now())

    private val service = MeService(app, clients, refresher, BffProperties(meTokenMaxAge = Duration.ofSeconds(10)))

    /** Asks the application every time, for the tests that count its answers. */
    private val uncached = MeService(app, clients, refresher, BffProperties(organizationNameTtl = Duration.ZERO))

    private fun user(vararg claims: Pair<String, Any>): DefaultOidcUser {
        val idToken = OidcIdToken.withTokenValue("id")
            .issuer("http://keycloak/realms/alinha")
            .subject("user-1")
            .issuedAt(Instant.now())
            .expiresAt(Instant.now().plusSeconds(60))
            .claim("name", "Rui Santos")
            .apply { claims.forEach { (key, value) -> claim(key, value) } }
            .build()
        return DefaultOidcUser(emptyList(), idToken)
    }

    private fun givenSession() {
        Mockito.`when`(clients.authorize(Mockito.any<OAuth2AuthorizeRequest>()))
            .thenReturn(Mono.just(authorizedClient))
    }

    @Test
    fun `composes the session from the app permissions and the organization profiles`() {
        givenSession()
        val first = UUID.randomUUID().toString()
        val second = UUID.randomUUID().toString()
        Mockito.`when`(app.internalMe(token))
            .thenReturn(
                Mono.just(
                    InternalMe(
                        listOf("consultant"),
                        listOf("plugins:read", "session:read"),
                        listOf(first, second),
                    ),
                ),
            )
        Mockito.`when`(app.organization(token, first)).thenReturn(Mono.just(AppOrganization("Componentes Águeda")))
        Mockito.`when`(app.organization(token, second)).thenReturn(Mono.just(AppOrganization("Metalúrgica de Aveiro")))

        StepVerifier.create(service.me(exchange, authentication, user()))
            .assertNext { me ->
                assertThat(me.user).isEqualTo(MeUser("user-1", "Rui Santos", null))
                assertThat(me.roles).containsExactly("consultant")
                assertThat(me.organizations.map { it.name })
                    .containsExactly("Componentes Águeda", "Metalúrgica de Aveiro")
                assertThat(me.organizations.map { it.id }).containsExactly(first, second)
                // ADR 0006: a slug that is not the tenant UUID could collide with a plugin page at /portfolio/<path>.
                assertThat(me.organizations).allSatisfy {
                    assertThat(it.slug).describedAs("slug of %s (ADR 0006)", it.id).isEqualTo(it.id)
                }
            }
            .verifyComplete()
    }

    @Test
    fun `after a refresh it uses the app tenants, not the stale id token claims`() {
        givenSession()
        val oldTenant = UUID.randomUUID().toString()
        val newTenant = UUID.randomUUID().toString()
        Mockito.`when`(app.internalMe(token))
            .thenReturn(Mono.just(InternalMe(listOf("responsible"), listOf("session:read"), listOf(newTenant))))
        Mockito.`when`(app.organization(token, newTenant)).thenReturn(Mono.just(AppOrganization("Nova Águeda")))

        StepVerifier.create(service.me(exchange, authentication, user("tenant_id" to oldTenant)))
            .assertNext { me ->
                assertThat(me.organizations.map { it.id }).containsExactly(newTenant)
                assertThat(me.organizations.map { it.name }).containsExactly("Nova Águeda")
            }
            .verifyComplete()
    }

    /** A reload must show what changed in Keycloak since the token was issued (#218): a new client, a removed one. */
    @Test
    fun `an older access token is refreshed before asking the app`() {
        val stale = authorizedClient("stale", Instant.now().minusSeconds(60))
        Mockito.`when`(clients.authorize(Mockito.any<OAuth2AuthorizeRequest>())).thenReturn(Mono.just(stale))
        Mockito.`when`(refresher.renew(stale, authentication, exchange))
            .thenReturn(Mono.just(authorizedClient("fresh", Instant.now())))
        val tenant = UUID.randomUUID().toString()
        Mockito.`when`(app.internalMe("fresh"))
            .thenReturn(Mono.just(InternalMe(listOf("consultant"), listOf("session:read"), listOf(tenant))))
        Mockito.`when`(app.organization("fresh", tenant)).thenReturn(Mono.just(AppOrganization("Nova Águeda")))

        StepVerifier.create(service.me(exchange, authentication, user()))
            .assertNext { me -> assertThat(me.organizations.map { it.id }).containsExactly(tenant) }
            .verifyComplete()
    }

    /** `reauthenticate()` refreshes and then asks /api/me: the token it just got is not refreshed again. */
    @Test
    fun `a token issued moments ago is used as is`() {
        givenSession()
        Mockito.`when`(app.internalMe(token))
            .thenReturn(Mono.just(InternalMe(listOf("registrant"), listOf("session:read"), emptyList())))

        StepVerifier.create(service.me(exchange, authentication, user())).expectNextCount(1).verifyComplete()

        Mockito.verifyNoInteractions(refresher)
    }

    /** A Keycloak blip must not cost the session: the current token is still valid. */
    @Test
    fun `a refresh that fails for another reason falls back to the current token`() {
        val stale = authorizedClient(token, Instant.now().minusSeconds(60))
        Mockito.`when`(clients.authorize(Mockito.any<OAuth2AuthorizeRequest>())).thenReturn(Mono.just(stale))
        Mockito.`when`(refresher.renew(stale, authentication, exchange))
            .thenReturn(Mono.error(ClientAuthorizationException(OAuth2Error("invalid_token_response"), "keycloak")))
        Mockito.`when`(app.internalMe(token))
            .thenReturn(Mono.just(InternalMe(listOf("registrant"), listOf("session:read"), emptyList())))

        StepVerifier.create(service.me(exchange, authentication, user()))
            .assertNext { me -> assertThat(me.roles).containsExactly("registrant") }
            .verifyComplete()
    }

    /** A removed analyst reloads: Keycloak refuses the refresh token, the session ends and the shell goes to login. */
    @Test
    fun `a refused refresh of an older token ends the session`() {
        val session = exchange.session.block()!!.apply { start() }
        val stale = authorizedClient(token, Instant.now().minusSeconds(60))
        Mockito.`when`(clients.authorize(Mockito.any<OAuth2AuthorizeRequest>())).thenReturn(Mono.just(stale))
        Mockito.`when`(refresher.renew(stale, authentication, exchange))
            .thenReturn(Mono.error(ClientAuthorizationException(OAuth2Error("invalid_grant"), "keycloak")))

        StepVerifier.create(service.me(exchange, authentication, user()))
            .expectErrorMatches { it is ResponseStatusException && it.statusCode == HttpStatus.UNAUTHORIZED }
            .verify()

        assertThat(session.isExpired).isTrue()
    }

    @Test
    fun `names an organization without a profile neutrally, never with its id`() {
        givenSession()
        val tenant = UUID.randomUUID().toString()
        Mockito.`when`(app.internalMe(token))
            .thenReturn(Mono.just(InternalMe(listOf("responsible"), listOf("session:read"), listOf(tenant))))
        Mockito.`when`(app.organization(token, tenant))
            .thenReturn(Mono.error(notFound()))

        StepVerifier.create(service.me(exchange, authentication, user()))
            .assertNext { me ->
                assertThat(me.organizations).containsExactly(MeOrganization(tenant, tenant, UNNAMED_ORGANIZATION))
            }
            .verifyComplete()
    }

    @Test
    fun `a non-404 profile error is still swallowed for the login to work`() {
        givenSession()
        val tenant = UUID.randomUUID().toString()
        Mockito.`when`(app.internalMe(token))
            .thenReturn(Mono.just(InternalMe(listOf("responsible"), listOf("session:read"), listOf(tenant))))
        Mockito.`when`(app.organization(token, tenant))
            .thenReturn(Mono.error(serverError()))

        StepVerifier.create(service.me(exchange, authentication, user()))
            .assertNext { me ->
                assertThat(me.organizations).containsExactly(MeOrganization(tenant, tenant, UNNAMED_ORGANIZATION))
            }
            .verifyComplete()
    }

    @Test
    fun `warns about a failing profile lookup once, until it answers again`() {
        givenSession()
        val tenant = UUID.randomUUID().toString()
        Mockito.`when`(app.internalMe(token))
            .thenReturn(Mono.just(InternalMe(listOf("responsible"), listOf("session:read"), listOf(tenant))))
        val found = Mono.just(AppOrganization("Componentes Águeda"))

        assertThat(warningsAfter(tenant, Mono.error(serverError()), Mono.error(serverError()))).isEqualTo(1)
        assertThat(warningsAfter(tenant, found, Mono.error(serverError()))).isEqualTo(1)
        // A 404 is an answer too: the failure that follows it is a new one.
        assertThat(warningsAfter(tenant, Mono.error(notFound()), Mono.error(serverError()))).isEqualTo(1)
    }

    /** Calls /api/me once per profile answer and counts the warnings logged meanwhile. */
    private fun warningsAfter(tenant: String, vararg answers: Mono<AppOrganization>): Int {
        val logger = LoggerFactory.getLogger(MeService::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            answers.forEach { answer ->
                Mockito.`when`(app.organization(token, tenant)).thenReturn(answer)
                StepVerifier.create(uncached.me(exchange, authentication, user())).expectNextCount(1).verifyComplete()
            }
        } finally {
            logger.detachAppender(appender)
        }
        return appender.list.count { it.level == Level.WARN }
    }

    @Test
    fun `asks the application for an organization's name once while it is fresh`() {
        givenSession()
        val tenant = UUID.randomUUID().toString()
        Mockito.`when`(app.internalMe(token)).thenReturn(Mono.just(InternalMe(listOf("responsible"), emptyList(), listOf(tenant))))
        Mockito.`when`(app.organization(token, tenant)).thenReturn(Mono.just(AppOrganization("Componentes Águeda")))

        repeat(3) {
            StepVerifier.create(service.me(exchange, authentication, user()))
                .assertNext { me -> assertThat(me.organizations.map { it.name }).containsExactly("Componentes Águeda") }
                .verifyComplete()
        }

        Mockito.verify(app, Mockito.times(1)).organization(token, tenant)
    }

    @Test
    fun `asks again when the name is no longer fresh, so a renamed organization shows its new name`() {
        val noCache = MeService(app, clients, refresher, BffProperties(organizationNameTtl = Duration.ZERO))
        givenSession()
        val tenant = UUID.randomUUID().toString()
        Mockito.`when`(app.internalMe(token)).thenReturn(Mono.just(InternalMe(listOf("responsible"), emptyList(), listOf(tenant))))
        Mockito.`when`(app.organization(token, tenant))
            .thenReturn(Mono.just(AppOrganization("Nome antigo")), Mono.just(AppOrganization("Nome novo")))

        StepVerifier.create(noCache.me(exchange, authentication, user())).expectNextCount(1).verifyComplete()
        StepVerifier.create(noCache.me(exchange, authentication, user()))
            .assertNext { me -> assertThat(me.organizations.map { it.name }).containsExactly("Nome novo") }
            .verifyComplete()
    }

    @Test
    fun `does not keep the neutral name of an organization whose profile could not be read`() {
        givenSession()
        val tenant = UUID.randomUUID().toString()
        Mockito.`when`(app.internalMe(token)).thenReturn(Mono.just(InternalMe(listOf("responsible"), emptyList(), listOf(tenant))))
        Mockito.`when`(app.organization(token, tenant))
            .thenReturn(Mono.error(RuntimeException("down")), Mono.just(AppOrganization("Componentes Águeda")))

        StepVerifier.create(service.me(exchange, authentication, user())).expectNextCount(1).verifyComplete()
        StepVerifier.create(service.me(exchange, authentication, user()))
            .assertNext { me -> assertThat(me.organizations.map { it.name }).containsExactly("Componentes Águeda") }
            .verifyComplete()
    }

    @Test
    fun `a registrant with no organization gets an empty list`() {
        givenSession()
        Mockito.`when`(app.internalMe(token))
            .thenReturn(Mono.just(InternalMe(listOf("registrant"), listOf("session:read"), emptyList())))

        StepVerifier.create(service.me(exchange, authentication, user()))
            .assertNext { assertThat(it.organizations).isEmpty() }
            .verifyComplete()
    }

    @Test
    fun `without a stored authorized client the answer is 401`() {
        Mockito.`when`(clients.authorize(Mockito.any<OAuth2AuthorizeRequest>()))
            .thenReturn(Mono.empty())

        StepVerifier.create(service.me(exchange, authentication, user()))
            .expectErrorMatches { it is ResponseStatusException && it.statusCode == HttpStatus.UNAUTHORIZED }
            .verify()
    }

    @Test
    fun `a token with no known role is a session without roles, not an error`() {
        givenSession()
        Mockito.`when`(app.internalMe(token)).thenReturn(Mono.error(status(403)))

        StepVerifier.create(service.me(exchange, authentication, user()))
            .assertNext { me ->
                assertThat(me.roles).isEmpty()
                assertThat(me.permissions).isEmpty()
                assertThat(me.organizations).isEmpty()
            }
            .verifyComplete()
    }

    @Test
    fun `an expired refresh token or SSO session is 401, so the shell goes to login`() {
        Mockito.`when`(clients.authorize(Mockito.any<OAuth2AuthorizeRequest>()))
            .thenReturn(Mono.error(ClientAuthorizationException(OAuth2Error("invalid_grant"), "keycloak")))

        StepVerifier.create(service.me(exchange, authentication, user()))
            .expectErrorMatches { it is ResponseStatusException && it.statusCode == HttpStatus.UNAUTHORIZED }
            .verify()
    }

    @Test
    fun `a rejected refresh token ends the BFF session`() {
        val session = exchange.session.block()!!.apply { start() }
        Mockito.`when`(clients.authorize(Mockito.any<OAuth2AuthorizeRequest>()))
            .thenReturn(Mono.error(ClientAuthorizationException(OAuth2Error("invalid_grant"), "keycloak")))

        StepVerifier.create(service.me(exchange, authentication, user()))
            .expectErrorMatches { it is ResponseStatusException && it.statusCode == HttpStatus.UNAUTHORIZED }
            .verify()

        assertThat(session.isExpired).isTrue()
    }

    @Test
    fun `a token the app refuses is 401`() {
        givenSession()
        Mockito.`when`(app.internalMe(token)).thenReturn(Mono.error(status(401)))

        StepVerifier.create(service.me(exchange, authentication, user()))
            .expectErrorMatches { it is ResponseStatusException && it.statusCode == HttpStatus.UNAUTHORIZED }
            .verify()
    }

    @Test
    fun `an app failure is still 502`() {
        givenSession()
        Mockito.`when`(app.internalMe(token)).thenReturn(Mono.error(serverError()))

        StepVerifier.create(service.me(exchange, authentication, user()))
            .expectError(MeFailure::class.java)
            .verify()
    }

    @Test
    fun `an application that does not answer in time is 502`() {
        givenSession()
        Mockito.`when`(app.internalMe(token)).thenReturn(Mono.error(java.util.concurrent.TimeoutException()))

        StepVerifier.create(service.me(exchange, authentication, user()))
            .expectError(MeFailure::class.java)
            .verify()
    }

    private fun status(code: Int) =
        WebClientResponseException.create(code, "status $code", HttpHeaders.EMPTY, ByteArray(0), null)

    private fun notFound() =
        WebClientResponseException.create(404, "Not Found", HttpHeaders.EMPTY, ByteArray(0), null)

    private fun serverError() =
        WebClientResponseException.create(500, "Server Error", HttpHeaders.EMPTY, ByteArray(0), null)
}

package pt.alinha.bff.ratelimit

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.mockito.Mockito
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.data.redis.core.ReactiveStringRedisTemplate
import org.springframework.data.redis.core.script.RedisScript
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.mock.http.server.reactive.MockServerHttpRequest
import org.springframework.mock.web.server.MockServerWebExchange
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.oauth2.client.OAuth2AuthorizedClient
import org.springframework.security.oauth2.client.ReactiveOAuth2AuthorizedClientManager
import org.springframework.security.oauth2.client.registration.ClientRegistration
import org.springframework.security.oauth2.core.AuthorizationGrantType
import org.springframework.security.oauth2.core.OAuth2AccessToken
import org.springframework.security.oauth2.core.OAuth2AuthorizationException
import org.springframework.security.oauth2.core.OAuth2Error
import org.springframework.security.oauth2.core.OAuth2ErrorCodes
import org.springframework.security.oauth2.core.oidc.user.OidcUser
import org.springframework.web.server.WebFilterChain
import pt.alinha.bff.BffProperties
import pt.alinha.bff.session.AppClient
import pt.alinha.bff.session.InternalMe
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import reactor.test.StepVerifier
import tools.jackson.databind.json.JsonMapper
import tools.jackson.module.kotlin.readValue
import java.net.URI
import java.time.Instant

@ExtendWith(OutputCaptureExtension::class)
class RedisRateLimitFilterTest {

    private val redis = mock(ReactiveStringRedisTemplate::class.java)
    private val chain = mock(WebFilterChain::class.java)
    private val clients = mock(ReactiveOAuth2AuthorizedClientManager::class.java)
    private val app = mock(AppClient::class.java)
    private val props = BffProperties(rateLimit = BffProperties.RateLimit(requests = 2))
    private val guard = RateLimitGuard(redis, props)
    private val filter = RedisRateLimitFilter(guard, props, clients, app)

    @BeforeEach
    fun noSessionTokenByDefault() {
        // A test that wants a tenant stubs this with `signedInAs`.
        Mockito.`when`(clients.authorize(Mockito.any()))
            .thenReturn(Mono.empty())
    }

    /** What the app answers on `/internal/me`: the tenants the access token, not the ID token, holds. */
    private fun signedInAs(vararg tenants: String) {
        val registration = ClientRegistration.withRegistrationId("keycloak")
            .clientId("bff")
            .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
            .redirectUri("{baseUrl}/login/oauth2/code/{registrationId}")
            .authorizationUri("https://keycloak.test/auth")
            .tokenUri("https://keycloak.test/token")
            .build()
        val token = OAuth2AccessToken(
            OAuth2AccessToken.TokenType.BEARER,
            "access-token",
            Instant.now(),
            Instant.now().plusSeconds(300),
        )
        Mockito.`when`(clients.authorize(Mockito.any()))
            .thenReturn(Mono.just(OAuth2AuthorizedClient(registration, "rui", token)))
        Mockito.`when`(app.internalMe("access-token"))
            .thenReturn(Mono.just(InternalMe(emptyList(), emptyList(), tenants.toList())))
    }

    private val assistantSuffixes = listOf("/messages", "/messages/stream", "/policy-draft", "/ai-suggestions", "/continue", "/continue/stream")

    private fun exchange(
        path: String = "/api/me",
        principal: Any = UsernamePasswordAuthenticationToken("rui", null, emptyList()),
        tenant: String? = null,
    ) = MockServerWebExchange.builder(
        // The assistant routes only exist as a POST; every other test path is a plain GET.
        MockServerHttpRequest.method(
            if (path.startsWith("/api/ai/assistant/") || assistantSuffixes.any(path::endsWith)) HttpMethod.POST else HttpMethod.GET,
            URI.create(path),
        ).apply { tenant?.let { header("X-Alinha-Tenant", it) } }.build(),
    )
        .principal(principal as org.springframework.security.core.Authentication)
        .build()

    /** The tenant bucket was not counted: no tenant means the per-user bucket is the only guard. */
    private fun verifyNoTenantBucket() {
        verify(redis, never()).execute(
            Mockito.any<RedisScript<Long>>(),
            Mockito.argThat<List<String>> { keys -> keys.any { it.startsWith("alinha:bff:rate:ai-tenant:") } },
            Mockito.anyList<Any>(),
        )
    }

    /** What the script answers: 0 under the limit, otherwise the milliseconds left in the window. */
    private fun redisAnswers(waitMillis: Long) {
        Mockito.`when`(
            redis.execute(
                Mockito.any<RedisScript<Long>>(),
                Mockito.anyList<String>(),
                Mockito.anyList<Any>(),
            ),
        ).thenReturn(Flux.just(waitMillis))
        Mockito.`when`(chain.filter(Mockito.any())).thenReturn(Mono.empty())
    }

    @Test
    fun `allows a request under the limit`() {
        redisAnswers(0)
        val exchange = exchange()

        StepVerifier.create(filter.filter(exchange, chain)).verifyComplete()

        verify(chain).filter(exchange)
    }

    @Test
    fun `answers 429 with the time left in the window and does not call the application`() {
        redisAnswers(12_300)
        val exchange = exchange()

        StepVerifier.create(filter.filter(exchange, chain)).verifyComplete()

        assertThat(exchange.response.statusCode).isEqualTo(HttpStatus.TOO_MANY_REQUESTS)
        assertThat(exchange.response.headers.getFirst("Retry-After")).isEqualTo("13")
        verify(chain, never()).filter(Mockito.any())
    }

    @Test
    fun `the 429 is TOO_MANY_REQUESTS problem details`() {
        redisAnswers(12_300)
        val exchange = exchange()

        StepVerifier.create(filter.filter(exchange, chain)).verifyComplete()

        assertThat(exchange.response.headers.contentType).isEqualTo(MediaType.APPLICATION_PROBLEM_JSON)
        val body: Map<String, Any?> = JsonMapper.builder().build().readValue(exchange.response.bodyAsString.block()!!)
        assertThat(body).containsEntry("type", "about:blank")
            .containsEntry("title", "Too Many Requests")
            .containsEntry("status", 429)
            .containsEntry("code", "TOO_MANY_REQUESTS")
            .containsEntry("detail", "Fez muitos pedidos seguidos. Aguarde um pouco e tente de novo.")
    }

    /** Rounding down would send 0 and the client would retry in a tight loop. */
    @Test
    fun `less than a second left is Retry-After 1`() {
        redisAnswers(300)
        val exchange = exchange()

        StepVerifier.create(filter.filter(exchange, chain)).verifyComplete()

        assertThat(exchange.response.headers.getFirst("Retry-After")).isEqualTo("1")
    }

    @Test
    fun `ignores paths outside the API`() {
        redisAnswers(1_000)
        val exchange = exchange("/actuator/health")

        StepVerifier.create(filter.filter(exchange, chain)).verifyComplete()

        verify(chain).filter(exchange)
        verify(redis, never()).execute(Mockito.any<RedisScript<Long>>(), Mockito.anyList<String>(), Mockito.anyList<Any>())
    }

    @Test
    fun `keys an OIDC user by sub, not the mutable preferred_username`() {
        redisAnswers(0)
        val oidc = mock(OidcUser::class.java)
        Mockito.`when`(oidc.subject).thenReturn("stable-sub")
        val auth = UsernamePasswordAuthenticationToken(oidc, null, emptyList())
        val exchange = exchange(principal = auth)

        StepVerifier.create(filter.filter(exchange, chain)).verifyComplete()

        verify(redis).execute(
            Mockito.any<RedisScript<Long>>(),
            Mockito.eq(listOf("alinha:bff:rate:user:stable-sub")),
            Mockito.anyList<Any>(),
        )
    }

    @Test
    fun `a call without a principal is not counted here`() {
        redisAnswers(1_000)
        val exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/api/me").build())

        StepVerifier.create(filter.filter(exchange, chain)).verifyComplete()

        verify(chain).filter(exchange)
        verify(redis, never()).execute(Mockito.any<RedisScript<Long>>(), Mockito.anyList<String>(), Mockito.anyList<Any>())
    }

    @Test
    fun `fails open when Redis is unavailable`() {
        Mockito.`when`(
            redis.execute(
                Mockito.any<RedisScript<Long>>(),
                Mockito.anyList<String>(),
                Mockito.anyList<Any>(),
            ),
        ).thenReturn(Flux.error(RuntimeException("Redis down")))
        Mockito.`when`(chain.filter(Mockito.any())).thenReturn(Mono.empty())
        val exchange = exchange()

        StepVerifier.create(filter.filter(exchange, chain)).verifyComplete()

        verify(chain).filter(exchange)
    }

    @Test
    fun `the typing indicator is not an AI turn and stays out of the assistant buckets (ADR 0026)`() {
        redisAnswers(0)
        signedInAs("org-1")
        val oidc = mock(OidcUser::class.java)
        Mockito.`when`(oidc.subject).thenReturn("stable-sub")
        val exchange = MockServerWebExchange.builder(
            MockServerHttpRequest.post("/api/assistant/conversations/3f1c0e1a-0000-4000-8000-000000000001/typing").build(),
        ).principal(UsernamePasswordAuthenticationToken(oidc, null, emptyList())).build()

        StepVerifier.create(filter.filter(exchange, chain)).verifyComplete()

        verify(redis, never()).execute(
            Mockito.any<RedisScript<Long>>(),
            Mockito.eq(listOf("alinha:bff:rate:ai-user:stable-sub")),
            Mockito.anyList<Any>(),
        )
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "/api/ai/assistant/ask",
            "/api/assistant/conversations/3f1c0e1a-0000-4000-8000-000000000001/messages",
            "/api/assistant/conversations/3f1c0e1a-0000-4000-8000-000000000001/messages/stream",
            "/api/assistant/conversations/3f1c0e1a-0000-4000-8000-000000000001/policy-draft",
            "/api/assessment/assessments/3f1c0e1a-0000-4000-8000-000000000001/ai-suggestions",
            "/api/assistant/conversations/3f1c0e1a-0000-4000-8000-000000000001/actions/3f1c0e1a-0000-4000-8000-000000000002/continue",
            "/api/assistant/conversations/3f1c0e1a-0000-4000-8000-000000000001/actions/3f1c0e1a-0000-4000-8000-000000000002/continue/stream",
        ],
    )
    fun `an assistant route counts against its own, tighter per-user bucket`(path: String) {
        redisAnswers(0)
        signedInAs("org-1")
        val oidc = mock(OidcUser::class.java)
        Mockito.`when`(oidc.subject).thenReturn("stable-sub")
        val exchange = exchange(
            path = path,
            principal = UsernamePasswordAuthenticationToken(oidc, null, emptyList()),
        )

        StepVerifier.create(filter.filter(exchange, chain)).verifyComplete()

        verify(redis).execute(
            Mockito.any<RedisScript<Long>>(),
            Mockito.eq(listOf("alinha:bff:rate:ai-user:stable-sub")),
            Mockito.anyList<Any>(),
        )
    }

    /** The quota is per client organization: one user under their own limit can still meet a busy tenant. */
    @Test
    fun `an assistant call over the tenant quota is a 429 with the time left`() {
        Mockito.`when`(
            redis.execute(
                Mockito.any<RedisScript<Long>>(),
                Mockito.eq(listOf("alinha:bff:rate:ai-user:stable-sub")),
                Mockito.anyList<Any>(),
            ),
        ).thenReturn(Flux.just(0L))
        Mockito.`when`(
            redis.execute(
                Mockito.any<RedisScript<Long>>(),
                Mockito.eq(listOf("alinha:bff:rate:ai-tenant:org-1")),
                Mockito.anyList<Any>(),
            ),
        ).thenReturn(Flux.just(5_000L))
        Mockito.`when`(chain.filter(Mockito.any())).thenReturn(Mono.empty())
        signedInAs("org-1")
        val oidc = mock(OidcUser::class.java)
        Mockito.`when`(oidc.subject).thenReturn("stable-sub")
        val exchange = exchange(
            path = "/api/ai/assistant/ask",
            principal = UsernamePasswordAuthenticationToken(oidc, null, emptyList()),
            tenant = "org-1",
        )

        StepVerifier.create(filter.filter(exchange, chain)).verifyComplete()

        assertThat(exchange.response.statusCode).isEqualTo(HttpStatus.TOO_MANY_REQUESTS)
        assertThat(exchange.response.headers.getFirst("Retry-After")).isEqualTo("5")
        verify(chain, never()).filter(Mockito.any())
    }

    @Test
    fun `without a tenant header the token's only tenant is the bucket`() {
        redisAnswers(0)
        signedInAs("org-2")
        val oidc = mock(OidcUser::class.java)
        Mockito.`when`(oidc.subject).thenReturn("stable-sub")
        val exchange = exchange(
            path = "/api/ai/assistant/ask",
            principal = UsernamePasswordAuthenticationToken(oidc, null, emptyList()),
        )

        StepVerifier.create(filter.filter(exchange, chain)).verifyComplete()

        verify(redis).execute(
            Mockito.any<RedisScript<Long>>(),
            Mockito.eq(listOf("alinha:bff:rate:ai-tenant:org-2")),
            Mockito.anyList<Any>(),
        )
    }

    /** The app answers a header the token does not hold with 403, so it must not spend an organization's quota. */
    @Test
    fun `a tenant header the token does not list spends no tenant bucket`() {
        redisAnswers(0)
        signedInAs("org-2")
        val oidc = mock(OidcUser::class.java)
        Mockito.`when`(oidc.subject).thenReturn("stable-sub")
        val exchange = exchange(
            path = "/api/ai/assistant/ask",
            principal = UsernamePasswordAuthenticationToken(oidc, null, emptyList()),
            tenant = "someone-else",
        )

        StepVerifier.create(filter.filter(exchange, chain)).verifyComplete()

        verifyNoTenantBucket()
        verify(chain).filter(exchange)
    }

    /** A multi-tenant consultant without the header gets a 400 from the app, so no organization pays for the call. */
    @Test
    fun `several tenants and no header spend no tenant bucket`() {
        redisAnswers(0)
        signedInAs("org-1", "org-2")
        val oidc = mock(OidcUser::class.java)
        Mockito.`when`(oidc.subject).thenReturn("stable-sub")
        val exchange = exchange(
            path = "/api/ai/assistant/ask",
            principal = UsernamePasswordAuthenticationToken(oidc, null, emptyList()),
        )

        StepVerifier.create(filter.filter(exchange, chain)).verifyComplete()

        verifyNoTenantBucket()
        verify(chain).filter(exchange)
    }

    @Test
    fun `a blank tenant header falls back to the token's tenant`() {
        redisAnswers(0)
        signedInAs("org-2")
        val oidc = mock(OidcUser::class.java)
        Mockito.`when`(oidc.subject).thenReturn("stable-sub")
        val exchange = exchange(
            path = "/api/ai/assistant/ask",
            principal = UsernamePasswordAuthenticationToken(oidc, null, emptyList()),
            tenant = "",
        )

        StepVerifier.create(filter.filter(exchange, chain)).verifyComplete()

        verify(redis).execute(
            Mockito.any<RedisScript<Long>>(),
            Mockito.eq(listOf("alinha:bff:rate:ai-tenant:org-2")),
            Mockito.anyList<Any>(),
        )
    }

    /** The app parses the header as a `UUID.fromString(raw.trim())`, so case and padding are not a different org. */
    @Test
    fun `a tenant header differing only in case or padding is the same tenant`() {
        redisAnswers(0)
        signedInAs("org-1", "org-2")
        val oidc = mock(OidcUser::class.java)
        Mockito.`when`(oidc.subject).thenReturn("stable-sub")
        val exchange = exchange(
            path = "/api/ai/assistant/ask",
            principal = UsernamePasswordAuthenticationToken(oidc, null, emptyList()),
            tenant = " ORG-2 ",
        )

        StepVerifier.create(filter.filter(exchange, chain)).verifyComplete()

        verify(redis).execute(
            Mockito.any<RedisScript<Long>>(),
            Mockito.eq(listOf("alinha:bff:rate:ai-tenant:org-2")),
            Mockito.anyList<Any>(),
        )
    }

    /** Production ids are UUIDs: `UUID.fromString` accepts a group without its leading zero, a string compare does not. */
    @Test
    fun `a tenant header is the same tenant in another UUID spelling`() {
        redisAnswers(0)
        signedInAs("0f2b8c1e-1b2a-4c3d-8e9f-0a1b2c3d4e5f")
        val oidc = mock(OidcUser::class.java)
        Mockito.`when`(oidc.subject).thenReturn("stable-sub")
        val exchange = exchange(
            path = "/api/ai/assistant/ask",
            principal = UsernamePasswordAuthenticationToken(oidc, null, emptyList()),
            tenant = " f2b8c1e-1b2a-4c3d-8e9f-0a1b2c3d4e5f ",
        )

        StepVerifier.create(filter.filter(exchange, chain)).verifyComplete()

        verify(redis).execute(
            Mockito.any<RedisScript<Long>>(),
            Mockito.eq(listOf("alinha:bff:rate:ai-tenant:0f2b8c1e-1b2a-4c3d-8e9f-0a1b2c3d4e5f")),
            Mockito.anyList<Any>(),
        )
    }

    @Test
    fun `a tenant header listed among several is the bucket, not the first one`() {
        redisAnswers(0)
        signedInAs("org-1", "org-2")
        val oidc = mock(OidcUser::class.java)
        Mockito.`when`(oidc.subject).thenReturn("stable-sub")
        val exchange = exchange(
            path = "/api/ai/assistant/ask",
            principal = UsernamePasswordAuthenticationToken(oidc, null, emptyList()),
            tenant = "org-2",
        )

        StepVerifier.create(filter.filter(exchange, chain)).verifyComplete()

        verify(redis).execute(
            Mockito.any<RedisScript<Long>>(),
            Mockito.eq(listOf("alinha:bff:rate:ai-tenant:org-2")),
            Mockito.anyList<Any>(),
        )
    }

    /** A user already over their own limit does not spend the organization's quota, and never reaches /internal/me. */
    @Test
    fun `a user over their own limit never touches the tenant bucket`() {
        Mockito.`when`(
            redis.execute(
                Mockito.any<RedisScript<Long>>(),
                Mockito.eq(listOf("alinha:bff:rate:ai-user:stable-sub")),
                Mockito.anyList<Any>(),
            ),
        ).thenReturn(Flux.just(5_000L))
        Mockito.`when`(chain.filter(Mockito.any())).thenReturn(Mono.empty())
        signedInAs("org-1")
        val oidc = mock(OidcUser::class.java)
        Mockito.`when`(oidc.subject).thenReturn("stable-sub")
        val exchange = exchange(
            path = "/api/ai/assistant/ask",
            principal = UsernamePasswordAuthenticationToken(oidc, null, emptyList()),
            tenant = "org-1",
        )

        StepVerifier.create(filter.filter(exchange, chain)).verifyComplete()

        assertThat(exchange.response.statusCode).isEqualTo(HttpStatus.TOO_MANY_REQUESTS)
        verify(redis, never()).execute(
            Mockito.any<RedisScript<Long>>(),
            Mockito.eq(listOf("alinha:bff:rate:ai-tenant:org-1")),
            Mockito.anyList<Any>(),
        )
        verify(app, never()).internalMe(Mockito.anyString())
        verify(chain, never()).filter(Mockito.any())
    }

    /** The assistant path replaces the shared bucket, it does not stack on it: the user is counted once, at 10/min. */
    @Test
    fun `the assistant path does not spend the shared bucket`() {
        redisAnswers(0)
        signedInAs("org-1")
        val oidc = mock(OidcUser::class.java)
        Mockito.`when`(oidc.subject).thenReturn("stable-sub")
        val exchange = exchange(
            path = "/api/ai/assistant/ask",
            principal = UsernamePasswordAuthenticationToken(oidc, null, emptyList()),
        )

        StepVerifier.create(filter.filter(exchange, chain)).verifyComplete()

        verify(redis, never()).execute(
            Mockito.any<RedisScript<Long>>(),
            Mockito.eq(listOf("alinha:bff:rate:user:stable-sub")),
            Mockito.anyList<Any>(),
        )
    }

    /** The identity provider failing to renew the token is a lookup failure like any other: the per-user bucket. */
    @Test
    fun `a failed token renewal runs on the per-user bucket`() {
        redisAnswers(0)
        Mockito.`when`(clients.authorize(Mockito.any()))
            .thenReturn(Mono.error(RuntimeException("keycloak down")))
        val oidc = mock(OidcUser::class.java)
        Mockito.`when`(oidc.subject).thenReturn("stable-sub")
        val exchange = exchange(
            path = "/api/ai/assistant/ask",
            principal = UsernamePasswordAuthenticationToken(oidc, null, emptyList()),
        )

        StepVerifier.create(filter.filter(exchange, chain)).verifyComplete()

        verifyNoTenantBucket()
        verify(chain).filter(exchange)
    }

    /**
     * A refused refresh token is not a lookup outage: the authorized client is already gone, so falling back would let
     * every later call try the dead session again. It propagates, and the token-relay filter ends the session with a 401.
     */
    @Test
    fun `a refused refresh token ends with 401 instead of running on the per-user bucket`() {
        redisAnswers(0)
        Mockito.`when`(clients.authorize(Mockito.any())).thenReturn(
            Mono.error(OAuth2AuthorizationException(OAuth2Error(OAuth2ErrorCodes.INVALID_GRANT))),
        )
        val oidc = mock(OidcUser::class.java)
        Mockito.`when`(oidc.subject).thenReturn("stable-sub")
        val exchange = exchange(
            path = "/api/ai/assistant/ask",
            principal = UsernamePasswordAuthenticationToken(oidc, null, emptyList()),
        )

        StepVerifier.create(filter.filter(exchange, chain)).verifyComplete()

        assertThat(exchange.response.statusCode).isEqualTo(HttpStatus.UNAUTHORIZED)
        verifyNoTenantBucket()
        verify(chain, never()).filter(exchange)
    }

    /** Only the POST costs an LLM call: a GET on the same path must not spend the assistant buckets. */
    @Test
    fun `a GET on the assistant path keeps the shared bucket`() {
        redisAnswers(0)
        signedInAs("org-1")
        val oidc = mock(OidcUser::class.java)
        Mockito.`when`(oidc.subject).thenReturn("stable-sub")
        val exchange = MockServerWebExchange.builder(
            MockServerHttpRequest.get("/api/ai/assistant/ask").build(),
        )
            .principal(UsernamePasswordAuthenticationToken(oidc, null, emptyList()))
            .build()

        StepVerifier.create(filter.filter(exchange, chain)).verifyComplete()

        verify(redis).execute(
            Mockito.any<RedisScript<Long>>(),
            Mockito.eq(listOf("alinha:bff:rate:user:stable-sub")),
            Mockito.anyList<Any>(),
        )
        verify(redis, never()).execute(
            Mockito.any<RedisScript<Long>>(),
            Mockito.eq(listOf("alinha:bff:rate:ai-user:stable-sub")),
            Mockito.anyList<Any>(),
        )
    }

    /** The route matches decoded segments and ignores `;params`, so the assistant buckets must too. */
    @Test
    fun `an encoded or parameterised assistant path still matches the assistant route`() {
        for (uri in listOf(URI.create("/api/ai/assistant/%61sk"), URI.create("/api/ai/assistant/ask;x=1"))) {
            // Each variant is checked on its own: the invocations of the previous one must not satisfy this one.
            Mockito.clearInvocations(redis, chain)
            redisAnswers(0)
            signedInAs("org-1")
            val oidc = mock(OidcUser::class.java)
            Mockito.`when`(oidc.subject).thenReturn("stable-sub")
            // Built from a URI: the String overload of MockServerHttpRequest re-encodes `%`, hiding the case.
            val exchange = MockServerWebExchange.builder(MockServerHttpRequest.method(HttpMethod.POST, uri).build())
                .principal(UsernamePasswordAuthenticationToken(oidc, null, emptyList()))
                .build()

            StepVerifier.create(filter.filter(exchange, chain)).verifyComplete()

            verify(redis).execute(
                Mockito.any<RedisScript<Long>>(),
                Mockito.eq(listOf("alinha:bff:rate:ai-user:stable-sub")),
                Mockito.anyList<Any>(),
            )
            verify(redis, never()).execute(
                Mockito.any<RedisScript<Long>>(),
                Mockito.eq(listOf("alinha:bff:rate:user:stable-sub")),
                Mockito.anyList<Any>(),
            )
        }
    }

    /** The timeout is what keeps a hung identity provider or app from holding the request: it falls back too. */
    @Test
    fun `a hung tenant lookup times out and runs on the per-user bucket`() {
        redisAnswers(0)
        signedInAs("org-1")
        Mockito.`when`(app.internalMe("access-token")).thenReturn(Mono.never())
        val oidc = mock(OidcUser::class.java)
        Mockito.`when`(oidc.subject).thenReturn("stable-sub")
        val exchange = exchange(
            path = "/api/ai/assistant/ask",
            principal = UsernamePasswordAuthenticationToken(oidc, null, emptyList()),
        )

        StepVerifier.withVirtualTime { filter.filter(exchange, chain) }
            .thenAwait(props.appTimeout.plusSeconds(1))
            .verifyComplete()

        verifyNoTenantBucket()
        verify(chain).filter(exchange)
    }

    /** The failure is logged once, and its recovery once: a per-call WARN would flood the log during an outage. */
    @Test
    fun `a tenant lookup outage logs once and its recovery once`(output: CapturedOutput) {
        redisAnswers(0)
        Mockito.`when`(clients.authorize(Mockito.any()))
            .thenReturn(Mono.error(RuntimeException("keycloak down")))
        val oidc = mock(OidcUser::class.java)
        Mockito.`when`(oidc.subject).thenReturn("stable-sub")
        val exchange = exchange(
            path = "/api/ai/assistant/ask",
            principal = UsernamePasswordAuthenticationToken(oidc, null, emptyList()),
        )

        repeat(2) { StepVerifier.create(filter.filter(exchange, chain)).verifyComplete() }
        signedInAs("org-1")
        StepVerifier.create(filter.filter(exchange, chain)).verifyComplete()

        assertThat(output).containsOnlyOnce("Cannot resolve the assistant quota tenant")
        assertThat(output).containsOnlyOnce("Assistant tenant lookup available again")
    }

    /**
     * Fail open: a call whose tenant cannot be resolved still runs, on the per-user bucket alone. The aggregate quota
     * cannot lock a whole organization out of the assistant while `/internal/me` is down.
     */
    @Test
    fun `a call with no tenant runs on the per-user bucket`() {
        redisAnswers(0)
        signedInAs()
        val oidc = mock(OidcUser::class.java)
        Mockito.`when`(oidc.subject).thenReturn("stable-sub")
        val exchange = exchange(
            path = "/api/ai/assistant/ask",
            principal = UsernamePasswordAuthenticationToken(oidc, null, emptyList()),
        )

        StepVerifier.create(filter.filter(exchange, chain)).verifyComplete()

        verifyNoTenantBucket()
        verify(chain).filter(exchange)
    }

    @Test
    fun `a session without an access token runs on the per-user bucket`() {
        redisAnswers(0)
        val oidc = mock(OidcUser::class.java)
        Mockito.`when`(oidc.subject).thenReturn("stable-sub")
        val exchange = exchange(
            path = "/api/ai/assistant/ask",
            principal = UsernamePasswordAuthenticationToken(oidc, null, emptyList()),
        )

        StepVerifier.create(filter.filter(exchange, chain)).verifyComplete()

        verifyNoTenantBucket()
        verify(chain).filter(exchange)
    }

    @Test
    fun `the application failing to say the tenant runs on the per-user bucket`() {
        redisAnswers(0)
        signedInAs("org-1")
        Mockito.`when`(app.internalMe("access-token")).thenReturn(Mono.error(RuntimeException("app down")))
        val oidc = mock(OidcUser::class.java)
        Mockito.`when`(oidc.subject).thenReturn("stable-sub")
        val exchange = exchange(
            path = "/api/ai/assistant/ask",
            principal = UsernamePasswordAuthenticationToken(oidc, null, emptyList()),
        )

        StepVerifier.create(filter.filter(exchange, chain)).verifyComplete()

        verifyNoTenantBucket()
        verify(chain).filter(exchange)
    }

    @Test
    fun `fails open when Redis fails on the tenant bucket`() {
        Mockito.`when`(
            redis.execute(
                Mockito.any<RedisScript<Long>>(),
                Mockito.eq(listOf("alinha:bff:rate:ai-user:stable-sub")),
                Mockito.anyList<Any>(),
            ),
        ).thenReturn(Flux.just(0L))
        Mockito.`when`(
            redis.execute(
                Mockito.any<RedisScript<Long>>(),
                Mockito.eq(listOf("alinha:bff:rate:ai-tenant:org-1")),
                Mockito.anyList<Any>(),
            ),
        ).thenReturn(Flux.error(RuntimeException("Redis down")))
        Mockito.`when`(chain.filter(Mockito.any())).thenReturn(Mono.empty())
        signedInAs("org-1")
        val oidc = mock(OidcUser::class.java)
        Mockito.`when`(oidc.subject).thenReturn("stable-sub")
        val exchange = exchange(
            path = "/api/ai/assistant/ask",
            principal = UsernamePasswordAuthenticationToken(oidc, null, emptyList()),
        )

        StepVerifier.create(filter.filter(exchange, chain)).verifyComplete()

        verify(chain).filter(exchange)
    }

    @Test
    fun `another API path keeps the plain per-user bucket`() {
        redisAnswers(0)
        val oidc = mock(OidcUser::class.java)
        Mockito.`when`(oidc.subject).thenReturn("stable-sub")
        val exchange = exchange(principal = UsernamePasswordAuthenticationToken(oidc, null, emptyList()))

        StepVerifier.create(filter.filter(exchange, chain)).verifyComplete()

        verify(redis).execute(
            Mockito.any<RedisScript<Long>>(),
            Mockito.eq(listOf("alinha:bff:rate:user:stable-sub")),
            Mockito.anyList<Any>(),
        )
    }
}

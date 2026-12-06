package pt.alinha.bff.config

import org.slf4j.LoggerFactory
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.security.config.annotation.web.reactive.EnableWebFluxSecurity
import org.springframework.security.config.web.server.ServerHttpSecurity
import org.springframework.security.oauth2.client.ReactiveOAuth2AuthorizedClientManager
import org.springframework.security.oauth2.client.ReactiveOAuth2AuthorizedClientProviderBuilder
import org.springframework.security.oauth2.client.oidc.server.session.ReactiveOidcSessionRegistry
import org.springframework.security.oauth2.client.registration.ClientRegistration
import org.springframework.security.oauth2.client.registration.ReactiveClientRegistrationRepository
import org.springframework.security.oauth2.client.endpoint.OAuth2RefreshTokenGrantRequest
import org.springframework.security.oauth2.client.endpoint.ReactiveOAuth2AccessTokenResponseClient
import org.springframework.security.oauth2.client.endpoint.WebClientReactiveRefreshTokenTokenResponseClient
import org.springframework.security.oauth2.client.web.DefaultReactiveOAuth2AuthorizedClientManager
import org.springframework.security.oauth2.client.web.server.ServerOAuth2AuthorizedClientRepository
import org.springframework.security.oauth2.client.web.server.WebSessionServerOAuth2AuthorizedClientRepository
import org.springframework.security.oauth2.core.OAuth2AuthenticationException
import org.springframework.security.oauth2.core.OAuth2AuthorizationException
import org.springframework.security.web.server.SecurityWebFilterChain
import org.springframework.security.web.server.authentication.RedirectServerAuthenticationFailureHandler
import org.springframework.security.web.server.authentication.RedirectServerAuthenticationSuccessHandler
import org.springframework.security.web.server.authentication.ServerAuthenticationFailureHandler
import org.springframework.security.web.server.authentication.logout.DelegatingServerLogoutHandler
import org.springframework.security.web.server.authentication.logout.SecurityContextServerLogoutHandler
import org.springframework.security.web.server.authentication.logout.WebSessionServerLogoutHandler
import org.springframework.security.web.server.authentication.logout.ServerLogoutSuccessHandler
import org.springframework.security.web.server.csrf.CsrfToken
import org.springframework.security.web.server.csrf.ServerCsrfTokenRequestAttributeHandler
import org.springframework.security.web.server.util.matcher.ServerWebExchangeMatchers
import org.springframework.session.ReactiveSessionRepository
import org.springframework.web.server.ServerWebExchange
import org.springframework.web.server.WebFilter
import org.springframework.web.server.WebFilterChain
import org.springframework.web.util.UriComponentsBuilder
import pt.alinha.bff.BffProperties
import pt.alinha.bff.auth.SessionRevokingLogoutHandler
import pt.alinha.bff.auth.SignUpAuthorizationRequestResolver
import pt.alinha.bff.auth.endSession
import pt.alinha.bff.auth.isRejectedRefreshToken
import pt.alinha.bff.problem.BffProblem
import pt.alinha.bff.problem.writeProblem
import reactor.core.publisher.Mono
import java.net.URI
import java.security.Principal

@Configuration
@EnableWebFluxSecurity
class SecurityConfig(private val props: BffProperties) {

    private val log = LoggerFactory.getLogger(javaClass)

    @Bean
    fun securityWebFilterChain(
        http: ServerHttpSecurity,
        registrations: ReactiveClientRegistrationRepository,
        oidcSessions: ReactiveOidcSessionRegistry,
        sessions: ReactiveSessionRepository<*>,
    ): SecurityWebFilterChain =
        http
            .csrf {
                // Bound to the session (#222); the shell echoes the raw cookie value in X-XSRF-TOKEN, so skip the
                // default Xor masking.
                it.csrfTokenRepository(SessionCsrfTokenRepository())
                it.csrfTokenRequestHandler(ServerCsrfTokenRequestAttributeHandler())
                // Spring answers a text/plain "Access Denied"; the shell needs the code to ask for a reload.
                it.accessDeniedHandler { exchange, _ -> exchange.writeProblem(BffProblem.CSRF_INVALID) }
            }
            .authorizeExchange {
                it.pathMatchers("/oauth2/**", "/login/**", "/error", "/actuator/health/**").permitAll()
                it.pathMatchers("/api/**", "/auth/**").authenticated()
                it.anyExchange().authenticated()
            }
            .exceptionHandling {
                it.authenticationEntryPoint { exchange, _ -> unauthorizedOrLogin(exchange) }
                it.accessDeniedHandler { exchange, _ -> exchange.writeProblem(BffProblem.FORBIDDEN) }
            }
            .oauth2Login {
                // `?signup` opens Keycloak's registration page (ADR 0007: an invitee has a link, not an account).
                it.authorizationRequestResolver(SignUpAuthorizationRequestResolver(registrations))
                it.authenticationSuccessHandler(RedirectServerAuthenticationSuccessHandler(props.afterLoginUri))
                it.authenticationFailureHandler(loginFailureHandler())
                // Links each login to its Keycloak session (`sid`), for the back-channel logout below.
                it.oidcSessionRegistry(oidcSessions)
            }
            // Back-channel logout (#218): Keycloak posts a logout token to /logout/connect/back-channel/keycloak when
            // its session ends (member removed, account disabled, admin logout); the BFF session ends at once.
            .oidcLogout {
                it.clientRegistrationRepository(withIssuer(registrations))
                it.oidcSessionRegistry(oidcSessions)
                it.backChannel { backChannel ->
                    backChannel.logoutHandler(SessionRevokingLogoutHandler(oidcSessions, sessions))
                }
            }
            .logout {
                // POST, not GET: a link must not be able to end someone's session (CSRF).
                it.requiresLogout(ServerWebExchangeMatchers.pathMatchers(HttpMethod.POST, "/auth/logout"))
                // Also delete the Redis session (and the tokens in it). `csrf {}` still adds its own handler at build time.
                it.logoutHandler(
                    DelegatingServerLogoutHandler(SecurityContextServerLogoutHandler(), WebSessionServerLogoutHandler()),
                )
                it.logoutSuccessHandler(keycloakLogoutSuccessHandler(registrations))
            }
            .build()

    /**
     * Back-channel logout checks the token's `iss` against the registration's issuer, which application.yml leaves
     * unset (see [BffProperties.issuerUri]).
     */
    private fun withIssuer(registrations: ReactiveClientRegistrationRepository) =
        ReactiveClientRegistrationRepository { id ->
            registrations.findByRegistrationId(id).map {
                ClientRegistration.withClientRegistration(it).issuerUri(props.issuerUri).build()
            }
        }

    /** The tokens live in the WebSession (Redis), not in this instance's memory: Boot's default keeps them in memory. */
    @Bean
    fun authorizedClientRepository(): ServerOAuth2AuthorizedClientRepository =
        WebSessionServerOAuth2AuthorizedClientRepository()

    /** The token relay refreshes an expired access token with the stored refresh token. */
    @Bean
    fun authorizedClientManager(
        registrations: ReactiveClientRegistrationRepository,
        clients: ServerOAuth2AuthorizedClientRepository,
    ): ReactiveOAuth2AuthorizedClientManager {
        val provider = ReactiveOAuth2AuthorizedClientProviderBuilder.builder()
            .authorizationCode()
            .refreshToken()
            .build()
        return DefaultReactiveOAuth2AuthorizedClientManager(registrations, clients).apply {
            setAuthorizedClientProvider(provider)
        }
    }

    /** Used by `/auth/refresh` to get a new access token even when the current one is still valid. */
    @Bean
    fun refreshTokenResponseClient(): ReactiveOAuth2AccessTokenResponseClient<OAuth2RefreshTokenGrantRequest> =
        WebClientReactiveRefreshTokenTokenResponseClient()

    /**
     * The shell reads the `XSRF-TOKEN` cookie and sends it back as `X-XSRF-TOKEN` on writes. Getting the token from
     * the request attributes materialises the cookie on the first GET (`/api/me`). Only for a signed-in request: the
     * token lives in the session, and an anonymous call (a health probe) must not start a Redis session.
     */
    @Bean
    @Order(Ordered.LOWEST_PRECEDENCE)
    fun csrfCookieWebFilter(): WebFilter = WebFilter { exchange, chain ->
        val token = exchange.getAttribute<Any>(CsrfToken::class.java.name)
        if (token is Mono<*>) exchange.getPrincipal<Principal>().flatMap { token }.then(chain.filter(exchange))
        else chain.filter(exchange)
    }

    /**
     * TokenRelay lets a failed refresh (`invalid_grant` once the Keycloak SSO session idles out) escape as a 500.
     * Answer 401 instead so the shell sends the user back to the login. A refused refresh token also ends the
     * session, so a removed or disabled account cannot keep retrying it.
     */
    @Bean
    fun tokenRelayFailureWebFilter(): WebFilter = WebFilter { exchange, chain ->
        if (!exchange.request.path.value().startsWith("/api/")) {
            chain.filter(exchange)
        } else {
            chain.filter(exchange).onErrorResume(OAuth2AuthorizationException::class.java) { error ->
                val ended = if (isRejectedRefreshToken(error)) endSession(exchange) else Mono.empty()
                ended.then(Mono.defer { unauthorizedOrLogin(exchange) })
            }
        }
    }

    private fun unauthorizedOrLogin(exchange: ServerWebExchange): Mono<Void> {
        val path = exchange.request.path.value()
        return if (path.startsWith("/api/") || path.startsWith("/auth/")) {
            exchange.writeProblem(BffProblem.UNAUTHENTICATED)
        } else {
            exchange.response.statusCode = HttpStatus.FOUND
            exchange.response.headers.location = URI.create("/oauth2/authorization/${props.registrationId}")
            exchange.response.setComplete()
        }
    }

    /**
     * A failed login goes back to the app, not to Spring's default `/login?error`, a page the BFF does not have (404).
     * It happens after a sign-up: the tab left on "verify your email" follows the Keycloak session once the account
     * is ready in another tab, and comes back with a `state` that tab already used. The app then finds the session
     * the other tab opened, or starts a new login (Keycloak SSO), and stops a loop after a second failure.
     */
    internal fun loginFailureHandler(): ServerAuthenticationFailureHandler {
        val redirect = RedirectServerAuthenticationFailureHandler(props.afterLoginUri)
        return ServerAuthenticationFailureHandler { exchange, exception ->
            val reason = (exception as? OAuth2AuthenticationException)?.error?.errorCode ?: exception.message
            log.warn("OIDC login failed ({}): back to the app", reason)
            redirect.onAuthenticationFailure(exchange, exception)
        }
    }

    /**
     * RP-initiated logout: clear the BFF session, then end the Keycloak SSO session too. It names the client with
     * `client_id`, never `id_token_hint`: this is a browser redirect, and the ID token would end up in the address
     * bar, the history and proxy logs (#218). Without the hint Keycloak asks the person to confirm the logout.
     * Without the client registration there is no client to name, so the browser goes straight to the post logout
     * address instead of getting an empty response. The Keycloak SSO session then stays open, hence the warning.
     */
    internal fun keycloakLogoutSuccessHandler(registrations: ReactiveClientRegistrationRepository) =
        ServerLogoutSuccessHandler { exchange, _ ->
            registrations.findByRegistrationId(props.registrationId)
                .map { endSessionLocation(it.clientId) }
                .switchIfEmpty(Mono.fromSupplier { postLogoutWithoutEndingSso() })
                .flatMap { location ->
                    val response = exchange.exchange.response
                    response.statusCode = HttpStatus.FOUND
                    response.headers.location = location
                    response.setComplete()
                }
        }

    private fun postLogoutWithoutEndingSso(): URI {
        log.warn(
            "Client registration '{}' not found: logged out of the BFF only, the Keycloak SSO session stays open",
            props.registrationId,
        )
        return URI.create(props.postLogoutUri)
    }

    private fun endSessionLocation(clientId: String): URI =
        UriComponentsBuilder.fromUriString(props.endSessionUri)
            .queryParam("client_id", clientId)
            .queryParam("post_logout_redirect_uri", props.postLogoutUri)
            .encode()
            .build()
            .toUri()
}

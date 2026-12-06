package pt.alinha.bff.auth

import org.springframework.security.oauth2.client.registration.ReactiveClientRegistrationRepository
import org.springframework.security.oauth2.client.web.server.DefaultServerOAuth2AuthorizationRequestResolver
import org.springframework.security.oauth2.client.web.server.ServerOAuth2AuthorizationRequestResolver
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest
import org.springframework.web.server.ServerWebExchange
import reactor.core.publisher.Mono

/** `?signup` on the login address: the page needs a new account (ADR 0007), so open the registration page. */
const val SIGN_UP_PARAM = "signup"

/**
 * Spring's resolver, plus OIDC `prompt=create` when the login address has `?signup`: Keycloak then opens its
 * registration page instead of the login page. An invitee has a link but no account yet (ADR 0007); the registration
 * page still links to the login, for someone who has one.
 */
class SignUpAuthorizationRequestResolver(
    registrations: ReactiveClientRegistrationRepository,
) : ServerOAuth2AuthorizationRequestResolver {
    private val delegate = DefaultServerOAuth2AuthorizationRequestResolver(registrations)

    override fun resolve(exchange: ServerWebExchange): Mono<OAuth2AuthorizationRequest> =
        delegate.resolve(exchange).map { forSignUp(exchange, it) }

    override fun resolve(exchange: ServerWebExchange, clientRegistrationId: String): Mono<OAuth2AuthorizationRequest> =
        delegate.resolve(exchange, clientRegistrationId).map { forSignUp(exchange, it) }

    private fun forSignUp(exchange: ServerWebExchange, request: OAuth2AuthorizationRequest): OAuth2AuthorizationRequest {
        if (!exchange.request.queryParams.containsKey(SIGN_UP_PARAM)) return request
        return OAuth2AuthorizationRequest.from(request)
            .additionalParameters { it["prompt"] = "create" }
            // `from` copies the address already built: build it again, so it carries the new parameter (once).
            .authorizationRequestUri { uri -> uri.build() }
            .build()
    }
}

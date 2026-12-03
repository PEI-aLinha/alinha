package pt.alinha.bff.ratelimit

import org.springframework.core.annotation.Order
import org.springframework.security.core.Authentication
import org.springframework.security.oauth2.client.OAuth2AuthorizedClient
import org.springframework.security.oauth2.client.web.server.ServerOAuth2AuthorizedClientRepository
import org.springframework.security.oauth2.core.oidc.user.OidcUser
import org.springframework.stereotype.Component
import org.springframework.web.server.ServerWebExchange
import org.springframework.web.server.WebFilter
import org.springframework.web.server.WebFilterChain
import pt.alinha.bff.BffProperties
import pt.alinha.bff.session.AppClient
import reactor.core.publisher.Mono

/**
 * Per-user limiter for the authenticated API. Runs after Spring Security so the key can use the token subject.
 * Login and OAuth endpoints are covered earlier by [IpRateLimitFilter].
 *
 * The AI assistant route ([ASSISTANT_PATH]) costs one LLM call per request, so it also gets a tighter per-user bucket
 * and a per-tenant one, shared by the whole client organization: a single user or tenant cannot run up the model bill
 * (#279). The tenant is the one the call is for — the `X-Alinha-Tenant` header when the token holds it, the first one
 * when it does not — and it is only counted when the user is still under their own quota.
 */
@Component
@Order(-50)
class RedisRateLimitFilter(
    private val guard: RateLimitGuard,
    private val props: BffProperties,
    private val clients: ServerOAuth2AuthorizedClientRepository,
    private val app: AppClient,
) : WebFilter {

    override fun filter(exchange: ServerWebExchange, chain: WebFilterChain): Mono<Void> {
        val path = exchange.request.path.value()
        if (!props.rateLimit.enabled || !(path.startsWith("/api/") || path.startsWith("/auth/"))) {
            return chain.filter(exchange)
        }
        val assistant = path == ASSISTANT_PATH
        return exchange.getPrincipal<Authentication>()
            // `sub` is stable; the OIDC name is preferred_username, which a person can change.
            .map { auth -> auth to (auth.principal as? OidcUser)?.subject.orEmpty().ifEmpty { auth.name } }
            .flatMap { (auth, subject) ->
                val limit = if (assistant) props.rateLimit.aiUserRequests else props.rateLimit.requests
                val key = "${if (assistant) "ai-user" else "user"}:$subject"
                guard.retryAfterSeconds(key, limit).flatMap { wait ->
                    if (assistant && wait == 0L) tenantQuota(exchange, auth) else Mono.just(wait)
                }
            }
            // Security (order -100) already answered 401 to anonymous calls, so there is nothing to count here.
            .defaultIfEmpty(0L)
            .flatMap { wait -> if (wait == 0L) chain.filter(exchange) else guard.tooManyRequests(exchange, wait) }
    }

    private fun tenantQuota(exchange: ServerWebExchange, auth: Authentication): Mono<Long> =
        tenantOf(exchange, auth).flatMap { guard.retryAfterSeconds("ai-tenant:$it", props.rateLimit.aiTenantRequests) }

    /**
     * The organization the call is for: the `X-Alinha-Tenant` header only when the token's tenants list it, otherwise
     * the token's first one. A client-supplied header must not open a fresh bucket (quota evasion) or make another
     * organization pay. The list comes from `/internal/me`, which validates the access token: the realm keeps
     * `tenants` and `tenant_id` out of the ID token on purpose (`check-dev-env.mjs`), so the [OidcUser] has neither.
     * `none` is one shared bucket, so a call with no resolvable tenant still pays the quota.
     */
    private fun tenantOf(exchange: ServerWebExchange, auth: Authentication): Mono<String> {
        val header = exchange.request.headers.getFirst(TENANT_HEADER)?.takeIf { it.isNotBlank() }
        return clients.loadAuthorizedClient<OAuth2AuthorizedClient>(props.registrationId, auth, exchange)
            .flatMap { app.internalMe(it.accessToken.tokenValue) }
            .map { me -> header?.takeIf { it in me.tenants } ?: me.tenants.firstOrNull() ?: NO_TENANT }
            .defaultIfEmpty(NO_TENANT)
            .onErrorResume { Mono.just(NO_TENANT) }
    }

    private companion object {
        const val ASSISTANT_PATH = "/api/ai/assistant/ask"
        const val TENANT_HEADER = "X-Alinha-Tenant"
        const val NO_TENANT = "none"
    }
}

package pt.alinha.bff.ratelimit

import org.springframework.core.annotation.Order
import org.springframework.security.core.Authentication
import org.springframework.security.oauth2.core.oidc.user.OidcUser
import org.springframework.stereotype.Component
import org.springframework.web.server.ServerWebExchange
import org.springframework.web.server.WebFilter
import org.springframework.web.server.WebFilterChain
import pt.alinha.bff.BffProperties
import reactor.core.publisher.Mono

/**
 * Per-user limiter for the authenticated API. Runs after Spring Security so the key can use the token subject.
 * Login and OAuth endpoints are covered earlier by [IpRateLimitFilter].
 *
 * The AI assistant route ([ASSISTANT_PATH]) costs one LLM call per request, so it also gets a tighter per-user bucket
 * and a per-tenant one, shared by the whole client organization: a single user or tenant cannot run up the model bill
 * (#279). The tenant is the one the call is for — the `X-Alinha-Tenant` header the shell sends, or the token's first
 * `tenants` claim — and it is only counted when the user is still under their own quota.
 */
@Component
@Order(-50)
class RedisRateLimitFilter(
    private val guard: RateLimitGuard,
    private val props: BffProperties,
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
                    val tenant = if (assistant && wait == 0L) tenantOf(exchange, auth) else null
                    if (tenant == null) {
                        Mono.just(wait)
                    } else {
                        guard.retryAfterSeconds("ai-tenant:$tenant", props.rateLimit.aiTenantRequests)
                    }
                }
            }
            // Security (order -100) already answered 401 to anonymous calls, so there is nothing to count here.
            .defaultIfEmpty(0L)
            .flatMap { wait -> if (wait == 0L) chain.filter(exchange) else guard.tooManyRequests(exchange, wait) }
    }

    /**
     * The organization the call is for, or null when the token carries none (a client user without a chosen tenant).
     * Only a tenant the token already lists is used: a client-supplied value must never create a fresh bucket (which
     * would evade the tenant quota) or make another organization's bucket pay for this call.
     */
    private fun tenantOf(exchange: ServerWebExchange, auth: Authentication): String? {
        val tenants = (auth.principal as? OidcUser)?.getClaimAsStringList(TENANTS_CLAIM).orEmpty()
        val header = exchange.request.headers.getFirst(TENANT_HEADER)
        return if (header != null && header in tenants) header else tenants.firstOrNull()
    }

    private companion object {
        const val ASSISTANT_PATH = "/api/ai/assistant/ask"
        const val TENANT_HEADER = "X-Alinha-Tenant"
        const val TENANTS_CLAIM = "tenants"
    }
}

package pt.alinha.bff.ratelimit

import org.slf4j.LoggerFactory
import org.springframework.core.annotation.Order
import org.springframework.http.HttpMethod
import org.springframework.security.core.Authentication
import org.springframework.security.oauth2.client.OAuth2AuthorizeRequest
import org.springframework.security.oauth2.client.ReactiveOAuth2AuthorizedClientManager
import org.springframework.security.oauth2.core.oidc.user.OidcUser
import org.springframework.stereotype.Component
import org.springframework.web.server.ServerWebExchange
import org.springframework.web.server.WebFilter
import org.springframework.web.server.WebFilterChain
import org.springframework.web.util.pattern.PathPattern
import org.springframework.web.util.pattern.PathPatternParser
import pt.alinha.bff.BffProperties
import pt.alinha.bff.auth.endSession
import pt.alinha.bff.auth.isRejectedRefreshToken
import pt.alinha.bff.problem.BffProblem
import pt.alinha.bff.problem.writeProblem
import pt.alinha.bff.session.AppClient
import reactor.core.publisher.Mono
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Per-user limiter for the authenticated API. Runs after Spring Security so the key can use the token subject.
 * Login and OAuth endpoints are covered earlier by [IpRateLimitFilter].
 *
 * The AI assistant routes ([ASSISTANT_PATHS]: the page assistant, a message or a policy draft in a conversation, the turn
 * after a confirmed card, the AI suggestions of an assessment) cost one
 * LLM call per request, so they get a tighter per-user bucket and
 * a per-tenant one, shared by the whole client organization: a single user or tenant cannot run up the model bill
 * (#279). On that path they replace the shared bucket rather than stack on it — 10/min is already below 120 — and
 * every other route keeps the shared one. The tenant is the one the call is for — the `X-Alinha-Tenant` header when
 * the token holds it, the token's one when it holds exactly one and no header is sent — and it is only counted when
 * the user is still under their own quota.
 */
@Component
@Order(-50)
class RedisRateLimitFilter(
    private val guard: RateLimitGuard,
    private val props: BffProperties,
    private val clients: ReactiveOAuth2AuthorizedClientManager,
    private val app: AppClient,
) : WebFilter {

    private val log = LoggerFactory.getLogger(javaClass)

    /** Log the outage once when it starts and once when it ends, not on every assistant call. */
    private val tenantLookupFailed = AtomicBoolean(false)

    override fun filter(exchange: ServerWebExchange, chain: WebFilterChain): Mono<Void> {
        val path = exchange.request.path.value()
        if (!props.rateLimit.enabled || !(path.startsWith("/api/") || path.startsWith("/auth/"))) {
            return chain.filter(exchange)
        }
        // Matched like the route itself (decoded segments, path parameters ignored): `/api/ai/assistant/%61sk`
        // and `/api/ai/assistant/ask;x=1` reach the controller, so they must count against the assistant buckets.
        val assistant = exchange.request.method == HttpMethod.POST &&
            ASSISTANT_ROUTES.any { it.matches(exchange.request.path.pathWithinApplication()) }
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
            // Only the quota lookup's own refusal is answered here: the token-relay filter that maps this to 401 runs
            // later in the chain (LOWEST_PRECEDENCE) and cannot see an error raised upstream. Anything downstream is
            // left to it, untouched.
            .onErrorResume(QuotaTokenRefused::class.java) {
                endSession(exchange).then(Mono.defer { exchange.writeProblem(BffProblem.UNAUTHENTICATED) })
            }
    }

    private fun tenantQuota(exchange: ServerWebExchange, auth: Authentication): Mono<Long> =
        tenantOf(exchange, auth).flatMap { tenant ->
            // No tenant: the per-user bucket already counted and is the only guard. A second per-user bucket with the
            // tenant's 30/min would be looser than the 10/min one, so it could never bind: no dead quota.
            if (tenant == NO_TENANT) {
                Mono.just(0L)
            } else {
                guard.retryAfterSeconds("ai-tenant:$tenant", props.rateLimit.aiTenantRequests)
            }
        }

    /**
     * The organization the call is for: the `X-Alinha-Tenant` header when the token's tenants list it, the token's
     * only one when no header is sent (a consultant with several must send it: the app answers 400 otherwise, so
     * there is no organization to charge). A client-supplied header must not open a fresh bucket (quota evasion) or
     * make another organization pay: a header the token does not list names no tenant here, so only the per-user
     * bucket applies (the app answers it 403 anyway, and that must not spend an organization's quota). The list comes
     * from `/internal/me`, which validates the access token: the realm keeps `tenants` and `tenant_id` out of the ID
     * token on purpose (`check-dev-env.mjs`), so the [OidcUser] has neither.
     * The authorized-client manager renews an expired access token before the call, so an aged session keeps its
     * tenant bucket instead of dropping to [NO_TENANT]. The timeout covers that renewal too: a slow identity provider
     * must not hold the request, it falls back like any other lookup failure. Cancelling a renewal cannot strand the
     * session, because the realm does not revoke a rotated refresh token (`revokeRefreshToken: false`). When the
     * tenant cannot be resolved the per-user bucket is the only guard and the aggregate quota does not apply until
     * the lookup recovers: that is logged once, and it cannot lock other organizations out of the assistant.
     */
    private fun tenantOf(exchange: ServerWebExchange, auth: Authentication): Mono<String> {
        val header = exchange.request.headers.getFirst(TENANT_HEADER)?.takeIf { it.isNotBlank() }
        return clients.authorize(
            OAuth2AuthorizeRequest.withClientRegistrationId(props.registrationId)
                .principal(auth)
                .attribute(ServerWebExchange::class.java.name, exchange)
                .build(),
        )
            .flatMap { app.internalMe(it.accessToken.tokenValue) }
            // The app parses the header with `UUID.fromString(raw.trim())`, which accepts more spellings than a string
            // compare (case, padding, a group without leading zeros): compare parsed ids, and keep the bucket key on
            // the token's own spelling, never the header's, or `ai-tenant:ORG` would open a second one.
            .map { me ->
                if (header != null) me.tenants.firstOrNull { sameTenant(it, header) } ?: NO_TENANT
                // A consultant's list of several is not a choice: the app answers a missing header with 400.
                else me.tenants.singleOrNull() ?: NO_TENANT
            }
            .doOnNext { if (tenantLookupFailed.compareAndSet(true, false)) log.info("Assistant tenant lookup available again") }
            .timeout(props.appTimeout)
            .defaultIfEmpty(NO_TENANT)
            .onErrorResume { error ->
                // A refused refresh token is not an outage: the client is already gone and every later call would
                // retry it. It is rethrown typed, for the filter's own handler to end the session and answer 401.
                if (isRejectedRefreshToken(error)) return@onErrorResume Mono.error(QuotaTokenRefused(error))
                if (tenantLookupFailed.compareAndSet(false, true)) {
                    log.warn("Cannot resolve the assistant quota tenant, the per-user limit is the only guard: {}", error.message)
                }
                Mono.just(NO_TENANT)
            }
    }

    /** Same organization as the app sees it: `UUID.fromString` when both parse, the trimmed text otherwise. */
    private fun sameTenant(one: String, other: String): Boolean {
        val left = runCatching { UUID.fromString(one.trim()) }.getOrNull()
        val right = runCatching { UUID.fromString(other.trim()) }.getOrNull()
        return if (left != null && right != null) left == right
        else one.trim().equals(other.trim(), ignoreCase = true)
    }

    /** The quota lookup could not renew the token: only this filter's own handler answers it. */
    private class QuotaTokenRefused(cause: Throwable) : RuntimeException(cause)

    private companion object {
        val ASSISTANT_PATHS = listOf(
            "/api/ai/assistant/ask",
            "/api/assistant/conversations/{id}/messages",
            "/api/assistant/conversations/{id}/messages/stream",
            "/api/assistant/conversations/{id}/policy-draft",
            // The assistant going on after a confirmed card is one more model turn (ADR 0023, amendment).
            "/api/assistant/conversations/{id}/actions/{actionId}/continue",
            "/api/assistant/conversations/{id}/actions/{actionId}/continue/stream",
            // A plugin's route, but its POST waits for the model like the ones above.
            "/api/assessment/assessments/{id}/ai-suggestions",
        )
        val ASSISTANT_ROUTES: List<PathPattern> = ASSISTANT_PATHS.map(PathPatternParser.defaultInstance::parse)
        const val TENANT_HEADER = "X-Alinha-Tenant"
        /** No tenant yet: the per-user bucket is the only guard. Never a bucket key. */
        const val NO_TENANT = "none"
    }
}

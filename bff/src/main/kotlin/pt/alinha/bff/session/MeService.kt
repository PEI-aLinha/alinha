package pt.alinha.bff.session

import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.security.core.Authentication
import org.springframework.security.oauth2.client.OAuth2AuthorizeRequest
import org.springframework.security.oauth2.client.OAuth2AuthorizedClient
import org.springframework.security.oauth2.client.ReactiveOAuth2AuthorizedClientManager
import org.springframework.security.oauth2.core.OAuth2AuthorizationException
import org.springframework.security.oauth2.core.oidc.user.OidcUser
import org.springframework.stereotype.Service
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.reactive.function.client.WebClientResponseException
import org.springframework.web.server.ResponseStatusException
import org.springframework.web.server.ServerWebExchange
import pt.alinha.bff.BffProperties
import pt.alinha.bff.auth.TokenRefreshService
import pt.alinha.bff.auth.endSessionIfRejected
import pt.alinha.bff.auth.isRejectedRefreshToken
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

private const val ORGANIZATION_CONCURRENCY = 4

/**
 * Shown while an organization has no profile (or it cannot be read). Never the tenant id: the shell puts the name
 * in the header, the switcher and the portfolio list (#205).
 */
const val UNNAMED_ORGANIZATION = "Organização sem nome"
private val NO_ROLES = InternalMe(emptyList(), emptyList(), emptyList())

@Service
class MeService(
    private val app: AppClient,
    private val clients: ReactiveOAuth2AuthorizedClientManager,
    private val refresher: TokenRefreshService,
    private val props: BffProperties,
) {

    private val log = LoggerFactory.getLogger(javaClass)

    /** Tenants whose profile lookup is failing: warn once per failure, not on every /api/me. */
    private val failingProfiles = ConcurrentHashMap.newKeySet<String>()

    /** Organization names read recently (tenant id → name and when it stops being valid), shared by every session. */
    private val names = ConcurrentHashMap<String, CachedName>()

    private class CachedName(val name: String, val validUntil: Instant)

    fun me(exchange: ServerWebExchange, authentication: Authentication, user: OidcUser): Mono<MeResponse> {
        // An ID token always has a `sub`; the types only say it may be null.
        val subject = checkNotNull(user.subject) { "The ID token has no subject" }
        return clients.authorize(
            OAuth2AuthorizeRequest.withClientRegistrationId(props.registrationId)
                .principal(authentication)
                .attribute(ServerWebExchange::class.java.name, exchange)
                .build(),
        )
            .switchIfEmpty(Mono.error(ResponseStatusException(HttpStatus.UNAUTHORIZED)))
            .flatMap { fresh(it, authentication, exchange) }
            .flatMap { client ->
                val token = client.accessToken.tokenValue
                app.internalMe(token)
                    // The app is deny-by-default: a valid token with no known role lacks session:read.
                    .onErrorResume(WebClientResponseException.Forbidden::class.java) { Mono.just(NO_ROLES) }
                    .flatMap { internal ->
                        organizations(token, internal.tenants).map { organizations ->
                            MeResponse(
                                user = MeUser(
                                    id = subject,
                                    name = user.claims["name"] as? String
                                        ?: user.claims["preferred_username"] as? String
                                        ?: subject,
                                    email = user.claims["email"] as? String,
                                ),
                                roles = internal.roles,
                                permissions = internal.permissions,
                                organizations = organizations,
                            )
                        }
                    }
            }
            .onErrorResume { endSessionIfRejected(exchange, it) }
            .onErrorMap { error ->
                when {
                    error is ResponseStatusException || error is MeFailure -> error
                    // The refresh token or the Keycloak SSO session expired, or the app refused the token:
                    // 401 sends the shell back to login instead of the error page.
                    error is OAuth2AuthorizationException ||
                        error is WebClientResponseException.Unauthorized ->
                        ResponseStatusException(HttpStatus.UNAUTHORIZED, "Session expired", error)
                    else -> MeFailure("the application did not answer /internal/me", error)
                }
            }
    }

    /**
     * The roles and organizations come from the access token, which lives for minutes. `/api/me` is asked on every
     * page load, so it renews an older token first: a reload shows a client assigned or removed since (#218). A
     * refused renewal fails (the caller ends the session); any other failure keeps the current, still valid token.
     */
    private fun fresh(
        client: OAuth2AuthorizedClient,
        authentication: Authentication,
        exchange: ServerWebExchange,
    ): Mono<OAuth2AuthorizedClient> {
        val issuedAt = client.accessToken.issuedAt ?: return Mono.just(client)
        if (issuedAt.plus(props.meTokenMaxAge).isAfter(Instant.now())) return Mono.just(client)
        return refresher.renew(client, authentication, exchange).onErrorResume { error ->
            if (isRejectedRefreshToken(error)) {
                Mono.error(error)
            } else {
                log.warn("Could not renew the access token for /api/me, using the current one: {}", error.message)
                Mono.just(client)
            }
        }
    }

    /**
     * The slug is the tenant UUID, on purpose. ADR 0006 relies on it: plugin pages at `/portfolio/<path>` share
     * their first segment with clients at `/portfolio/<slug>`, and a UUID can never equal a plugin path. If slugs
     * become readable names, reserve the plugins' portfolio paths first (`MeServiceTest` fails until then).
     */
    private fun cachedName(tenantId: String): String? =
        names[tenantId]?.takeIf { it.validUntil.isAfter(Instant.now()) }?.name

    private fun remember(tenantId: String, name: String) {
        if (props.organizationNameTtl.isZero) return
        // Only the organizations of the token are ever asked for, so the map is as small as the platform's tenants.
        names[tenantId] = CachedName(name, Instant.now().plus(props.organizationNameTtl))
    }

    private fun organizations(token: String, tenantIds: List<String>): Mono<List<MeOrganization>> =
        Flux.fromIterable(tenantIds)
            // Parallel but bounded, and flatMapSequential keeps the app's tenant order in the answer.
            .flatMapSequential({ tenantId ->
                cachedName(tenantId)?.let { return@flatMapSequential Mono.just(MeOrganization(tenantId, tenantId, it)) }
                app.organization(token, tenantId)
                    .map { MeOrganization(tenantId, tenantId, it.name) }
                    .doOnNext { remember(tenantId, it.name) }
                    .doOnNext { failingProfiles.remove(tenantId) }
                    // The profile endpoint is still being built (#93/#94): a login must not depend on it.
                    .onErrorResume { error ->
                        val noProfileYet = error is WebClientResponseException &&
                            error.statusCode.value() in setOf(404, 501)
                        if (noProfileYet) {
                            // The lookup answers again, so the next failure is news.
                            failingProfiles.remove(tenantId)
                        } else if (failingProfiles.add(tenantId)) {
                            // No stack trace, and only the first time until the lookup answers again.
                            log.warn(
                                "Organization {} profile lookup failed: {}",
                                tenantId, (error as? WebClientResponseException)?.statusCode ?: error.message,
                            )
                        }
                        Mono.just(MeOrganization(tenantId, tenantId, UNNAMED_ORGANIZATION))
                    }
            }, ORGANIZATION_CONCURRENCY)
            .collectList()
}

/** The application was unreachable or answered garbage; the shell shows an error, not a login loop. */
@ResponseStatus(HttpStatus.BAD_GATEWAY)
class MeFailure(message: String, cause: Throwable) : RuntimeException(message, cause)

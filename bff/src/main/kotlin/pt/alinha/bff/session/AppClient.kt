package pt.alinha.bff.session

import org.springframework.stereotype.Component
import org.springframework.web.reactive.function.client.WebClient
import org.springframework.web.reactive.function.client.WebClientResponseException
import pt.alinha.bff.BffProperties
import reactor.core.publisher.Mono

/** Read-only calls to the aLinha application, always carrying the session's access token. */
@Component
class AppClient(builder: WebClient.Builder, props: BffProperties) {

    // Boot's builder (a fresh one per injection point) brings the configured codecs and observation.
    private val client = builder.baseUrl(props.appUrl).build()

    // A hung app (DB lock, GC pause) must end in a 502, not a shell that spins forever.
    private val timeout = props.appTimeout

    fun internalMe(token: String): Mono<InternalMe> =
        client.get()
            .uri("/internal/me")
            .headers { it.setBearerAuth(token) }
            .retrieve()
            .bodyToMono(InternalMe::class.java)
            .timeout(timeout)

    /**
     * The organization's name, from `GET /api/organization/summary`, which every member may read (an analyst may
     * not read the profile, alinha#223). An application whose organization plugin has no summary yet answers 404:
     * the profile is asked then, but not for an organization that is simply not registered, which the profile would
     * answer the same way. Remove that fallback once the summary is on main (#273).
     */
    fun organization(token: String, tenantId: String): Mono<AppOrganization> =
        organizationFrom(SUMMARY, token, tenantId)
            .onErrorResume(WebClientResponseException.NotFound::class.java) { notFound ->
                if (problemCode(notFound) == NOT_REGISTERED) Mono.error(notFound)
                else organizationFrom(PROFILE, token, tenantId)
            }

    /** The Problem `code` of an error answer, or null when its body is not a Problem (an unknown path). */
    private fun problemCode(error: WebClientResponseException): String? =
        runCatching { error.getResponseBodyAs(Map::class.java)?.get("code") as? String }.getOrNull()

    private fun organizationFrom(path: String, token: String, tenantId: String): Mono<AppOrganization> =
        client.get()
            .uri(path)
            .headers {
                it.setBearerAuth(token)
                it.set("X-Alinha-Tenant", tenantId)
            }
            .retrieve()
            .bodyToMono(AppOrganization::class.java)
            .timeout(timeout)

    private companion object {
        const val SUMMARY = "/api/organization/summary"
        const val PROFILE = "/api/organization/profile"
        const val NOT_REGISTERED = "ORGANIZATION_NOT_REGISTERED"
    }
}

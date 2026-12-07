package pt.alinha.bff

import org.springframework.boot.context.properties.ConfigurationProperties
import java.time.Duration

@ConfigurationProperties("alinha.bff")
data class BffProperties(
    /** The aLinha application behind the BFF. */
    val appUrl: String = "http://localhost:8080",
    /** How long /api/me waits for each call to the application before answering 502. */
    val appTimeout: Duration = Duration.ofSeconds(5),
    /** Where the browser goes after the login (the shell). */
    val afterLoginUri: String = "/",
    /** Where Keycloak sends the browser after the logout. */
    val postLogoutUri: String = "http://localhost:5173/",
    /** Keycloak's RP-initiated logout endpoint. */
    val endSessionUri: String = "http://localhost:8180/realms/alinha/protocol/openid-connect/logout",
    /**
     * Keycloak's issuer, as the tokens carry it (the public URL). Back-channel logout tokens must name it. Not set
     * as the registration's `issuer-uri`, which would make Boot fetch Keycloak's discovery document at startup.
     */
    val issuerUri: String = "http://localhost:8180/realms/alinha",
    /** Spring Security registration id; must match the one in application.yml. */
    val registrationId: String = "keycloak",
    /**
     * `/api/me` renews an access token older than this first, so a reload shows role and organization changes made
     * since it was issued. Short enough for a reload; long enough that `reauthenticate()` (a refresh, then `/api/me`)
     * does not refresh twice.
     */
    val meTokenMaxAge: Duration = Duration.ofSeconds(10),
    /**
     * How long an organization's name is kept after it was read (#123). `/api/me` is asked on every page load and
     * would otherwise ask the application for every organization each time. A renamed organization shows its new name
     * after this time at most; zero asks every time.
     */
    val organizationNameTtl: Duration = Duration.ofMinutes(1),
    /** False only for local http development (the `dev` profile). */
    val cookieSecure: Boolean = true,
    val rateLimit: RateLimit = RateLimit(),
) {
    data class RateLimit(
        val enabled: Boolean = true,
        val requests: Long = 120,
        /** Per address on the API and `/auth`, shared by everyone behind one NAT. */
        val ipApiRequests: Long = 1200,
        /**
         * The AI assistant route costs an LLM call per request, so it gets its own, tighter buckets instead of the
         * shared API one: per user, and per tenant (a whole organization shares the second). #279.
         */
        val aiUserRequests: Long = 10,
        val aiTenantRequests: Long = 30,
        val window: Duration = Duration.ofMinutes(1),
    )
}

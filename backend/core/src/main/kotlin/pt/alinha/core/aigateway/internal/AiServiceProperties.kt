package pt.alinha.core.aigateway.internal

import org.springframework.boot.context.properties.ConfigurationProperties
import java.time.Duration

/**
 * Where the AI Service is and the shared service token it expects (contracts/ai/ai-service.v1.yaml). [token] comes
 * from OpenBao (`ai-service.token` in secret/alinha/app), never from configuration files. It is checked on each call,
 * not at start-up: an environment without an AI Service still starts.
 */
@ConfigurationProperties("alinha.ai")
data class AiServiceProperties(
    val baseUrl: String = "http://localhost:8000",
    val token: String = "",
    val connectTimeout: Duration = Duration.ofSeconds(2),
    /**
     * An LLM draft takes a while, but the call runs inside a user's request: past this the user gets "unavailable"
     * and the page carries on without AI (#35). Never in a transaction, so nothing is held meanwhile.
     */
    val readTimeout: Duration = Duration.ofSeconds(30),
    /**
     * Consecutive outages (unreachable, timeout, 502, 503 or 504) that open the circuit: then calls fail at once for
     * [openFor] (#35). Any other answer (a 4xx, a 429 or a 500) does not count and starts the count over.
     */
    val failureThreshold: Int = 3,
    val openFor: Duration = Duration.ofSeconds(60),
) {
    /** Blank, or the `none` placeholder deployments use for "no AI Service" (alinha#237). */
    val isConfigured: Boolean get() = token.isNotBlank() && !token.trim().equals("none", ignoreCase = true)
}

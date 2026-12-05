package pt.alinha.core.aigateway.internal

import org.springframework.boot.context.properties.ConfigurationProperties
import java.time.Duration

/**
 * Where the AI Service is and how the AI Gateway authenticates to it (contracts/ai/ai-service.v1.yaml). [token] comes
 * from OpenBao (`secret/alinha/app`, key `ai-service.token`, the same value as the AI Service's `service.token`),
 * never from configuration files. It is checked on each call, not at start-up: without it every draft fails with
 * `not_configured`, and an environment without an AI Service still runs everything else.
 */
@ConfigurationProperties("alinha.ai-service")
data class AiServiceProperties(
    val baseUrl: String = "http://localhost:8000",
    val token: String = "",
    val connectTimeout: Duration = Duration.ofSeconds(2),
    /**
     * Above the AI Service's own LLM timeout (LLM_TIMEOUT_SECONDS), so its 504 arrives first. The gateway is never
     * called inside a transaction, so nothing is held meanwhile.
     */
    val readTimeout: Duration = Duration.ofSeconds(90),
)

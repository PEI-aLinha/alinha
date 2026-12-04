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
    /** An LLM draft takes a while; the gateway is never called inside a transaction, so nothing is held meanwhile. */
    val readTimeout: Duration = Duration.ofSeconds(90),
)

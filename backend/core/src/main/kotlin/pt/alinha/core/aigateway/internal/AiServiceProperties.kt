package pt.alinha.core.aigateway.internal

import org.springframework.boot.context.properties.ConfigurationProperties

/**
 * Where the AI Service is and how the AI Gateway authenticates to it. [token] comes from OpenBao
 * (`secret/alinha/app`, key `ai-service.token`, the same value as the AI Service's `service.token`), never from
 * configuration files. Without it the gateway refuses every draft (`not_configured`) instead of stopping the app: an
 * environment without an AI Service still runs everything else.
 */
@ConfigurationProperties("alinha.ai-service")
data class AiServiceProperties(
    val baseUrl: String = "http://localhost:8000",
    val token: String = "",
)

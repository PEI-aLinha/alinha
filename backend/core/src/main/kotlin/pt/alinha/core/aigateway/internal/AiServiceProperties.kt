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
     * An LLM draft takes a while: a 28-action roadmap or explanation is 1,600-3,000 output tokens, 50-100 s at
     * 30-60 tokens/s (measured for #312). With [AiGateway.draft][pt.alinha.core.aigateway.AiGateway.draft] the call
     * runs inside a user's request, so long drafts belong in `requestDraft` (the queue). Past this the caller gets
     * "unavailable" and the page carries on without AI (#35). Never in a transaction, so nothing is held meanwhile.
     *
     * Kept a margin above the AI Service's own `LLM_TIMEOUT_SECONDS` (120 s, `ai-service/src/ai_service/config.py`),
     * which covers only the LLM call: the AI Service also retrieves sources first. So a slow LLM ends as the AI
     * Service's `504 provider_timeout`, and the core does not give up while the AI Service is still spending tokens.
     * Change the two together.
     *
     * A roadmap or explanation over 25 actions is sent as parallel batches, all at once, so the whole draft still has
     * to fit this one timeout. `AiTimeoutChainTest` fails when the LLM timeout, this one and the proxy's (Nginx, 135 s)
     * stop being in increasing order.
     */
    val readTimeout: Duration = Duration.ofSeconds(125),
    /**
     * Consecutive outages (unreachable, timeout, 502, 503 or 504) that open the circuit: then calls fail at once for
     * [openFor] (#35). Any other answer (a 4xx, a 429 or a 500) does not count and starts the count over.
     */
    val failureThreshold: Int = 3,
    val openFor: Duration = Duration.ofSeconds(60),
    val retry: Retry = Retry(),
    /**
     * How long a finished queued request (its draft or its failure) is kept (RNF15, #318): the drafting plugin copies
     * what it keeps when `AiDraftReady` arrives, and the provenance stays in the Audit Trail for good. Older ones are
     * deleted once a day.
     */
    val retention: Duration = Duration.ofDays(180),
) {
    init {
        require(retention >= Duration.ofDays(1)) { "alinha.ai-service.retention must be at least one day" }
        // A request still being sent must not be claimed again by another instance.
        require(retry.lease > connectTimeout + readTimeout) {
            "alinha.ai-service.retry.lease must be longer than connect-timeout + read-timeout"
        }
    }

    /** Blank, or the `none` placeholder deployments use for "no AI Service" (alinha#237). */
    val isConfigured: Boolean get() = token.isNotBlank() && !token.trim().equals("none", ignoreCase = true)

    /**
     * Drafts queued with `AiGateway.requestDraft` (#35). poll-interval-ms is read by @Scheduled directly. A request
     * whose call failed (unreachable, 5xx, timeout) waits [backoffBase] doubled per failure, up to [backoffMax], and
     * fails for good after [maxAttempts] such failures. While the circuit is open it waits [openFor] without counting,
     * until [circuitOpenDeadline] after it was queued: then it fails as unavailable. A request whose run was lost (its
     * instance died, or storing the outcome failed) is claimed again after [lease], and that counts as a failure.
     */
    data class Retry(
        val enabled: Boolean = true,
        val pollIntervalMs: Long = 5_000,
        val batchSize: Int = 10,
        val maxAttempts: Int = 5,
        val backoffBase: Duration = Duration.ofSeconds(30),
        val backoffMax: Duration = Duration.ofMinutes(15),
        val lease: Duration = Duration.ofMinutes(3),
        val circuitOpenDeadline: Duration = Duration.ofHours(1),
    ) {
        init {
            require(pollIntervalMs > 0 && batchSize > 0 && maxAttempts >= 1) { "Invalid alinha.ai-service.retry settings" }
            require(circuitOpenDeadline.isPositive) { "alinha.ai-service.retry.circuit-open-deadline must be positive" }
            require(backoffBase.isPositive) { "alinha.ai-service.retry.backoff-base must be positive" }
            require(backoffMax >= backoffBase) { "alinha.ai-service.retry.backoff-max must be >= backoff-base" }
        }
    }
}

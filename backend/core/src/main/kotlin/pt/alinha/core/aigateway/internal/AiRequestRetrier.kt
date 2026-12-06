package pt.alinha.core.aigateway.internal

import jakarta.annotation.PreDestroy
import org.slf4j.LoggerFactory
import org.springframework.context.ApplicationEventPublisher
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate
import pt.alinha.core.aigateway.AiDraft
import pt.alinha.core.aigateway.AiDraftFailed
import pt.alinha.core.aigateway.AiDraftFailure
import pt.alinha.core.aigateway.AiDraftReady
import pt.alinha.core.aigateway.AiDraftRejectedException
import pt.alinha.core.aigateway.AiServiceUnavailableException
import pt.alinha.core.aigateway.AiServiceUnavailableException.Companion.CIRCUIT_OPEN
import pt.alinha.core.aigateway.AiServiceUnavailableException.Companion.NOT_CONFIGURED
import pt.alinha.core.aigateway.AiTask
import pt.alinha.core.audit.AuditTrail
import pt.alinha.core.tenant.CorrelationContext
import pt.alinha.core.tenant.TenantContext
import pt.alinha.pluginapi.TenantId
import tools.jackson.databind.json.JsonMapper
import tools.jackson.module.kotlin.readValue
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Sends the drafts queued with `AiGateway.requestDraft` (#35), one at a time, retrying with backoff while the AI
 * Service is unavailable. Each request is claimed in a short transaction, sent with none open (an LLM call takes
 * seconds), then finished in a second transaction as its tenant, where the audit entry and the event commit together
 * (RNF04). The rounds run on their own thread: a 35 s call must not hold up the other scheduled tasks, which share
 * Spring's single scheduler thread.
 */
@Component
class AiRequestRetrier(
    private val requests: AiRequestRepository,
    private val gateway: DefaultAiGateway,
    private val tenants: TenantContext,
    private val correlation: CorrelationContext,
    private val tx: TransactionTemplate,
    private val audit: AuditTrail,
    private val events: ApplicationEventPublisher,
    private val properties: AiServiceProperties,
    private val json: JsonMapper,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val worker: ExecutorService = Executors.newSingleThreadExecutor { Thread(it, "ai-retry").apply { isDaemon = true } }
    private val running = AtomicBoolean(false)

    @Scheduled(fixedDelayString = "\${alinha.ai-service.retry.poll-interval-ms:5000}")
    fun poll() {
        if (!properties.retry.enabled || !running.compareAndSet(false, true)) return
        worker.execute {
            try {
                runOnce()
            } catch (e: RuntimeException) {
                log.error("AI request round failed, retrying next round", e)
            } finally {
                running.set(false)
            }
        }
    }

    @PreDestroy
    fun stop() {
        worker.shutdownNow()
    }

    /** Up to batch-size due requests. @return requests that reached an end or were rescheduled in this round. */
    fun runOnce(): Int {
        var handled = 0
        repeat(properties.retry.batchSize) {
            val claimed = tx.execute { requests.claimDue(properties.retry.lease.toMillis()) } ?: return handled
            val done = if (claimed.failures >= claimed.maxAttempts) exhausted(claimed) else handle(claimed)
            if (done) handled++
        }
        return handled
    }

    private fun handle(request: ClaimedAiRequest): Boolean = store(request, send(request))

    /**
     * A run of [request] was lost (its instance died, or it could not store its outcome) until it used up its
     * attempts: it fails without another call to the AI Service.
     */
    private fun exhausted(request: ClaimedAiRequest): Boolean =
        store(request, Outcome.Failed(AiDraftFailure.UNAVAILABLE, LEASE_EXPIRED))

    private fun store(request: ClaimedAiRequest, outcome: Outcome): Boolean = try {
        tenants.runAs(TenantId(request.tenantId)) { tx.execute { finish(request, outcome) } == true }
    } catch (e: RuntimeException) {
        // The claim's lease ends and another round takes it again, counting it as a failure (claimDue).
        log.error("Could not store the outcome of AI request {}, retrying after its lease", request.id, e)
        false
    }

    private fun send(request: ClaimedAiRequest): Outcome = try {
        Outcome.Drafted(gateway.send(json.readValue<Map<String, Any?>>(request.body), TenantId(request.tenantId)))
    } catch (e: AiDraftRejectedException) {
        Outcome.Rejected(e.reason.name)
    } catch (e: AiServiceUnavailableException) {
        Outcome.Unavailable(e.code ?: "http_${e.status}", e.status, e.retryAfter)
    } catch (_: InvalidAiRequestException) {
        // A body the gateway will not send (queued before context.actions, or an unknown task): it never would be.
        log.warn("AI request {} cannot be sent, failing it", request.id)
        Outcome.Failed(AiDraftFailure.REJECTED, INVALID_REQUEST)
    } catch (e: RuntimeException) {
        // A bug or an unreadable answer: counted like an outage, so it ends after max-attempts instead of looping.
        log.warn("AI request {} failed: {}", request.id, e.javaClass.simpleName)
        Outcome.Unavailable("error")
    }

    private fun finish(request: ClaimedAiRequest, outcome: Outcome): Boolean = when (outcome) {
        is Outcome.Drafted -> completed(request, outcome.draft)
        is Outcome.Rejected -> failed(request, AiDraftFailure.REJECTED, "rejected:${outcome.reason}", counted = true)
        is Outcome.Unavailable -> unavailable(request, outcome)
        is Outcome.Failed -> failed(request, outcome.failure, outcome.error, counted = false)
    }

    private fun unavailable(request: ClaimedAiRequest, outcome: Outcome.Unavailable): Boolean {
        val code = outcome.code
        // A 429 is the AI Service pacing this organization (#318): wait what it asked, without counting it against the
        // request, but not for ever, like an open circuit.
        if (outcome.status == HTTP_TOO_MANY_REQUESTS) {
            return if (request.ageMillis >= properties.retry.circuitOpenDeadline.toMillis()) {
                failed(request, AiDraftFailure.UNAVAILABLE, code, counted = false)
            } else {
                val delay = outcome.retryAfter ?: properties.retry.backoffBase
                requests.retryLater(request.id, request.claim, code, delay.toMillis(), counted = false)
            }
        }
        return unavailableOther(request, code)
    }

    private fun unavailableOther(request: ClaimedAiRequest, code: String): Boolean = when {
        code == NOT_CONFIGURED -> failed(request, AiDraftFailure.NOT_CONFIGURED, code, counted = false)
        // The circuit is open because of other calls: wait for it without counting it against this request, but not
        // for ever, or a circuit kept open by other traffic would leave this one pending with no event.
        code == CIRCUIT_OPEN && request.ageMillis >= properties.retry.circuitOpenDeadline.toMillis() ->
            failed(request, AiDraftFailure.UNAVAILABLE, code, counted = false)
        code == CIRCUIT_OPEN ->
            requests.retryLater(request.id, request.claim, code, properties.openFor.toMillis(), counted = false)
        request.failures + 1 >= request.maxAttempts -> failed(request, AiDraftFailure.UNAVAILABLE, code, counted = true)
        else -> {
            val delay = backoff(request.failures + 1, properties.retry.backoffBase, properties.retry.backoffMax)
            requests.retryLater(request.id, request.claim, code, delay.toMillis(), counted = true)
        }
    }

    private fun completed(request: ClaimedAiRequest, draft: AiDraft): Boolean {
        if (!requests.complete(request.id, request.claim, json.writeValueAsString(draftToMap(draft)))) return false
        audit.record(
            DefaultAiGateway.DRAFT_CREATED,
            DefaultAiGateway.AI_REQUEST,
            request.id.toString(),
            mapOf("task" to request.task),
            draft.provenance(),
        )
        events.publishEvent(
            AiDraftReady(
                tenantId = TenantId(request.tenantId),
                correlationId = correlation.current(),
                occurredAt = Instant.now(),
                requestId = request.id,
                task = taskOf(request),
                requestedBy = request.requestedBy,
                entityType = request.entityType,
                entityId = request.entityId,
            ),
        )
        return true
    }

    private fun failed(request: ClaimedAiRequest, failure: AiDraftFailure, error: String, counted: Boolean): Boolean {
        if (!requests.fail(request.id, request.claim, failure.name, error, counted)) return false
        audit.record(
            DefaultAiGateway.DRAFT_FAILED,
            DefaultAiGateway.AI_REQUEST,
            request.id.toString(),
            mapOf("task" to request.task, "failure" to failure.name, "error" to error),
        )
        events.publishEvent(
            AiDraftFailed(
                tenantId = TenantId(request.tenantId),
                correlationId = correlation.current(),
                occurredAt = Instant.now(),
                requestId = request.id,
                task = taskOf(request),
                requestedBy = request.requestedBy,
                entityType = request.entityType,
                entityId = request.entityId,
                failure = failure,
            ),
        )
        return true
    }

    private fun taskOf(request: ClaimedAiRequest) = AiTask.entries.first { it.wireName == request.task }

    private sealed interface Outcome {
        data class Drafted(val draft: AiDraft) : Outcome
        data class Rejected(val reason: String) : Outcome
        data class Unavailable(val code: String, val status: Int? = null, val retryAfter: Duration? = null) : Outcome
        data class Failed(val failure: AiDraftFailure, val error: String) : Outcome
    }

    private companion object {
        /** last_error of a request whose runs kept being lost until it used up its attempts. */
        const val LEASE_EXPIRED = "lease_expired"
        const val HTTP_TOO_MANY_REQUESTS = 429

        /** last_error of a stored request the gateway will not send (see [InvalidAiRequestException]). */
        const val INVALID_REQUEST = "invalid_request"
    }
}

/** [base] doubled for each failure after the first, at most [max]. */
internal fun backoff(failures: Int, base: Duration, max: Duration): Duration {
    val factor = 1L shl (failures - 1).coerceIn(0, MAX_SHIFT)
    return base.multipliedBy(factor).coerceAtMost(max)
}

private const val MAX_SHIFT = 30

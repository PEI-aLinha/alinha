package pt.alinha.core.aigateway

import pt.alinha.pluginapi.DomainEvent
import pt.alinha.pluginapi.TenantId
import java.time.Instant
import java.util.UUID

/** Reads a draft queued with [AiGateway.requestDraft] in the current tenant (#35). */
interface AiDrafts {
    /**
     * @param requestedBy the calling plugin's id, the same it passed to [AiGateway.requestDraft]. Never take it from
     * a request: a plugin reads only its own drafts, even though any plugin can see the request ids in the events.
     * @return null when the request does not exist in the current tenant (TenantContext) or another plugin queued it,
     * or it finished more than `alinha.ai-service.retention` (180 days) ago and was deleted (#318): copy what you keep when
     * `AiDraftReady` arrives.
     * A [AiDraftRequest.draft] read here was checked by the gateway, so [AiGateway.recordProvenance] accepts it in this
     * tenant.
     */
    fun find(requestId: UUID, requestedBy: String): AiDraftRequest?
}

enum class AiDraftStatus { PENDING, RUNNING, COMPLETED, FAILED }

/** Why a queued draft will not come. Show the deterministic result and the "AI unavailable" notice instead. */
enum class AiDraftFailure {
    /**
     * The AI Service answered, but the answer failed the gateway's checks; or the stored request itself can no longer
     * be sent (`invalid_request`, e.g. queued by an older version). Not retried: it would fail again.
     */
    REJECTED,

    /** The AI Service stayed unreachable or kept answering with errors through every retry. */
    UNAVAILABLE,

    /** This environment has no AI Service (no token). */
    NOT_CONFIGURED,
}

/**
 * [draft] is set only when [status] is COMPLETED, and [failure] only when FAILED. [failures] counts the attempts
 * that reached the AI Service and failed; time waiting for an open circuit is not counted.
 */
data class AiDraftRequest(
    val id: UUID,
    val task: AiTask,
    val requestedBy: String,
    val entityType: String,
    val entityId: String,
    val status: AiDraftStatus,
    val failures: Int,
    val draft: AiDraft?,
    val failure: AiDraftFailure?,
    val finishedAt: Instant?,
)

/**
 * The draft is ready. It is not in the event: read it with [AiDrafts.find] inside `runAs(event)`. Filter by
 * [requestedBy] and [entityType]. Provenance (RNF14) was already recorded for the request.
 */
data class AiDraftReady(
    override val tenantId: TenantId,
    override val correlationId: UUID,
    override val occurredAt: Instant,
    val requestId: UUID,
    val task: AiTask,
    val requestedBy: String,
    val entityType: String,
    val entityId: String,
) : DomainEvent

/** The draft will not come: keep the deterministic result. Filter by [requestedBy] and [entityType]. */
data class AiDraftFailed(
    override val tenantId: TenantId,
    override val correlationId: UUID,
    override val occurredAt: Instant,
    val requestId: UUID,
    val task: AiTask,
    val requestedBy: String,
    val entityType: String,
    val entityId: String,
    val failure: AiDraftFailure,
) : DomainEvent

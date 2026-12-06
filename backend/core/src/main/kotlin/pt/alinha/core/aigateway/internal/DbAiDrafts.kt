package pt.alinha.core.aigateway.internal

import org.springframework.stereotype.Component
import pt.alinha.core.aigateway.AiDraft
import pt.alinha.core.aigateway.AiDraftFailure
import pt.alinha.core.aigateway.AiDraftItem
import pt.alinha.core.aigateway.AiDraftRequest
import pt.alinha.core.aigateway.AiDraftStatus
import pt.alinha.core.aigateway.AiDrafts
import pt.alinha.core.aigateway.AiTask
import pt.alinha.core.tenant.TenantContext
import tools.jackson.databind.json.JsonMapper
import tools.jackson.module.kotlin.readValue
import java.time.Instant
import java.util.UUID

@Component
class DbAiDrafts(
    private val requests: AiRequestRepository,
    private val tenants: TenantContext,
    private val gateway: DefaultAiGateway,
    private val json: JsonMapper,
) : AiDrafts {

    override fun find(requestId: UUID, requestedBy: String): AiDraftRequest? {
        val state = requests.findState(requestId, tenants.current().value, requestedBy) ?: return null
        val draft = state.draft?.let { draftFrom(json.readValue(it)) }?.also(gateway::markIssued)
        return AiDraftRequest(
            id = state.id,
            task = AiTask.entries.first { it.wireName == state.task },
            requestedBy = state.requestedBy,
            entityType = state.entityType,
            entityId = state.entityId,
            status = AiDraftStatus.valueOf(state.status.uppercase()),
            failures = state.failures,
            draft = draft,
            failure = state.failure?.let(AiDraftFailure::valueOf),
            finishedAt = state.finishedAt,
        )
    }
}

/** What core.ai_request.draft stores: a draft the gateway already checked. */
internal fun draftToMap(draft: AiDraft): Map<String, Any?> = mapOf(
    "text" to draft.text,
    "model" to draft.model,
    "promptVersion" to draft.promptVersion,
    "sources" to draft.sources,
    "generatedAt" to draft.generatedAt.toString(),
    "aiGenerated" to draft.aiGenerated,
    "requiresHumanReview" to draft.requiresHumanReview,
    "items" to draft.items.map {
        mapOf("actionId" to it.actionId, "rank" to it.rank, "rationale" to it.rationale, "sources" to it.sources)
    },
)

internal fun draftFrom(map: Map<String, Any?>): AiDraft = AiDraft(
    text = map["text"] as String,
    model = map["model"] as String,
    promptVersion = map["promptVersion"] as String,
    sources = (map["sources"] as List<*>).map { it as String },
    generatedAt = Instant.parse(map["generatedAt"] as String),
    aiGenerated = map["aiGenerated"] as Boolean,
    requiresHumanReview = map["requiresHumanReview"] as Boolean,
    items = (map["items"] as List<*>?).orEmpty().map { raw ->
        val item = raw as Map<*, *>
        AiDraftItem(
            actionId = item["actionId"] as String,
            rank = (item["rank"] as Number?)?.toInt(),
            rationale = item["rationale"] as String,
            sources = (item["sources"] as List<*>).map { it as String },
        )
    },
)

package pt.alinha.core.aigateway

import pt.alinha.core.audit.AiProvenance
import java.time.Instant

/**
 * Single entry point to the AI Service (RNF11). Returns drafts — never decisions.
 *
 * Redaction of the context (RNF13) and the audit of the draft's provenance (RNF14) are not done by the gateway yet
 * (#33): until then the caller must pass an already redacted context and record the provenance.
 */
interface AiGateway {
    /**
     * Asks the AI Service for a draft (contracts/ai/ai-service.v1.yaml). [task] selects the prompt: "roadmap" ranks
     * and "explanation" explains the actions in `context["actions"]` (a list of `{id, title, status, level?,
     * reference?}`), and both answer with [AiDraft.items], one per action.
     *
     * @throws AiServiceException when the AI Service cannot give a usable draft. Never retried here: the caller
     * decides (a roadmap can be drafted again later).
     * @throws IllegalArgumentException when the request itself is wrong (a context that cannot be written as JSON,
     * or, for "roadmap" and "explanation", no actions, more than 100, or an action without a unique id of at most 200
     * characters): a bug in the caller, not an
     * AI Service failure, so it is not an [AiServiceException]. Nothing is sent.
     */
    fun draft(task: String, context: Map<String, Any?>): AiDraft
}

/**
 * The AI Service gave no usable draft. [code] is the contract's Error code when the AI Service sent one
 * (`invalid_draft`, `provider_timeout`, `draft_truncated`, ...), or one of the gateway's own: `unavailable` (no
 * answer), `invalid_response` (an answer the contract or the request's actions refuse) and `not_configured` (no
 * service token). The message never carries the context or the draft.
 */
class AiServiceException(val code: String, val status: Int? = null, cause: Throwable? = null) :
    RuntimeException("AI Service gave no usable draft: $code" + (status?.let { " (HTTP $it)" } ?: ""), cause)

/**
 * AI-generated draft. Its provenance belongs in the Audit Trail (RNF14, see [AiGateway]).
 * Nothing client-facing is published without a consultant's approval (RNF12);
 * in the MVP that approval is the roadmap validation (RoadmapValidated).
 */
data class AiDraft(
    val text: String,
    val model: String,
    val promptVersion: String,
    val sources: List<String>,
    val generatedAt: Instant,
    val aiGenerated: Boolean = true,          // mandatory labelling (AI Act)
    val requiresHumanReview: Boolean = true,
    /** One per action of the request's `context["actions"]` for structured tasks; empty for free-text ones. */
    val items: List<AiDraftItem> = emptyList(),
) {
    fun provenance() = AiProvenance(model, promptVersion, sources, generatedAt)
}

/**
 * One action of a structured draft. [actionId] is always one of the ids sent in `context["actions"]`. [rank] is the
 * suggested position (1 first) for "roadmap" and null for "explanation". [sources] are the legislation references
 * [rationale] cites.
 */
data class AiDraftItem(
    val actionId: String,
    val rank: Int?,
    val rationale: String,
    val sources: List<String>,
)

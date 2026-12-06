package pt.alinha.core.aigateway

import pt.alinha.core.audit.AiProvenance
import pt.alinha.core.compliance.Catalogue
import pt.alinha.core.compliance.Evaluation
import pt.alinha.pluginapi.TenantId
import java.time.Instant

/**
 * Single entry point to the AI Service (RNF11). Before leaving the core, the context is built for the current
 * tenant only and goes through Redaction (RNF13); the response is checked before it is trusted. Returns drafts —
 * never decisions.
 *
 * Use it in two steps:
 * ```
 * val draft = aiGateway.draft(AiRequest(AiTask.ROADMAP, catalogue, evaluation, clientData))   // no transaction
 * transactions.executeWithoutResult {
 *     val id = roadmaps.save(draft)                                                          // your write
 *     aiGateway.recordProvenance(draft, AiTask.ROADMAP, "roadmap", id.toString())            // same transaction
 * }
 * ```
 * Nothing AI-generated reaches the client before a consultant approves it (RNF12).
 */
interface AiGateway {
    /**
     * Drafts [AiRequest.task] about the gaps of [AiRequest.evaluation]: one [AiDraft.items] entry per gap, whose
     * [AiDraftItem.actionId] is the gap's control id. Call it outside a transaction: the AI Service can take a while,
     * and no database connection is held meanwhile.
     *
     * @throws AiDraftRejectedException when the AI Service's answer fails the checks.
     * @throws AiServiceUnavailableException when the AI Service cannot be reached, is not configured or answers with
     * an error. Never retried here: the caller decides (a roadmap can be drafted again later).
     * @throws IllegalArgumentException when the request itself is wrong (no gaps, more than 100, a context over the
     * AI Service's limits): a bug in the caller, not an AI Service failure. Nothing is sent.
     */
    fun draft(request: AiRequest): AiDraft

    /**
     * Records the draft's provenance (RNF14) in the Audit Trail. Call it inside the caller's transaction (MANDATORY),
     * next to the write that stores the draft, so both commit or roll back together (RNF04).
     * @throws IllegalArgumentException when [draft] is not the object [draft] returned to the current tenant (a copy,
     * changed or not, is refused): only a checked draft gets provenance (alinha#237).
     */
    fun recordProvenance(draft: AiDraft, task: AiTask, entityType: String, entityId: String)
}

/**
 * What to draft. Selects the AI Service's prompt: never taken from text the client wrote. Both tasks answer with one
 * item per gap; [ranked] says whether the items carry a rank 1..n.
 */
enum class AiTask(val wireName: String, val ranked: Boolean) {
    /** The order in which to close the gaps, each with a short rationale (FR21). */
    ROADMAP("roadmap", ranked = true),

    /** What each gap is and why it matters, in plain European Portuguese (FR22). */
    EXPLANATION("explanation", ranked = false),
}

data class AiRequest(
    val task: AiTask,
    /** The catalogue version the assessment was made with. */
    val catalogue: Catalogue,
    /**
     * The Compliance Engine's result: the source of truth for every control's status (RNF05). Its [Evaluation.gaps]
     * are what the draft is about, at most 100 (the AI Service's limit): to draft one level at a time, pass
     * `evaluation.copy(gaps = evaluation.gaps.filter { it.level == level })`.
     */
    val evaluation: Evaluation,
    val clientData: List<ClientData> = emptyList(),
    /** Names and other identifiers the plugin knows belong to people (e.g. the responsible person): redacted. */
    val personalData: Set<String> = emptySet(),
)

/**
 * Anything the client wrote or that was collected from them. Always untrusted (prompt injection): sent only as data,
 * never as instructions. [tenantId] must be the current tenant, or the request is refused. It is the caller's own
 * label, so the check catches mistakes only: the gateway cannot tell whether [content] was read with a tenant filter.
 * Filtering every query by tenant (RNF03) stays the plugin's job.
 */
data class ClientData(
    val tenantId: TenantId,
    val kind: ClientDataKind,
    val content: Map<String, Any?>,
)

enum class ClientDataKind(val key: String) {
    PROFILE("profile"),
    ANSWER_NOTE("answerNotes"),
    DOCUMENT("documents"),
    EVIDENCE("evidence"),
}

/**
 * AI-generated draft. Its provenance is recorded in the Audit Trail (RNF14, [AiGateway.recordProvenance]).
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
    /** One per gap of the request, each exactly once; ordered by rank for [AiTask.ROADMAP]. */
    val items: List<AiDraftItem> = emptyList(),
) {
    fun provenance() = AiProvenance(model, promptVersion, sources, generatedAt)
}

/**
 * One gap of a draft. [actionId] is the gap's control id. [rank] is the suggested position (1 first) for
 * [AiTask.ROADMAP] and null for [AiTask.EXPLANATION]. [sources] are the legislation references [rationale] cites.
 */
data class AiDraftItem(
    val actionId: String,
    val rank: Int?,
    val rationale: String,
    val sources: List<String>,
)

enum class AiDraftRejection {
    INVALID_FORMAT,
    NOT_LABELLED,
    NO_SOURCES,
    UNKNOWN_SOURCE,
    SOURCE_NOT_CITED,

    /** The text cites, in brackets, something shaped like a legal reference that is not a source (alinha#237). */
    CITATION_NOT_A_SOURCE,

    /** The items are not the gaps that were sent, each exactly once, or their ranks are not 1..n without ties. */
    ITEMS_MISMATCH,
}

/** The AI Service's answer failed a check. The message never contains the draft. */
class AiDraftRejectedException(val reason: AiDraftRejection) : RuntimeException("AI draft rejected: $reason")

/**
 * The AI Service could not be reached or answered with an error. The message never contains the response body.
 *
 * [code] is the AI Service's own (contract `Error.code`: `invalid_draft`, `provider_timeout`, `draft_truncated`, ...)
 * or one of the gateway's, listed in [GATEWAY_CODES]. A caller that lists the reasons it falls back on must expect
 * all of them, and treat an unknown code as unavailable too.
 */
class AiServiceUnavailableException(val status: Int?, val code: String?) :
    RuntimeException("AI Service unavailable (status=$status, code=$code)") {

    companion object {
        /** No service token: AI is switched off in this deployment. Retrying does not help. */
        const val NOT_CONFIGURED = "not_configured"

        /** Not called: the circuit is open after repeated outages (#35). Try again after a while. */
        const val CIRCUIT_OPEN = "circuit_open"

        /** No answer: connection refused or timed out. */
        const val UNREACHABLE = "unreachable"

        /** An answer that is not a JSON object. */
        const val INVALID_BODY = "invalid_body"

        /** Every code the gateway itself sets, as opposed to the AI Service's own. */
        val GATEWAY_CODES: Set<String> = setOf(NOT_CONFIGURED, CIRCUIT_OPEN, UNREACHABLE, INVALID_BODY)
    }
}

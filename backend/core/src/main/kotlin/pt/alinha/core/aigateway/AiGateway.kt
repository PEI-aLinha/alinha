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
     * Call it outside a transaction: the AI Service can take a while, and no database connection is held meanwhile.
     * @throws AiDraftRejectedException when the AI Service's answer fails the checks.
     * @throws AiServiceUnavailableException when the AI Service cannot be reached or answers with an error.
     */
    fun draft(request: AiRequest): AiDraft

    /**
     * Answers a free-form legal question from the platform's reference legislation (FR21). Same rules as [draft]: no
     * transaction, redacted before it leaves the core, the answer checked before it is trusted.
     * @throws UnknownControlException when the page context names a framework or control the catalogues do not have.
     * @throws AiDraftRejectedException when the AI Service's answer fails the checks.
     * @throws AiServiceUnavailableException when the AI Service cannot be reached or answers with an error.
     */
    fun ask(request: AiQuestionRequest): AiDraft

    /**
     * Records the draft's provenance (RNF14) in the Audit Trail. Call it inside the caller's transaction (MANDATORY),
     * next to the write that stores the draft, so both commit or roll back together (RNF04).
     */
    fun recordProvenance(draft: AiDraft, task: AiTask, entityType: String, entityId: String)
}

/** What to draft. Selects the AI Service's prompt: never taken from text the client wrote. */
enum class AiTask(val wireName: String) {
    ROADMAP("roadmap"),
    QUESTION("question"),
}

data class AiRequest(
    val task: AiTask,
    /** The catalogue version the assessment was made with. */
    val catalogue: Catalogue,
    /** The Compliance Engine's result: the source of truth for every control's status (RNF05). */
    val evaluation: Evaluation,
    val clientData: List<ClientData> = emptyList(),
    /** Names and other identifiers the plugin knows belong to people (e.g. the responsible person): redacted. */
    val personalData: Set<String> = emptySet(),
)

/**
 * Anything the client wrote or that was collected from them. Always untrusted (prompt injection): sent only as data,
 * never as instructions. [tenantId] must be the current tenant, or the request is refused.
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
 * A free-form question about one page (FR21). [framework], [controlId] and [catalogueVersion] are typed fields the page
 * sends, never parsed from the question: they select the catalogue entries the AI Service gets as context.
 * [catalogueVersion] is the version the page was made with (an assessment keeps its own, RNF18); without it the newest
 * version of the framework is used.
 */
data class AiQuestionRequest(
    val question: String,
    val framework: String? = null,
    val controlId: String? = null,
    val catalogueVersion: Int? = null,
    /**
     * Names and other identifiers the caller knows belong to people: redacted. The hook exists for plugins that know
     * them; no caller supplies any today, so only the [Redactor]'s patterns apply to what the user typed.
     */
    val personalData: Set<String> = emptySet(),
)

/**
 * AI-generated draft. Its provenance is recorded in the Audit Trail (RNF14).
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
    /** A question the reference legislation did not cover: [text] is the platform's own answer and [sources] is empty. */
    val notAnswered: Boolean = false,
) {
    fun provenance() = AiProvenance(model, promptVersion, sources, generatedAt)
}

enum class AiDraftRejection { INVALID_FORMAT, NOT_LABELLED, NO_SOURCES, UNKNOWN_SOURCE, SOURCE_NOT_CITED }

/** The AI Service's answer failed a check. The message never contains the draft. */
class AiDraftRejectedException(
    val reason: AiDraftRejection,
    /** What the service said it used, when its answer got that far: for the refusal's audit event. */
    val model: String? = null,
    val promptVersion: String? = null,
) : RuntimeException("AI draft rejected: $reason")

/**
 * The question's page context names a framework or control the catalogues do not have: the question would leave the
 * core with an empty page instead of the control's text, so it is refused (FR21).
 */
class UnknownControlException(val framework: String?, val controlId: String?) :
    RuntimeException("unknown control (framework=$framework, controlId=$controlId)")

/** The AI Service could not be reached or answered with an error. The message never contains the response body. */
class AiServiceUnavailableException(val status: Int?, val code: String?) :
    RuntimeException("AI Service unavailable (status=$status, code=$code)")

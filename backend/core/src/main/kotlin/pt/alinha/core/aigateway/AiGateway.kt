package pt.alinha.core.aigateway

import pt.alinha.core.audit.AiProvenance
import pt.alinha.core.compliance.Catalogue
import pt.alinha.core.compliance.Evaluation
import pt.alinha.pluginapi.TenantId
import java.time.Instant
import java.util.UUID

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
 * Nothing AI-generated reaches the client as a platform record before a consultant approves it (RNF12). The assistant's
 * answers to questions are the exception: labelled and sourced, kept in the person's own conversation history, while
 * a reply to a request to write a document is held until a consultant reviews it (ADR 0016).
 *
 * The AI never blocks a task (#35). When [draft] throws [AiServiceUnavailableException], show the deterministic
 * result (e.g. the Compliance Engine's order) and the "AI unavailable" notice; the user carries on. When the draft
 * can come later, use [requestDraft] instead: the core retries it in the background and publishes [AiDraftReady]
 * or [AiDraftFailed].
 */
interface AiGateway {
    /**
     * Call it outside a transaction: the AI Service can take a while, and no database connection is held meanwhile.
     * Fails at once, without waiting for a timeout, while the AI Service keeps failing (circuit breaker, #35).
     * @throws AiDraftRejectedException when the AI Service's answer fails the checks.
     * @throws AiServiceUnavailableException when the AI Service cannot be reached or answers with an error.
     */
    fun draft(request: AiRequest): AiDraft

    /**
     * Queues [request] and returns its id at once (#35). Call it inside the caller's transaction (MANDATORY): it is
     * queued only if that commits. The context is built, checked and redacted now (RNF13), so only the redacted
     * request is stored; it is deleted once the request ends. The core then sends it, retrying with backoff while
     * the AI Service is unavailable, and publishes [AiDraftReady] (read it with [AiDrafts.find]) or [AiDraftFailed].
     *
     * While a request for the same ([requestedBy], [entityType], [entityId], task) is still open in this tenant,
     * that request's id is returned and no second one is queued. A different context replaces the one it holds, even
     * if it is already being sent: that run is discarded and the request is sent again, so the draft announced for it
     * is for the newest context.
     * @param requestedBy the calling plugin's id, for filtering the events. Never take it from a request.
     * @throws IllegalArgumentException when the request is invalid (same checks as [draft]).
     */
    fun requestDraft(request: AiRequest, requestedBy: String, entityType: String, entityId: String): UUID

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
     * @throws IllegalArgumentException when [draft] is not the object [draft] or [ask] returned to the current tenant
     * (a copy, changed or not, is refused): only a checked draft gets provenance (alinha#237).
     */
    fun recordProvenance(draft: AiDraft, task: AiTask, entityType: String, entityId: String)

    /**
     * The text of one knowledge-base excerpt (public legislation), so the person can read what an answer cites. The
     * reference must be one the knowledge base lists: this is how the answer's `sources` are shown, never a search.
     * Read-only, no LLM and no tenant data leave the core. Call it outside a transaction.
     * @throws UnknownSourceException when the knowledge base does not list [reference].
     * @throws AiServiceUnavailableException when the AI Service cannot be reached or answers with an error.
     */
    fun excerpt(reference: String): SourceExcerpt = throw UnsupportedOperationException("excerpts are not supported by ${this::class.simpleName}")

    /**
     * Drafts a policy document (RF23) from the person's [AiPolicyRequest.answers], the answers being untrusted data.
     * Same rules as [ask]: no transaction, redacted before it leaves the core, the output checked before it is
     * trusted (it must cite legislation). Whatever it returns is a draft for a consultant to approve (RNF12): the caller
     * holds it, never showing it to the client first.
     * @throws AiDraftRejectedException when the AI Service's answer fails the checks.
     * @throws AiServiceUnavailableException when the AI Service cannot be reached or answers with an error.
     */
    fun draftPolicy(request: AiPolicyRequest): AiDraft = throw UnsupportedOperationException("policy drafts are not supported by ${this::class.simpleName}")

    /**
     * Proposes a scenario, a financial impact range and a mitigation with its cost for one risk of the register, from
     * the risk's own data (an ephemeral draft: the caller shows it and stores nothing, so there is no consultant
     * approval to wait for; whoever uses it fills a form and saves it, or does not). Same rules as [ask]: no
     * transaction, redacted before it leaves the core, the output checked before it is trusted. It cites no
     * legislation: [AiDraft.sources] is empty and [AiDraft.riskScenario] holds the proposal.
     * @throws IllegalArgumentException when the request breaks the contract's limits.
     * @throws AiDraftRejectedException when the AI Service's answer fails the checks.
     * @throws AiServiceUnavailableException when the AI Service cannot be reached or answers with an error.
     */
    fun draftRiskScenario(request: AiRiskScenarioRequest): AiDraft =
        throw UnsupportedOperationException("risk scenario drafts are not supported by ${this::class.simpleName}")
}

/**
 * The risk a scenario is proposed for, as the register has it. Everything here is client text: it travels under
 * `untrusted` and is redacted (RNF13). [sector], [subsector] and [sizeClass] are codes from the organization's profile,
 * absent when the organization has none.
 */
data class AiRiskScenarioRequest(
    val threat: String,
    val vulnerability: String? = null,
    val description: String? = null,
    val assetName: String? = null,
    val assetType: String? = null,
    val assetCriticality: String? = null,
    val likelihood: Int? = null,
    val impact: Int? = null,
    val sector: String? = null,
    val subsector: String? = null,
    val sizeClass: String? = null,
    val personalData: Set<String> = emptySet(),
)

/** A proposed scenario (`RiskScenario` in the contract): the model's estimates in whole euros, for a person to check. */
data class AiRiskScenario(
    val scenario: String,
    val impactMinEur: Long,
    val impactMaxEur: Long,
    val mitigation: String,
    val mitigationCostEur: Long,
)

/** A knowledge-base excerpt as the AI Service holds it: public legislation text. */
data class SourceExcerpt(val reference: String, val text: String)

/** The knowledge base does not list the reference. The message never carries it back. */
class UnknownSourceException : RuntimeException("unknown source reference")

/** One question of a policy type (`contracts/assistant/policies.v1.yaml`). [label] is European Portuguese. */
data class PolicyQuestion(val id: String, val label: String)

/** A policy the assistant can draft: a trusted catalogue entry, data and not code (RNF18). */
data class PolicyType(
    val id: String,
    val title: String,
    val description: String,
    val legislation: List<String>,
    val questions: List<PolicyQuestion>,
)

/** What the person answered to one question of the policy type. Untrusted client text. */
data class PolicyAnswer(val questionId: String, val answer: String)

/**
 * A guided policy draft (RF23). [policy] is trusted (the core's catalogue); [answers] are client text: they travel
 * under `untrusted` and are redacted (RNF13). [personalData] as for [AiQuestionRequest.personalData].
 */
data class AiPolicyRequest(
    val policy: PolicyType,
    val answers: List<PolicyAnswer>,
    val personalData: Set<String> = emptySet(),
)

/** What to draft. Selects the AI Service's prompt: never taken from text the client wrote. */
enum class AiTask(val wireName: String, val ranked: Boolean) {
    /** Ranks the actions in `context.actions` and gives each a short rationale: items carry ranks 1..n. */
    ROADMAP("roadmap", ranked = true),

    /** Explains each action in plain language: items carry no rank. */
    EXPLANATION("explanation", ranked = false),

    /** A free-form legal question from one page (FR21): free text, no items. */
    QUESTION("question", ranked = false),

    /** A policy document from the person's answers (RF23): free text that cites legislation, no items. */
    POLICY("policy", ranked = false),

    /** A scenario, impact range and mitigation for one risk: structured, but not per action, and cites nothing. */
    RISK_SCENARIO("risk-scenario", ranked = false),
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

    /** Levels and counts from the organization's risk register. */
    RISK("riskSummary"),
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
    /**
     * The conversation's earlier turns, oldest first (#350): the person's questions and the answers they were shown.
     * Client text like the question: it travels under `untrusted`, is redacted, and only the latest turns are sent.
     */
    val history: List<AiTurn> = emptyList(),
    /**
     * Whether to send what the plugins know about the organization (ADR 0017): every [AssistantContextProvider]'s
     * section the caller may read, under `untrusted.organization`, redacted like the rest. The chat sets it.
     */
    val includeOrganizationContext: Boolean = false,
    /**
     * The route the person is on, relative to the area (`risks`): a typed field, validated against
     * `^[A-Za-z0-9/_:.-]{0,200}$`, sent as `context.assistant.page.route` and never read from the question.
     */
    val page: String? = null,
    /**
     * Whether to offer the assistant's actions (ADR 0019): the catalogue filtered by the caller's permissions goes
     * under `context.assistant`, and the answer may carry validated [AiDraft.proposedActions]. The chat sets it; the
     * one-off panels do not.
     */
    val includeAssistantActions: Boolean = false,
) {
    init {
        require(page == null || PAGE_ROUTE.matches(page)) { "page is not a valid route" }
    }

    companion object {
        /** The contract's `SendConversationMessageRequest.page.route`. */
        val PAGE_ROUTE = Regex("^[A-Za-z0-9/_:.-]{0,200}$")
    }
}

/** Who wrote a turn of a conversation with the assistant. */
enum class AiTurnRole(val wireName: String) { USER("user"), ASSISTANT("assistant") }

/** One earlier turn of a conversation with the assistant: what was asked, or the answer the person was shown. */
data class AiTurn(val role: AiTurnRole, val text: String)

/**
 * AI-generated draft. Its provenance is recorded in the Audit Trail (RNF14).
 * Nothing client-facing is published without a consultant's approval (RNF12);
 * in the MVP that approval is the roadmap validation (RoadmapValidated). The assistant's answers to questions are the
 * exception (ADR 0016): labelled and sourced, stored only in the asker's conversation, never a client-facing platform
 * record; a reply to a request for a document is held there until a consultant reviews it.
 */
data class AiDraft(
    val text: String,
    val model: String,
    val promptVersion: String,
    val sources: List<String>,
    val generatedAt: Instant,
    val aiGenerated: Boolean = true,          // mandatory labelling (AI Act)
    val requiresHumanReview: Boolean = true,
    /** One per action sent to the AI Service (`context.actions`: the evaluation's gaps, id = control id). */
    val items: List<AiDraftItem> = emptyList(),
    /** A question the reference legislation did not cover: [text] is the platform's own answer and [sources] is empty. */
    val notAnswered: Boolean = false,
    /**
     * The organization's own data the answer cites (ADR 0017): sections the request sent, each cited in [text] as
     * `[org:<id>]`. Not legislation, so never in [sources]; the label is the core's, never the AI Service's.
     */
    val organizationSources: List<AiOrganizationSource> = emptyList(),
    /** Question task only: what the answer is. Null when [notAnswered], or from a service that does not say. */
    val answerKind: AnswerKind? = null,
    /**
     * Operations the assistant proposes (ADR 0019), already validated by the core against the catalogue and the
     * caller's permissions: at most 3, nothing for a request that did not offer actions. The person confirms each.
     */
    val proposedActions: List<ProposedAction> = emptyList(),
    /** The AI Service's deterministic signal that a consultant should step in (ADR 0018); the core decides. */
    val handoff: HandoffSignal? = null,
    /** The risk-scenario task only: the structured proposal, checked by the core. Null for every other task. */
    val riskScenario: AiRiskScenario? = null,
) {
    /** The organization sections cited are recorded with the legislation, by id only (RNF14). */
    fun provenance() = AiProvenance(model, promptVersion, sources + organizationSources.map { it.id }, generatedAt)
}

/** A section of the organization's data an answer cites: `org:<provider id>` and the provider's label («Riscos»). */
data class AiOrganizationSource(val id: String, val label: String)

enum class AiDraftRejection {
    INVALID_FORMAT,
    NOT_LABELLED,
    NO_SOURCES,
    UNKNOWN_SOURCE,
    SOURCE_NOT_CITED,

    /** The text cites, in brackets, something shaped like a legal reference that is not a source (alinha#237). */
    CITATION_NOT_A_SOURCE,

    /** A question answered from the organization's data alone speaks of the law without citing legislation (ADR 0017). */
    LEGAL_CLAIM_NOT_CITED,
}

/** The AI Service's answer failed a check. The message never contains the draft. */
class AiDraftRejectedException(
    val reason: AiDraftRejection,
    /** What the service said it used, when its answer got that far: for the refusal's audit event. */
    val model: String? = null,
    val promptVersion: String? = null,
) : RuntimeException("AI draft rejected: $reason")

/**
 * The AI Service could not be reached or answered with an error. The message never contains the response body.
 *
 * [code] is the AI Service's own (contract `Error.code`) or one of the gateway's, listed in [GATEWAY_CODES]. A caller
 * that lists the reasons it falls back on must expect all of them, and treat an unknown code as unavailable too.
 */
class AiServiceUnavailableException(
    val status: Int?,
    val code: String?,
    /** How long the AI Service asked to wait (`Retry-After` on a 429 or 503), or the tenant's remaining pause. */
    val retryAfter: java.time.Duration? = null,
) : RuntimeException("AI Service unavailable (status=$status, code=$code)") {

    companion object {
        /** No service token: AI is switched off in this deployment. Retrying does not help. */
        const val NOT_CONFIGURED = "not_configured"

        /** Not called: the circuit is open after repeated outages (#35). Try again after a while. */
        const val CIRCUIT_OPEN = "circuit_open"

        /** No answer: connection refused or timed out. */
        const val UNREACHABLE = "unreachable"

        /** An answer that is not a JSON object. */
        const val INVALID_BODY = "invalid_body"

        /**
         * Not called: the AI Service answered this organization 429 a moment ago, and it still waits ([retryAfter]).
         * Other organizations are not affected (#318).
         */
        const val TENANT_RATE_LIMITED = "tenant_rate_limited"

        /** Every code the gateway itself sets, as opposed to the AI Service's own. */
        val GATEWAY_CODES: Set<String> = setOf(NOT_CONFIGURED, CIRCUIT_OPEN, UNREACHABLE, INVALID_BODY, TENANT_RATE_LIMITED)
    }
}

/**
 * One action of a structured draft. [actionId] is always one of the ids sent in `context.actions`. [rank] is the
 * suggested position (1 first) for "roadmap" and null for "explanation". [sources] are the legislation references
 * [rationale] cites.
 */
data class AiDraftItem(
    val actionId: String,
    val rank: Int?,
    val rationale: String,
    val sources: List<String>,
)

/**
 * The question's page context names a framework or control the catalogues do not have: the question would leave the
 * core with an empty page instead of the control's text, so it is refused (FR21).
 */
class UnknownControlException(val framework: String?, val controlId: String?) :
    RuntimeException("unknown control (framework=$framework, controlId=$controlId)")

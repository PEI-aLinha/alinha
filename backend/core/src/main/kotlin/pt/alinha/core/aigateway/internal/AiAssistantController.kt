package pt.alinha.core.aigateway.internal

import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.http.HttpStatus
import org.springframework.http.ProblemDetail
import org.springframework.transaction.support.TransactionOperations
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RestController
import pt.alinha.core.access.RequiresPermission
import pt.alinha.core.aigateway.AiDraftRejectedException
import pt.alinha.core.aigateway.AiDraftRejection
import pt.alinha.core.aigateway.AiGateway
import pt.alinha.core.aigateway.AiQuestionRequest
import pt.alinha.core.aigateway.AiServiceUnavailableException
import pt.alinha.core.aigateway.UnknownControlException
import pt.alinha.core.audit.AuditTrail
import pt.alinha.core.tenant.ConsultantContacts
import java.time.Instant
import java.util.UUID

/** A question from a page. `framework`, `controlId` and `catalogueVersion` say which control it is about; the tenant comes from the token. */
data class AssistantQuestionRequest(
    val question: String,
    val framework: String? = null,
    val controlId: String? = null,
    /** The catalogue version the page was made with (an assessment keeps its own, RNF18); the newest when absent. */
    val catalogueVersion: Int? = null,
)

/** An ephemeral answer (FR21): labelled AI-generated, with its sources, never stored. */
data class AssistantAnswer(
    val text: String,
    val sources: List<String>,
    val notAnswered: Boolean,
    val aiGenerated: Boolean = true,
    val generatedAt: Instant,
    /** The organization's own consultant, and the platform address when it has none. */
    val consultantEmail: String?,
)

/**
 * `POST /api/ai/assistant/ask` (FR21): a legal question answered from the platform's reference legislation, in plain
 * Portuguese, labelled AI-generated and with the excerpts it used. An answer the legislation does not cover carries
 * the platform's own text, no sources, and how to ask the consultant.
 *
 * Nothing is stored: one audit event records the provenance (RNF14) — model, prompt version, sources — never the
 * question, which may hold personal data the user typed. An answer the checks reject is treated as "not covered" by
 * the legislation: the platform's own text and the organization's consultant, not an outage.
 */
@RestController
class AiAssistantController(
    private val gateway: AiGateway,
    private val audit: AuditTrail,
    private val transactions: TransactionOperations,
    private val contacts: ConsultantContacts,
    @Value("\${alinha.assistant.consultant-email:}") consultantEmail: String,
) {
    private val platformConsultant = consultantEmail.ifBlank { null }
    private val log = LoggerFactory.getLogger(javaClass)

    @RequiresPermission("assistant", "ask")
    @PostMapping("/api/ai/assistant/ask")
    fun ask(@RequestBody request: AssistantQuestionRequest): AssistantAnswer {
        val question = request.question.trim()
        // Nothing to ask in "?!" or "😀", and a question with no letters has no legal concept to look up.
        if (question.length !in 1..MAX_QUESTION_CHARS || !LETTER.containsMatchIn(question)) throw InvalidQuestionException()
        // A catalogue version without a framework names no catalogue: refuse instead of silently using the newest one.
        if (request.catalogueVersion != null && request.framework == null) throw InvalidPageContextException()

        val draft = try {
            gateway.ask(
                AiQuestionRequest(question, request.framework, request.controlId, request.catalogueVersion),
            )
        } catch (rejected: AiDraftRejectedException) {
            // An answer refused for being uncited or unsourced is FR21's "not in the reference legislation", not an
            // outage: it gets the platform's own answer and the consultant, never a "try again" that cannot work.
            // The refusal is still recorded — a stream of them is a prompt-injection attempt — never the question.
            recordRejection(rejected)
            return notAnswered()
        } catch (refused: InvalidAiRequestException) {
            // Only the gateway's own refusal (a limit, the AI Service contract) means the assistant cannot answer.
            // It is a typed exception: any other IllegalArgumentException is a real failure, not a 503.
            log.warn("Cannot build the assistant's AI request: {}", refused.message)
            throw AssistantRequestRefusedException()
        }
        // AuditTrail.record throws outside a transaction (RNF04), and an answer has no write of its own to join.
        transactions.executeWithoutResult {
            audit.record(
                ASSISTANT_ANSWERED,
                "assistant",
                UUID.randomUUID().toString(),
                mapOf(
                    "model" to draft.model,
                    "promptVersion" to draft.promptVersion,
                    "sources" to draft.sources,
                    "notAnswered" to draft.notAnswered,
                ),
                draft.provenance(),
            )
        }

        return AssistantAnswer(
            // The "not covered" answer is the platform's own sentence, not whatever the AI Service wrote: the service
            // is a separate process and its text is never trusted without sources.
            text = if (draft.notAnswered) NOT_ANSWERED_TEXT else draft.text,
            // "Not covered" carries no sources, whatever the service sent: the flag and the text are the platform's.
            sources = if (draft.notAnswered) emptyList() else draft.sources,
            notAnswered = draft.notAnswered,
            generatedAt = draft.generatedAt,
            consultantEmail = consultantEmail(),
        )
    }

    private fun notAnswered() = AssistantAnswer(
        text = NOT_ANSWERED_TEXT,
        sources = emptyList(),
        notAnswered = true,
        generatedAt = Instant.now(),
        consultantEmail = consultantEmail(),
    )

    /** No provenance: nothing AI-generated reached the client. The model and prompt version are what the service said. */
    private fun recordRejection(rejected: AiDraftRejectedException) = transactions.executeWithoutResult {
        // INVALID_FORMAT and NOT_LABELLED mean the AI Service broke its own contract, unlike "the law does not cover
        // the question": a WARN so the outage is visible, not just a row in the audit trail.
        val model = safeReference(rejected.model)
        val promptVersion = safeReference(rejected.promptVersion)
        if (rejected.reason in BROKEN_SERVICE) {
            log.warn("The AI Service's answer is unusable: {} (model {}, prompt {})", rejected.reason, model, promptVersion)
        }
        audit.record(
            ASSISTANT_REJECTED,
            "assistant",
            UUID.randomUUID().toString(),
            mapOf(
                "reason" to rejected.reason.name.lowercase(),
                "model" to model,
                "promptVersion" to promptVersion,
            ),
            null,
        )
    }

    /**
     * A rejected body is the one case where nothing in it passed the contract, so [model] and the prompt version are
     * whatever the AI Service sent. They go into an INSERT-only audit table and the log: only a short, reference-shaped
     * value is kept, anything else becomes null.
     */
    private fun safeReference(value: String?): String? =
        value?.trim()?.takeIf { it.length <= MAX_REFERENCE_CHARS && REFERENCE.matches(it) }

    /**
     * The current tenant's consultant: the first address when the organization has several. Falls back to the
     * platform-wide address for an organization that has none yet, and when the identity provider cannot be read:
     * the address is a hint, and an answer must not fail because of it.
     */
    private fun consultantEmail(): String? = try {
        contacts.consultantEmails().values.sorted().firstOrNull() ?: platformConsultant
    } catch (error: RuntimeException) {
        // The address is a hint: the answer still goes out. Only the failure's type is logged, never an address.
        log.warn(
            "Cannot read the organization's consultant email, using the platform address ({})",
            error.javaClass.simpleName,
        )
        platformConsultant
    }

    @ExceptionHandler(InvalidQuestionException::class)
    fun invalidQuestion(): ProblemDetail =
        problem(HttpStatus.UNPROCESSABLE_CONTENT, "VALIDATION_FAILED", "Escreva a sua pergunta, até $MAX_QUESTION_CHARS caracteres.")

    @ExceptionHandler(InvalidPageContextException::class)
    fun invalidPageContext(): ProblemDetail = problem(
        HttpStatus.UNPROCESSABLE_CONTENT,
        "INVALID_PAGE_CONTEXT",
        "A página do assistente já não é válida. Recarregue a página e tente de novo.",
    )

    @ExceptionHandler(UnknownControlException::class)
    fun unknownControl(): ProblemDetail = problem(
        HttpStatus.UNPROCESSABLE_CONTENT,
        "UNKNOWN_CONTROL",
        "Esta pergunta é sobre uma página que já não existe. Recarregue a página e tente de novo.",
    )

    @ExceptionHandler(AssistantRequestRefusedException::class)
    fun requestRefused(): ProblemDetail = unavailable()

    @ExceptionHandler(AiServiceUnavailableException::class)
    fun unavailable(): ProblemDetail = problem(
        HttpStatus.SERVICE_UNAVAILABLE,
        "ASSISTANT_UNAVAILABLE",
        "O assistente não está disponível de momento. Tente mais tarde ou fale com a equipa de consultoria.",
    )

    private fun problem(status: HttpStatus, code: String, detail: String) =
        ProblemDetail.forStatusAndDetail(status, detail).apply { setProperty("code", code) }

    private companion object {
        /** A model or prompt reference: letters, digits and `._:/@+-\` only, and short. */
        val REFERENCE = Regex("[A-Za-z0-9][A-Za-z0-9._:/@+-]*")
        const val MAX_REFERENCE_CHARS = 100


        const val MAX_QUESTION_CHARS = 1000
        const val ASSISTANT_ANSWERED = "ai.assistant-answered"
        const val ASSISTANT_REJECTED = "ai.assistant-rejected"

        /** What the user reads when the legislation does not cover the question (FR21). Never the AI Service's text. */
        const val NOT_ANSWERED_TEXT =
            "Não tenho essa informação na legislação de referência da plataforma. Pergunte à equipa de consultoria."
        val LETTER = Regex("\\p{L}")
        /** The rejections that mean the AI Service is broken, not that the law does not cover the question. */
        val BROKEN_SERVICE = setOf(AiDraftRejection.INVALID_FORMAT, AiDraftRejection.NOT_LABELLED)
    }
}

/** The question is empty, whitespace only, or longer than the endpoint accepts (FR21): a 422, never a 500. */
private class InvalidQuestionException : RuntimeException()

/** A catalogue version was sent without a framework: it names no catalogue, so the page context is not usable. */
private class InvalidPageContextException : RuntimeException()

/** The gateway refused the request it builds (a limit, the AI Service contract): mapped to the same 503 as an outage. */
private class AssistantRequestRefusedException : RuntimeException()

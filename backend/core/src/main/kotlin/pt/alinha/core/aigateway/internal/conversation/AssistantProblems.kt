package pt.alinha.core.aigateway.internal.conversation

import org.slf4j.LoggerFactory
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.http.HttpStatus
import org.springframework.http.ProblemDetail
import org.springframework.http.converter.HttpMessageNotReadableException
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice
import pt.alinha.core.aigateway.AiServiceUnavailableException
import pt.alinha.core.aigateway.UnknownControlException

/**
 * RFC 9457 Problem Details with `code` (ADR 0003). `detail` is shown to the user, in European Portuguese. Ahead of the
 * AI Gateway's generic [pt.alinha.core.aigateway.internal.AiProblems] for the conversation endpoints only.
 */
@Order(Ordered.HIGHEST_PRECEDENCE)
@RestControllerAdvice(basePackageClasses = [AssistantController::class])
class AssistantProblems {
    private val log = LoggerFactory.getLogger(javaClass)

    @ExceptionHandler
    fun invalid(e: InvalidConversationInputException) =
        problem(HttpStatus.UNPROCESSABLE_CONTENT, "VALIDATION_FAILED", e.message).apply {
            setProperty("errors", listOf(mapOf("field" to e.field, "message" to e.message)))
        }

    @ExceptionHandler
    fun unreadable(e: HttpMessageNotReadableException) =
        problem(HttpStatus.UNPROCESSABLE_CONTENT, "VALIDATION_FAILED", "Há dados por corrigir.").apply {
            setProperty("errors", emptyList<Any>())
        }

    @ExceptionHandler
    fun notPolicyDraft(e: NotPolicyDraftException) =
        problem(HttpStatus.CONFLICT, "CONVERSATION_NOT_POLICY_DRAFT", "Esta conversa não pode preparar uma política agora.")

    @ExceptionHandler
    fun messageNotFound(e: MessageNotFoundException) =
        problem(HttpStatus.NOT_FOUND, "MESSAGE_NOT_FOUND", "Esta mensagem não existe nesta conversa.")

    @ExceptionHandler
    fun notRatable(e: MessageNotRatableException) =
        problem(HttpStatus.UNPROCESSABLE_CONTENT, "MESSAGE_NOT_RATABLE", "Só pode avaliar as respostas do assistente.")

    @ExceptionHandler
    fun sourceNotFound(e: SourceNotFoundException) =
        problem(HttpStatus.NOT_FOUND, "SOURCE_NOT_FOUND", "Esta fonte não existe na legislação de referência da plataforma.")

    /** A 502, not the chat's 503 (the contract of these endpoints): the request itself was fine, what it asked of the AI Service failed. */
    @ExceptionHandler
    fun upstream(e: AssistantUpstreamException) =
        problem(HttpStatus.BAD_GATEWAY, "AI_UNAVAILABLE", "O assistente não conseguiu responder neste momento. Tente de novo daqui a pouco.")

    @ExceptionHandler
    fun notFound(e: ConversationNotFoundException) =
        problem(HttpStatus.NOT_FOUND, "CONVERSATION_NOT_FOUND", "Esta conversa não existe ou foi apagada.")

    @ExceptionHandler
    fun notAwaiting(e: NotAwaitingReviewException) =
        problem(HttpStatus.CONFLICT, "CONVERSATION_NOT_AWAITING_REVIEW", "Esta conversa já não aguarda revisão.")

    @ExceptionHandler
    fun selfReview(e: SelfReviewException) =
        problem(HttpStatus.FORBIDDEN, "CONVERSATION_SELF_REVIEW", "Não pode aprovar uma conversa sua: tem de ser revista por outra pessoa da equipa de consultoria.")

    @ExceptionHandler
    fun nothingToAnswer(e: NothingToAnswerException) =
        problem(HttpStatus.CONFLICT, "CONVERSATION_NOTHING_TO_ANSWER", "O cliente ainda não fez nenhuma pergunta nesta conversa.")

    @ExceptionHandler
    fun suggestionNotAvailable(e: SuggestionNotAvailableException) = problem(
        HttpStatus.UNPROCESSABLE_CONTENT, "SUGGESTION_NOT_AVAILABLE",
        "O assistente não conseguiu preparar uma sugestão com a legislação de referência. Escreva a resposta.",
    )

    @ExceptionHandler
    fun notHandedOff(e: NotHandedOffException) =
        problem(HttpStatus.CONFLICT, "CONVERSATION_NOT_HANDED_OFF", "Esta conversa não está passada à equipa de consultoria.")

    @ExceptionHandler
    fun actionNotFound(e: ActionNotFoundException) =
        problem(HttpStatus.NOT_FOUND, "ACTION_NOT_FOUND", "Esta ação não existe nesta conversa.")

    @ExceptionHandler
    fun actionFinal(e: ActionResultFinalException) =
        problem(HttpStatus.CONFLICT, "ACTION_RESULT_FINAL", "O resultado desta ação já foi registado.")

    @ExceptionHandler
    fun actionNotContinuable(e: ActionNotContinuableException) =
        problem(HttpStatus.CONFLICT, "ACTION_NOT_CONTINUABLE", "O assistente já não pode continuar a partir desta ação.")

    /** Nothing was stored: the page keeps the question in the input to send again, with the "AI unavailable" notice (#35). */
    @ExceptionHandler
    fun unavailable(e: AiServiceUnavailableException): ProblemDetail {
        log.warn("Assistant unavailable (status={}, code={})", e.status, e.code)
        return problem(HttpStatus.SERVICE_UNAVAILABLE, "AI_UNAVAILABLE", UNAVAILABLE)
    }

    @ExceptionHandler
    fun unknownControl(e: UnknownControlException) =
        problem(HttpStatus.SERVICE_UNAVAILABLE, "AI_UNAVAILABLE", UNAVAILABLE)

    private fun problem(status: HttpStatus, code: String, detail: String) =
        ProblemDetail.forStatusAndDetail(status, detail).apply { setProperty("code", code) }

    private companion object {
        const val UNAVAILABLE =
            "O assistente não está disponível neste momento. A sua pergunta não foi enviada: tente de novo daqui a pouco."
    }
}

package pt.alinha.core.aigateway.internal.conversation

import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.web.method.HandlerMethod
import org.springframework.web.servlet.HandlerExceptionResolver
import tools.jackson.databind.json.JsonMapper
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import pt.alinha.core.access.Permissions
import pt.alinha.core.access.RequiresPermission
import pt.alinha.core.aigateway.AiQuestionRequest
import pt.alinha.core.aigateway.ProposedActionState
import pt.alinha.core.tenant.TenantContext
import java.security.Principal
import java.util.UUID

data class NewConversationRequest(val kind: String? = null)

data class RenameRequest(val topic: String? = null)

data class PageRequest(val route: String? = null)

data class SendRequest(val text: String? = null, val page: PageRequest? = null)

data class HandoffRequest(val note: String? = null)

data class ConsultantReplyRequest(val text: String? = null)

data class ActionResultRequest(val outcome: String? = null, val params: Map<String, Any?>? = null)

/** `recordId`: the id of the record the confirmed operation created, as its endpoint returned it (a UUID; nothing else). */
data class ContinueRequest(val recordId: String? = null)

data class ReviewRequest(val editedText: String? = null, val message: String? = null)

/**
 * The assistant's conversations (#350, ADR 0016), under `/api/assistant`. The caller is the token's `sub` (the
 * principal's name) and the organization comes from the token (TenantContext), never from the request.
 */
@RestController
@RequestMapping("/api/assistant/conversations")
class AssistantController(
    private val conversations: Conversations,
    private val permissions: Permissions,
    private val json: JsonMapper,
    @Qualifier("handlerExceptionResolver") private val exceptionResolver: HandlerExceptionResolver,
    private val typing: TypingStore,
    private val tenants: TenantContext,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    @RequiresPermission("conversation", "read")
    @GetMapping
    fun list(principal: Principal): ConversationList = conversations.list(caller(principal))

    @RequiresPermission("conversation", "write")
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    fun create(principal: Principal, @RequestBody(required = false) request: NewConversationRequest?): ConversationView {
        val kind = request?.kind?.let { value ->
            ConversationKind.entries.firstOrNull { it.value == value }
                ?: throw InvalidConversationInputException("kind", "Tipo de conversa desconhecido.")
        } ?: ConversationKind.QUESTION
        return conversations.create(caller(principal), kind)
    }

    @RequiresPermission("conversation", "write")
    @PatchMapping("/{id}")
    fun rename(principal: Principal, @PathVariable id: UUID, @RequestBody request: RenameRequest): ConversationView {
        val topic = request.topic?.trim().orEmpty()
        if (topic.length !in 1..Topics.MAX_TOPIC) {
            throw InvalidConversationInputException("topic", "Escreva um nome, até ${Topics.MAX_TOPIC} caracteres.")
        }
        return conversations.rename(caller(principal), id, topic)
    }

    @RequiresPermission("conversation", "write")
    @DeleteMapping("/{id}")
    fun delete(principal: Principal, @PathVariable id: UUID): ResponseEntity<Void> {
        conversations.delete(caller(principal), id)
        return ResponseEntity.noContent().build()
    }

    @RequiresPermission("conversation", "write")
    @PostMapping("/{id}/messages")
    fun send(principal: Principal, @PathVariable id: UUID, @RequestBody request: SendRequest): ConversationView {
        val (text, route) = validated(request)
        return conversations.send(caller(principal), id, text, route)
    }

    /**
     * The same as [send], reporting progress as Server-Sent Events (ADR 0020): `status` events as the core moves on,
     * then ONE `message` (the exact body of [send]) or one `error` (the problem JSON). No model token is ever
     * streamed: the reply is validated and stored before anything of it is written. The work runs on the request
     * thread, so the tenant, the security context and the transactions are those of [send]. Input that is invalid is
     * refused with the plain problem response, before the stream starts.
     */
    @RequiresPermission("conversation", "write")
    @PostMapping("/{id}/messages/stream", produces = [MediaType.TEXT_EVENT_STREAM_VALUE, MediaType.APPLICATION_JSON_VALUE, "application/problem+json"])
    fun sendStream(
        principal: Principal,
        @PathVariable id: UUID,
        @RequestBody request: SendRequest,
        servletRequest: HttpServletRequest,
        response: HttpServletResponse,
    ) {
        val (text, route) = validated(request)
        streaming(id, response, servletRequest) { progress, consulting ->
            conversations.send(caller(principal), id, text, route, progress, consulting)
        }
    }

    /**
     * What the person confirmed on a card is done, the shell reported it `executed`: the assistant goes on in the same
     * conversation (ADR 0023, amendment), at most once per card. Answers with the conversation: unchanged when there is
     * nothing to add (the tool loop is off, or a consultant is in the thread). `409` when the card was not executed or
     * has continued already.
     */
    @RequiresPermission("conversation", "write")
    @PostMapping("/{id}/actions/{actionId}/continue")
    fun continueAction(
        principal: Principal,
        @PathVariable id: UUID,
        @PathVariable actionId: UUID,
        @RequestBody(required = false) request: ContinueRequest?,
    ): ConversationView = conversations.continueAfter(caller(principal), id, actionId, recordIdOf(request))

    /** [continueAction] as Server-Sent Events, with the events of [sendStream]. */
    @RequiresPermission("conversation", "write")
    @PostMapping(
        "/{id}/actions/{actionId}/continue/stream",
        produces = [MediaType.TEXT_EVENT_STREAM_VALUE, MediaType.APPLICATION_JSON_VALUE, "application/problem+json"],
    )
    fun continueActionStream(
        principal: Principal,
        @PathVariable id: UUID,
        @PathVariable actionId: UUID,
        @RequestBody(required = false) request: ContinueRequest?,
        servletRequest: HttpServletRequest,
        response: HttpServletResponse,
    ) {
        val recordId = recordIdOf(request)
        streaming(id, response, servletRequest) { progress, consulting ->
            conversations.continueAfter(caller(principal), id, actionId, recordId, progress, consulting)
        }
    }

    private fun recordIdOf(request: ContinueRequest?): String? {
        val recordId = request?.recordId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (!RECORD_ID.matches(recordId)) throw InvalidConversationInputException("recordId", "O registo indicado não é válido.")
        return recordId
    }

    /**
     * Runs [work] on the request thread, so the tenant, the security context and the transactions are the plain
     * endpoint's, and writes its events: `status` as the core moves on, then ONE `message` or one `error`.
     */
    private fun streaming(
        id: UUID,
        response: HttpServletResponse,
        servletRequest: HttpServletRequest,
        work: (progress: (SendStage) -> Unit, consulting: (String) -> Unit) -> ConversationView,
    ) {
        val stream = EventStream(response, json)
        response.status = HttpStatus.OK.value()
        response.contentType = MediaType.TEXT_EVENT_STREAM_VALUE
        response.characterEncoding = "UTF-8"
        response.setHeader("Cache-Control", "no-cache, no-transform")
        // Proxies (Nginx) must not buffer the events.
        response.setHeader("X-Accel-Buffering", "no")
        // The AI is "writing" for the turn (ADR 0026). The mark goes up on the first progress event, which only comes once
        // the conversation was found and is the caller's, so a request for someone else's conversation marks nothing and
        // clears nothing. It goes down when the turn ends, however it ends, but only if this request put it up.
        var step = 0
        var marked = false
        val tenant = tenants.current().value
        val mark = {
            if (!marked) {
                marked = true
                typing.mark(tenant, id, TypingRole.AI, TypingStore.AI_TTL)
            }
        }
        try {
            val view = work(
                { mark(); stream.send("status", mapOf("stage" to it.value)) },
                // A stage of its own: a shell that does not know it keeps what it shows (ADR 0023).
                // The text is the core's own (the tool's `progress`), never the model's; `step` counts the tools of this turn.
                { mark(); stream.send("status", mapOf("stage" to CONSULTING, "label" to it, "step" to ++step)) },
            )
            stream.send("message", view)
        } catch (e: Exception) {
            stream.send("error", problemOf(e, servletRequest))
        } finally {
            if (marked) typing.clear(tenant, id, TypingRole.AI)
        }
    }

    private fun validated(request: SendRequest): Pair<String, String?> {
        val text = request.text?.trim().orEmpty()
        // Nothing to ask in "?!" or "😀": the same rule as the core's assistant.
        if (text.length !in 1..MAX_QUESTION || !LETTER.containsMatchIn(text)) {
            throw InvalidConversationInputException("text", "Escreva a sua pergunta, até $MAX_QUESTION caracteres.")
        }
        val route = request.page?.route
        if (route != null && !AiQuestionRequest.PAGE_ROUTE.matches(route)) {
            throw InvalidConversationInputException("page.route", "A página indicada não é válida.")
        }
        return text to route
    }

    /**
     * The problem JSON the exception would have had as a plain response: it goes through the very same exception
     * handlers (the advice), captured instead of written, so the `error` event never drifts from the contract.
     */
    private fun problemOf(e: Exception, request: HttpServletRequest): Any {
        val captured = CapturedResponse()
        val handler = HandlerMethod(this, AssistantController::class.java.methods.first { it.name == "sendStream" })
        val resolved = exceptionResolver.resolveException(ProblemRequest(request), captured.response, handler, e)
        if (resolved == null || captured.bytes().isEmpty()) {
            log.error("Assistant stream failed", e)
            return mapOf("status" to 500, "code" to "INTERNAL_ERROR", "title" to "Internal Server Error")
        }
        return json.readTree(captured.bytes())
    }

    @RequiresPermission("conversation", "write")
    @PostMapping("/{id}/handoff")
    fun handoff(principal: Principal, @PathVariable id: UUID, @RequestBody(required = false) request: HandoffRequest?): ConversationView {
        val note = request?.note?.trim()?.takeIf { it.isNotEmpty() }
        if (note != null && note.length > MAX_NOTE) {
            throw InvalidConversationInputException("note", "A nota pode ter até $MAX_NOTE caracteres.")
        }
        return conversations.handoff(caller(principal), id, note)
    }

    @RequiresPermission("conversation", "review")
    @PostMapping("/{id}/reply")
    fun reply(principal: Principal, @PathVariable id: UUID, @RequestBody request: ConsultantReplyRequest): ConversationView {
        val text = request.text?.trim().orEmpty()
        if (text.length !in 1..MAX_QUESTION) {
            throw InvalidConversationInputException("text", "Escreva a resposta, até $MAX_QUESTION caracteres.")
        }
        return conversations.reply(caller(principal), id, text)
    }

    @RequiresPermission("conversation", "review")
    @PostMapping("/{id}/handback")
    fun handback(principal: Principal, @PathVariable id: UUID): ConversationView =
        conversations.handback(caller(principal), id)

    @RequiresPermission("conversation", "write")
    @PostMapping("/{id}/actions/{actionId}/result")
    fun actionResult(
        principal: Principal,
        @PathVariable id: UUID,
        @PathVariable actionId: UUID,
        @RequestBody request: ActionResultRequest,
    ): ConversationView {
        val outcome = ProposedActionState.of(request.outcome ?: "")?.takeIf { it != ProposedActionState.PENDING && it != ProposedActionState.SUPERSEDED }
            ?: throw InvalidConversationInputException("outcome", "O resultado indicado não é válido.")
        return conversations.reportActionResult(caller(principal), id, actionId, outcome, request.params)
    }

    @RequiresPermission("conversation", "review")
    @PostMapping("/{id}/review")
    fun review(principal: Principal, @PathVariable id: UUID, @RequestBody(required = false) request: ReviewRequest?): ConversationView {
        val edited = request?.editedText?.trim()?.takeIf { it.isNotEmpty() }
        if (edited != null && edited.length > MAX_EDITED) {
            throw InvalidConversationInputException("editedText", "O texto revisto pode ter até $MAX_EDITED caracteres.")
        }
        val message = request?.message?.trim()?.takeIf { it.isNotEmpty() }
        if (message != null && message.length > MAX_QUESTION) {
            throw InvalidConversationInputException("message", "A mensagem pode ter até $MAX_QUESTION caracteres.")
        }
        return conversations.review(caller(principal), id, edited, message)
    }

    private fun caller(principal: Principal) =
        Caller(principal.name, permissions.has("conversation", "review"))

    private companion object {
        const val CONSULTING = "consulting"
        const val MAX_QUESTION = 1000
        const val MAX_EDITED = 20_000
        const val MAX_NOTE = 300
        val LETTER = Regex("\\p{L}")
        val RECORD_ID = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")
    }
}

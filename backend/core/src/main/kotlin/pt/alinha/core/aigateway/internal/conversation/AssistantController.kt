package pt.alinha.core.aigateway.internal.conversation

import org.springframework.http.HttpStatus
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
import java.security.Principal
import java.util.UUID

data class NewConversationRequest(val kind: String? = null)

data class RenameRequest(val topic: String? = null)

data class PageRequest(val route: String? = null)

data class SendRequest(val text: String? = null, val page: PageRequest? = null)

data class HandoffRequest(val note: String? = null)

data class ConsultantReplyRequest(val text: String? = null)

data class ActionResultRequest(val outcome: String? = null)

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
) {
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
        // In the contract for RF23 (#355), whose flow does not exist yet: a conversation that could never be used.
        if (kind == ConversationKind.POLICY_DRAFT) throw PolicyDraftNotAvailableException()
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
        val text = request.text?.trim().orEmpty()
        // Nothing to ask in "?!" or "😀": the same rule as the core's assistant.
        if (text.length !in 1..MAX_QUESTION || !LETTER.containsMatchIn(text)) {
            throw InvalidConversationInputException("text", "Escreva a sua pergunta, até $MAX_QUESTION caracteres.")
        }
        val route = request.page?.route
        if (route != null && !AiQuestionRequest.PAGE_ROUTE.matches(route)) {
            throw InvalidConversationInputException("page.route", "A página indicada não é válida.")
        }
        return conversations.send(caller(principal), id, text, route)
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
        val outcome = ProposedActionState.of(request.outcome ?: "")?.takeIf { it != ProposedActionState.PENDING }
            ?: throw InvalidConversationInputException("outcome", "O resultado indicado não é válido.")
        return conversations.reportActionResult(caller(principal), id, actionId, outcome)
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
        const val MAX_QUESTION = 1000
        const val MAX_EDITED = 20_000
        const val MAX_NOTE = 300
        val LETTER = Regex("\\p{L}")
    }
}

package pt.alinha.core.aigateway.internal.conversation.portfolio

import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import pt.alinha.core.access.RequiresPermission
import pt.alinha.core.aigateway.internal.conversation.InvalidConversationInputException
import pt.alinha.core.tenant.TenantAgnostic
import java.security.Principal
import java.util.UUID

data class PortfolioSendRequest(val text: String? = null)

/**
 * The consultant's portfolio assistant (ADR 0028), under `/api/assistant/portfolio/conversations`. Tenant-agnostic like
 * the handoff inbox (ADR 0010): the organizations are those of the token's `tenants` claim, never the request's, and
 * the tools check that. Read-only: there is nothing here that changes a client's data.
 */
@TenantAgnostic
@RestController
@RequestMapping("/api/assistant/portfolio/conversations")
class PortfolioAssistantController(private val conversations: PortfolioConversations) {
    @RequiresPermission("portfolio", "read")
    @GetMapping
    fun list(principal: Principal): PortfolioConversationList = conversations.list(principal.name)

    @RequiresPermission("portfolio", "read")
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    fun create(principal: Principal): PortfolioConversationView = conversations.create(principal.name)

    @RequiresPermission("portfolio", "read")
    @GetMapping("/{id}")
    fun get(principal: Principal, @PathVariable id: UUID): PortfolioConversationView = conversations.get(principal.name, id)

    @RequiresPermission("portfolio", "read")
    @DeleteMapping("/{id}")
    fun delete(principal: Principal, @PathVariable id: UUID): ResponseEntity<Void> {
        conversations.delete(principal.name, id)
        return ResponseEntity.noContent().build()
    }

    @RequiresPermission("portfolio", "read")
    @PostMapping("/{id}/messages")
    fun send(principal: Principal, @PathVariable id: UUID, @RequestBody request: PortfolioSendRequest): PortfolioConversationView {
        val text = request.text?.trim().orEmpty()
        if (text.length !in 1..MAX_QUESTION || !LETTER.containsMatchIn(text)) {
            throw InvalidConversationInputException("text", "Escreva a sua pergunta, até $MAX_QUESTION caracteres.")
        }
        return conversations.send(principal.name, id, text)
    }

    private companion object {
        const val MAX_QUESTION = 1000
        val LETTER = Regex("\\p{L}")
    }
}

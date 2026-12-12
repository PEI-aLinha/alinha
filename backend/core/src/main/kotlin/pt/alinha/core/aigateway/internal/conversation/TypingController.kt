package pt.alinha.core.aigateway.internal.conversation

import org.springframework.http.HttpStatus
import org.springframework.transaction.support.TransactionOperations
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import pt.alinha.core.access.Permissions
import pt.alinha.core.access.RequiresPermission
import pt.alinha.core.tenant.TenantContext
import java.security.Principal
import java.util.UUID

/** The roles typing now in a conversation, other than the caller's own. */
data class TypingView(val typing: List<String>)

/**
 * "Is writing..." (ADR 0026), under the conversations. The tenant comes from the token; who may see a conversation is
 * the rule of [Conversations] (the owner, or a consultant for one sent to the team); anything else is a 404. Nothing
 * is audited or stored in PostgreSQL, and a Redis outage never fails a request.
 */
@RestController
@RequestMapping("/api/assistant/conversations/{id}/typing")
class TypingController(
    private val store: TypingStore,
    private val conversations: ConversationRepository,
    private val permissions: Permissions,
    private val tenants: TenantContext,
    private val tx: TransactionOperations,
) {
    @RequiresPermission("conversation", "write")
    @PostMapping
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun ping(principal: Principal, @PathVariable id: UUID) {
        val role = roleOf(principal, id)
        store.mark(tenants.current().value, id, role)
    }

    @RequiresPermission("conversation", "write")
    @GetMapping
    fun typing(principal: Principal, @PathVariable id: UUID): TypingView {
        val role = roleOf(principal, id)
        return TypingView(store.typing(tenants.current().value, id, role).map { it.value })
    }

    private fun roleOf(principal: Principal, id: UUID): TypingRole {
        val reviewer = permissions.has("conversation", "review")
        val allowed = tx.execute {
            val conversation = conversations.findById(id)
            conversation != null &&
                (conversation.ownerSub == principal.name || (reviewer && conversation.status in Conversations.REVIEWABLE))
        } == true
        if (!allowed) throw ConversationNotFoundException()
        return if (reviewer) TypingRole.CONSULTANT else TypingRole.CLIENT
    }
}

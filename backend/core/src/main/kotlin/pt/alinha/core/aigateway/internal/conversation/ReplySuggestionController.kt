package pt.alinha.core.aigateway.internal.conversation

import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RestController
import pt.alinha.core.access.Permissions
import pt.alinha.core.access.RequiresPermission
import java.security.Principal
import java.util.UUID

/**
 * `POST /api/assistant/conversations/{id}/suggest-reply` (ADR 0024): a draft reply to the client's last question, for the
 * consultant to edit and send through the reply or review flow. Needs `conversation:review`, and the conversation must be
 * one the consultant may review or help with; the organization comes from the token and header. Stores and sends nothing.
 */
@RestController
class ReplySuggestionController(
    private val suggester: ReplySuggester,
    private val permissions: Permissions,
) {
    @RequiresPermission("conversation", "review")
    @PostMapping("/api/assistant/conversations/{id}/suggest-reply")
    fun suggest(principal: Principal, @PathVariable id: UUID): SuggestedReply =
        suggester.suggest(Caller(principal.name, permissions.has("conversation", "review")), id)
}

package pt.alinha.core.aigateway.internal.briefing

import com.fasterxml.jackson.annotation.JsonInclude
import org.springframework.security.access.AccessDeniedException
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController
import pt.alinha.core.access.RequiresPermission
import pt.alinha.core.aigateway.BriefingItem
import pt.alinha.core.aigateway.BriefingNextAction
import pt.alinha.core.aigateway.BriefingSection
import pt.alinha.core.aigateway.ClientBriefing
import java.time.Instant

@JsonInclude(JsonInclude.Include.NON_NULL)
data class BriefingItemView(val label: String, val value: String, val route: String?)

data class BriefingSectionView(val id: String, val title: String, val status: String, val items: List<BriefingItemView>)

@JsonInclude(JsonInclude.Include.NON_NULL)
data class BriefingNextActionView(val label: String, val route: String?, val reason: String)

/** `ClientBriefing` in the contract. */
data class ClientBriefingView(
    val organizationName: String,
    val generatedAt: Instant,
    val sections: List<BriefingSectionView>,
    val nextActions: List<BriefingNextActionView>,
) {
    companion object {
        fun of(briefing: ClientBriefing) = ClientBriefingView(
            briefing.organizationName,
            briefing.generatedAt,
            briefing.sections.map(::sectionOf),
            briefing.nextActions.map(::actionOf),
        )

        private fun sectionOf(section: BriefingSection) = BriefingSectionView(
            section.id, section.title, section.status.wireName, section.items.map(::itemOf),
        )

        private fun itemOf(item: BriefingItem) = BriefingItemView(item.label, item.value, item.route)

        private fun actionOf(action: BriefingNextAction) = BriefingNextActionView(action.label, action.route, action.reason)
    }
}

/**
 * `GET /api/assistant/briefing` (ADR 0024): the consultant's dossier of the client in the request's organization. The
 * organization comes from the token and the `X-Alinha-Tenant` header (TenantContext), never from the request. Read-only.
 */
@RestController
class BriefingController(private val briefing: BriefingService) {
    @RequiresPermission("conversation", "review")
    @GetMapping("/api/assistant/briefing")
    fun get(): ClientBriefingView =
        ClientBriefingView.of(briefing.current() ?: throw AccessDeniedException("Missing permission conversation:review"))
}
